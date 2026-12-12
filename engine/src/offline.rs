use crate::{
    EngineError, Result,
    api::{Artifact, ArtifactKind, InstanceState},
    installer::DEPENDENCIES_LABEL,
    local_import,
    operation::OperationControl,
    registry::{Registry, ResolvedArtifact, wasmer::WEBC_VERSION_LABEL},
    state::{ApplicationTarget, StateDb},
    store::{ContentStore, InstallBudget},
};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::File,
    io::Read,
};

#[derive(Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum FileStatus {
    Available,
    Missing,
    Corrupt,
}
#[derive(Debug, Deserialize, Serialize)]
pub struct OfflineFile {
    pub reference: crate::api::ArtifactReference,
    pub digest: crate::store::Digest,
    pub status: FileStatus,
    pub repairable: bool,
}

fn header_matches(image: &Artifact, header: &[u8; 8]) -> bool {
    match image.kind {
        ArtifactKind::Wasm => header == b"\0asm\x01\0\0\0",
        ArtifactKind::Webc => {
            let version = match header {
                b"\0webc002" => "2",
                b"\0webc003" => "3",
                _ => return false,
            };
            image
                .labels
                .get(WEBC_VERSION_LABEL)
                .is_none_or(|pin| pin == version)
        }
        _ => false,
    }
}
fn inspect(store: &ContentStore, image: &Artifact) -> Result<OfflineFile> {
    let status = match File::open(store.path(&image.digest)) {
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => FileStatus::Missing,
        Err(e) => return Err(e.into()),
        Ok(mut file) => {
            let mut header = [0; 8];
            if file.metadata()?.len() != image.size_bytes || image.size_bytes < 8 {
                FileStatus::Corrupt
            } else {
                file.read_exact(&mut header)?;
                if !header_matches(image, &header) {
                    FileStatus::Corrupt
                } else {
                    match store.verify_reader(
                        header.as_slice().chain(file),
                        &image.digest,
                        image.size_bytes,
                        &OperationControl::default(),
                    ) {
                        Ok(n) if n == image.size_bytes => FileStatus::Available,
                        Ok(_) | Err(EngineError::DigestMismatch { .. }) => FileStatus::Corrupt,
                        Err(e) => return Err(e),
                    }
                }
            }
        }
    };
    let pinned = image
        .reference
        .as_str()
        .strip_prefix("wasmer.io/")
        .and_then(|name| name.rsplit_once('@'))
        .is_some_and(|(_, v)| semver::Version::parse(v).is_ok());
    Ok(OfflineFile {
        reference: image.reference.clone(),
        digest: image.digest.clone(),
        repairable: status != FileStatus::Available && pinned && image.kind == ArtifactKind::Webc,
        status,
    })
}

fn selected(state: &StateDb, target: &ApplicationTarget) -> Result<Vec<Artifact>> {
    let mut selected = BTreeMap::new();
    for member in state.resolve_application_target(target)?.members {
        let instance = state.instance(&member.id)?;
        if !matches!(
            instance.state,
            InstanceState::Created | InstanceState::Exited | InstanceState::Dead
        ) {
            return Err(EngineError::Conflict(
                "Stop the application before checking offline availability".into(),
            ));
        }
        let root = state.artifact(&instance.spec.artifact_ref)?;
        crate::stacks::validate_worker_artifact_pin(&instance.spec, &root)?;
        select_graph(state, root, &mut selected)?;
    }
    Ok(selected.into_values().collect())
}
fn select_graph(
    state: &StateDb,
    root: Artifact,
    selected: &mut BTreeMap<String, Artifact>,
) -> Result<()> {
    let mut pending = vec![root];
    let mut seen = BTreeSet::new();
    let mut graph_bytes = 0u64;
    while let Some(image) = pending.pop() {
        if !seen.insert(image.reference.as_str().to_owned()) {
            continue;
        }
        graph_bytes = graph_bytes
            .checked_add(image.size_bytes)
            .ok_or_else(|| EngineError::Invalid("installed package graph size overflow".into()))?;
        if graph_bytes > crate::installer::InstallLimits::default().max_graph_bytes
            || seen.len() > 32
            || selected.len() >= 1024
            || image.size_bytes > local_import::MAX_IMPORT_BYTES
        {
            return Err(EngineError::Invalid(
                "installed package graph exceeds verification limit".into(),
            ));
        }
        if image.reference == local_import::reference(&image.digest)? {
            pending.extend(local_import::graph(state, &image)?.into_iter().skip(1));
        } else if let Some(raw) = image.labels.get(DEPENDENCIES_LABEL) {
            if raw.len() > 32 * 1024 {
                return Err(EngineError::Invalid(
                    "installed dependency metadata exceeds limit".into(),
                ));
            }
            let deps: Vec<crate::api::ArtifactReference> = serde_json::from_str(raw)?;
            if deps.len() > 31 {
                return Err(EngineError::Invalid(
                    "installed dependency count exceeds limit".into(),
                ));
            }
            for dep in deps {
                pending.push(state.artifact(&dep)?);
            }
        }
        selected.insert(image.reference.as_str().to_owned(), image);
    }
    Ok(())
}

/// The caller retains the installation lease through metadata publication.
pub(crate) fn verify_release(state: &StateDb, store: &ContentStore, root: Artifact) -> Result<()> {
    let mut selected = BTreeMap::new();
    select_graph(state, root, &mut selected)?;
    for item in selected.values() {
        if inspect(store, item)?.status != FileStatus::Available {
            return Err(EngineError::Conflict(
                "installed release needs repair".into(),
            ));
        }
    }
    Ok(())
}

pub fn verify(
    state: &StateDb,
    store: &ContentStore,
    target: &ApplicationTarget,
) -> Result<Vec<OfflineFile>> {
    let _lease = store.installation_lease()?;
    selected(state, target)?
        .iter()
        .map(|image| inspect(store, image))
        .collect()
}
struct ExactLength<R> {
    reader: R,
    remaining: u64,
}
impl<R: Read> Read for ExactLength<R> {
    fn read(&mut self, buffer: &mut [u8]) -> std::io::Result<usize> {
        let count = self.reader.read(buffer)?;
        if count == 0 && self.remaining != 0 && !buffer.is_empty() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::UnexpectedEof,
                "repair download is truncated",
            ));
        }
        self.remaining = self.remaining.checked_sub(count as u64).ok_or_else(|| {
            std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "repair download exceeds installed size",
            )
        })?;
        Ok(count)
    }
}

pub fn repair(
    state: &StateDb,
    store: &ContentStore,
    target: &ApplicationTarget,
    registry: &dyn Registry,
    resolve_pinned: impl Fn(&Artifact) -> Result<ResolvedArtifact>,
    budget: InstallBudget,
    reviewed: &[OfflineFile],
) -> Result<Vec<OfflineFile>> {
    let _lease = store.installation_lease()?;
    let mut writer = store.writer()?;
    let control = OperationControl::default();
    let images = selected(state, target)?;
    // Reports are emitted in reference order. Check the complete reviewed closure
    // before opening a network stream or changing an immutable cache entry.
    if images.len() != reviewed.len()
        || images
            .iter()
            .zip(reviewed)
            .any(|(image, file)| image.reference != file.reference || image.digest != file.digest)
    {
        return Err(EngineError::Conflict(
            "installed package pins changed; verify the application again".into(),
        ));
    }
    for (image, file) in images.into_iter().zip(reviewed) {
        if !file.repairable
            || file.status == FileStatus::Available
            || !inspect(store, &image)?.repairable
        {
            continue;
        }
        store.check_write_admission(&writer, budget, image.size_bytes, &control)?;
        let remote = resolve_pinned(&image)?;
        if remote.artifact.reference != image.reference
            || remote.artifact.digest != image.digest
            || remote.artifact.size_bytes != image.size_bytes
        {
            return Err(EngineError::Conflict(
                "registry no longer offers the exact pinned artifact".into(),
            ));
        }
        let mut input = registry.download(&remote)?;
        let mut header = [0; 8];
        input.read_exact(&mut header)?;
        if !header_matches(&image, &header) {
            return Err(EngineError::Invalid(
                "repair download has the wrong package header".into(),
            ));
        }
        store.ingest_controlled(
            ExactLength {
                reader: header.as_slice().chain(input),
                remaining: image.size_bytes,
            },
            &image.digest,
            image.size_bytes,
            &mut writer,
            budget,
            &control,
        )?;
    }
    verify(state, store, target)
}
