//! Inspection never compiles code, executes guests or opens manifest resources.
use anyhow::{Context, Result, ensure};
use shared_buffer::OwnedBuffer;
use std::{collections::BTreeMap, fs::File, str::FromStr};
use wasmdroid_engine::{
    EngineError,
    api::ArtifactKind,
    local_import::{Dependency, Inspection, Inspector},
    operation::OperationControl,
    store::Digest,
};
use wasmer_config::package::{PackageHash, PackageId, PackageSource};
use wasmer_wasix::{
    bin_factory::{BinaryPackage, BinaryPackageCommand},
    runtime::resolver::PackageInfo,
};
#[path = "local_package_preflight.rs"]
mod preflight;
use preflight::inspect_webc;
#[cfg(test)]
#[path = "local_package_tests.rs"]
mod tests;

pub struct LocalInspector;
impl Inspector for LocalInspector {
    fn inspect(
        &self,
        file: &File,
        control: &OperationControl,
    ) -> wasmdroid_engine::Result<Inspection> {
        inspect(file, control).map_err(|_error| {
            // Keep cancellation typed and never echo untrusted manifest strings.
            control.check().err().unwrap_or_else(|| {
                EngineError::Invalid(
                    "local package format, metadata or module validation failed".into(),
                )
            })
        })
    }
}
fn inspect(file: &File, control: &OperationControl) -> Result<Inspection> {
    control.check()?;
    let bytes = OwnedBuffer::from_file(file)?;
    if wasmparser::Parser::is_core_wasm(bytes.as_slice()) {
        validate_wasm(bytes.as_slice(), true, control)?;
        return Ok(Inspection {
            kind: ArtifactKind::Wasm,
            commands: vec!["main".into()],
            command_runners: BTreeMap::from([(
                "main".into(),
                "https://webc.org/runner/wasi".into(),
            )]),
            entrypoint: Some("main".into()),
            dependencies: vec![],
        });
    }
    let container = inspect_webc(bytes, control)?;
    ensure!(
        container.manifest().atoms.len() <= 256
            && container.manifest().commands.len() <= 256
            && container.manifest().use_map.len() <= 32,
        "package metadata count limit exceeded"
    );
    let info = PackageInfo::from_manifest(
        PackageId::Hash(PackageHash::from_sha256_bytes([0; 32])),
        container.manifest(),
        container.version(),
    )?;
    ensure!(
        info.dependencies.len() <= 32 && info.commands.len() <= 256,
        "package metadata exceeds limits"
    );
    let mut dependencies = Vec::new();
    for dependency in info.dependencies {
        control.check()?;
        match dependency.pkg {
            PackageSource::Ident(ident) => {
                if let Some(named) = ident.as_named() {
                    ensure!(
                        named.tag.is_none() || named.version_opt().is_some(),
                        "named dependency tags require registry resolution and are unsupported locally"
                    );
                    ensure!(
                        named.registry.as_deref().is_none_or(|r| r == "wasmer.io"),
                        "unsupported dependency registry"
                    );
                    dependencies.push(Dependency::Named {
                        reference: wasmdroid_engine::api::ArtifactReference::parse(format!(
                            "wasmer.io/{}",
                            named.full_name()
                        ))?,
                        version_requirement: named.version_or_default().to_string(),
                    });
                } else if let Some(hash) = ident.as_hash() {
                    dependencies.push(Dependency::Sha256 {
                        digest: Digest::parse(hash.to_string())?,
                    });
                } else {
                    anyhow::bail!("unsupported dependency identity");
                }
            }
            _ => anyhow::bail!("local file and URL dependencies are not supported"),
        }
    }
    for command in container.manifest().commands.values() {
        let atom = command.atom()?.context("command has no atom binding")?;
        if let Some(dependency) = atom.dependency {
            ensure!(
                container.manifest().use_map.contains_key(&dependency),
                "command refers to an undeclared dependency"
            );
        } else {
            ensure!(
                container.get_atom(&atom.name).is_some(),
                "command atom is missing"
            );
        }
    }
    let atoms = container.atoms();
    ensure!(
        atoms.len() == container.manifest().atoms.len(),
        "declared atom set differs from its contents"
    );
    for (name, atom) in atoms {
        control.check()?;
        ensure!(
            wasmer_wasix::runtime::package_loader::to_module_hash(
                container.manifest().atom_signature(&name)?
            ) == wasmer_types::ModuleHash::new(&atom),
            "atom digest mismatch"
        );
        validate_wasm(&atom, false, control)?;
    }
    Ok(Inspection {
        kind: ArtifactKind::Webc,
        command_runners: container
            .manifest()
            .commands
            .iter()
            .map(|(name, command)| (name.clone(), command.runner.clone()))
            .collect(),
        commands: info
            .commands
            .into_iter()
            .map(|command| command.name)
            .collect(),
        entrypoint: info.entrypoint,
        dependencies,
    })
}

/// Core validation is bounded and cancellation is checked between sections and
/// function bodies. This does not claim that every valid module links in WASIX.
pub(crate) fn validate_wasm(
    bytes: &[u8],
    require_start: bool,
    control: &OperationControl,
) -> Result<()> {
    use wasmparser::{ExternalKind, Parser, Payload, TypeRef, ValidPayload, Validator};
    ensure!(Parser::is_core_wasm(bytes), "expected a core Wasm module");
    let mut validator = Validator::new();
    let mut types = Vec::new();
    let mut functions = Vec::new();
    let mut start = None;
    for payload in Parser::new(0).parse_all(bytes) {
        control.check()?;
        let payload = payload?;
        if let Some((id, range)) = payload.as_section() {
            // Code/data/custom bodies are borrowed; the remaining sections can
            // allocate validator tables, type arrays and import/export names.
            ensure!(
                matches!(id, 0 | 10 | 11) || range.len() <= 4 * 1024 * 1024,
                "module metadata byte limit exceeded"
            );
        }
        match &payload {
            Payload::TypeSection(reader) => {
                ensure!(
                    reader.count() <= 65_536 && reader.range().len() <= 1024 * 1024,
                    "type section limit exceeded"
                );
                for ty in reader.clone().into_iter_err_on_gc_types() {
                    let ty = ty?;
                    types.push(ty.params().is_empty() && ty.results().is_empty());
                }
            }
            Payload::ImportSection(reader) => {
                let mut count = 0;
                for import in reader.clone().into_imports() {
                    let import = import?;
                    count += 1;
                    ensure!(count <= 1024, "import count limit exceeded");
                    if let TypeRef::Func(ty) = import.ty {
                        functions.push(ty);
                    }
                    if let TypeRef::Memory(memory) = import.ty {
                        ensure!(!memory.memory64, "wasm64 is unsupported");
                    }
                }
            }
            Payload::FunctionSection(reader) => {
                ensure!(reader.count() <= 100_000, "function count limit exceeded");
                for ty in reader.clone() {
                    functions.push(ty?);
                }
            }
            Payload::ExportSection(reader) => {
                ensure!(reader.count() <= 4096, "export count limit exceeded");
                for export in reader.clone() {
                    let export = export?;
                    if export.name == "_start" && export.kind == ExternalKind::Func {
                        start = Some(export.index);
                    }
                }
            }
            Payload::MemorySection(reader) => {
                ensure!(reader.count() <= 16, "memory count limit exceeded");
                for memory in reader.clone() {
                    ensure!(!memory?.memory64, "wasm64 is unsupported");
                }
            }
            Payload::CodeSectionEntry(body) => {
                ensure!(
                    body.range().len() <= 1024 * 1024,
                    "function body byte limit exceeded"
                );
                let mut locals = 0u64;
                for local in body.get_locals_reader()? {
                    locals += u64::from(local?.0);
                    ensure!(locals <= 100_000, "function local limit exceeded");
                }
            }
            _ => {}
        }
        if let ValidPayload::Func(function, body) = validator.payload(&payload)? {
            function
                .into_validator(Default::default())
                .validate(&body)?;
        }
    }
    if require_start {
        let ty = start
            .and_then(|i| functions.get(i as usize))
            .and_then(|i| types.get(*i as usize));
        ensure!(
            ty == Some(&true),
            "a WASI _start function with no parameters/results is required"
        );
    }
    control.check()?;
    Ok(())
}

pub(crate) fn raw_package(bytes: Vec<u8>, digest: &Digest) -> Result<BinaryPackage> {
    validate_wasm(&bytes, true, &OperationControl::default())?;
    let id = PackageId::Hash(PackageHash::from_str(digest.as_str())?);
    let hash = wasmer_types::ModuleHash::new(&bytes);
    let command = BinaryPackageCommand::new(
        "main".into(),
        webc::metadata::Command {
            runner: "https://webc.org/runner/wasi".into(),
            annotations: Default::default(),
        },
        bytes.into(),
        hash,
        None,
        id.clone(),
        id.clone(),
    );
    Ok(BinaryPackage {
        package_ids: vec![id.clone()],
        id,
        when_cached: None,
        entrypoint_cmd: Some("main".into()),
        hash: Default::default(),
        package_mounts: None,
        commands: vec![command],
        uses: vec![],
        file_system_memory_footprint: 0,
        additional_host_mapped_directories: vec![],
    })
}
