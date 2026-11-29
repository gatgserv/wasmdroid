use super::*;
use std::collections::BTreeMap;
use wasmdroid_engine::{api::ArtifactReference, store::Digest};
use webc::{metadata::AtomSignature, v2, v3};

fn cache_image(store: &ContentStore, name: &str, bytes: &[u8], label: Option<&str>) -> Artifact {
    let digest = Digest::of(bytes);
    let size_bytes = bytes.len() as u64;
    store.ingest(bytes, &digest, size_bytes).unwrap();
    Artifact {
        reference: ArtifactReference::parse(format!("wasmer.io/test/{name}@1.0.0")).unwrap(),
        digest,
        kind: ArtifactKind::Webc,
        driver: "wasmer-local".into(),
        platform: "wasm32-wasix".into(),
        commands: Vec::new(),
        size_bytes,
        labels: label
            .map(|label| (WEBC_VERSION_LABEL.into(), label.into()))
            .into_iter()
            .collect(),
    }
}

fn v2_command(wasm: &[u8], signed_bytes: &[u8]) -> Vec<u8> {
    let hash = wasmer_types::ModuleHash::new(signed_bytes);
    let signature = AtomSignature::Sha256(hash.as_bytes().try_into().unwrap());
    let manifest = serde_json::from_value(serde_json::json!({
        "package": { "fs": [] },
        "atoms": {
            "main": { "kind": "https://webc.org/kind/wasm", "signature": signature.to_string() }
        },
        "commands": {
            "hello": {
                "runner": "https://webc.org/runner/wasi",
                "annotations": { "atom": { "name": "main" } }
            }
        }
    }))
    .unwrap();
    v2::write::Writer::default()
        .write_manifest(&manifest)
        .unwrap()
        .write_atoms(BTreeMap::from([("main".parse().unwrap(), wasm.into())]))
        .unwrap()
        .finish(v2::SignatureAlgorithm::None)
        .unwrap()
        .to_vec()
}

#[test]
fn existing_v3_root_runs_an_installed_v2_dependency_offline() {
    let temp = tempfile::tempdir().unwrap();
    let store = ContentStore::open(temp.path()).unwrap();
    let manifest = serde_json::from_value(serde_json::json!({
        "use": { "cli": "test/cli@1.0.0" }
    }))
    .unwrap();
    let bytes = v3::write::Writer::default()
        .write_manifest(&manifest)
        .unwrap()
        .write_atoms(BTreeMap::new())
        .unwrap()
        .finish(v3::SignatureAlgorithm::None)
        .unwrap();
    let root = cache_image(&store, "root", &bytes, None);
    let wasm = wasmer::wat2wasm(include_bytes!("../../../../fixtures/hello-wasi.wat")).unwrap();
    let dep = cache_image(&store, "cli", &v2_command(&wasm, &wasm), Some("2"));
    assert!(run_offline(&store, &root, std::slice::from_ref(&root), "hello", &[]).is_err());
    let result = run_offline(&store, &root, &[root.clone(), dep], "hello", &[]).unwrap();
    assert_eq!(result.exit_code, 0);
    assert_eq!(result.stdout, "Hello from WasmDroid!\n");
}

#[test]
fn rejects_unsupported_headers_distribution_mismatch_and_invalid_v2_atom_hash() {
    let temp = tempfile::tempdir().unwrap();
    let store = ContentStore::open(temp.path()).unwrap();
    let wasm = wasmer::wat2wasm(include_bytes!("../../../../fixtures/hello-wasi.wat")).unwrap();
    let bad_atom = v2_command(&wasm, b"different module");
    for (bytes, label, message) in [
        (&b"trunc"[..], None, "invalid installed WebC header"),
        (
            &b"\0webc001"[..],
            None,
            "unsupported installed WebC version",
        ),
        (
            &bad_atom[..],
            Some("3"),
            "differs from the registry distribution",
        ),
        (
            &bad_atom[..],
            Some("2"),
            "installed WebC atom digest mismatch",
        ),
    ] {
        let root = cache_image(&store, "cli", bytes, label);
        let error =
            run_offline(&store, &root, std::slice::from_ref(&root), "hello", &[]).unwrap_err();
        assert!(error.to_string().contains(message), "{error:#}");
    }
}
