//! Offline verification runs without a registry object. Repair downloads individual
//! damaged pins, never resolves dependencies or publishes new database metadata.
use std::{
    collections::BTreeMap,
    io::{Cursor, Read},
    sync::atomic::{AtomicUsize, Ordering},
};
use wasmdroid_engine::{
    Result,
    api::{Artifact, ArtifactKind, ArtifactReference, InstanceSpec, InstanceState},
    installer::DEPENDENCIES_LABEL,
    offline::{self, FileStatus},
    registry::{
        PackageRequirement, Registry, ResolvedArtifact, SearchPage, wasmer::WEBC_VERSION_LABEL,
    },
    session::EngineSession,
    state::ApplicationTargetKind,
    store::{ContentStore, Digest, InstallBudget},
};

struct Downloads(AtomicUsize);
impl Registry for Downloads {
    fn search(&self, _: &str, _: Option<&str>, _: u32) -> Result<SearchPage> {
        panic!("unexpected registry search")
    }
    fn resolve(&self, _: &ArtifactReference) -> Result<ResolvedArtifact> {
        panic!("unexpected mutable resolution")
    }
    fn resolve_requirement(&self, _: &PackageRequirement) -> Result<ResolvedArtifact> {
        panic!("unexpected dependency resolution")
    }
    fn download(&self, _: &ResolvedArtifact) -> Result<Box<dyn Read + Send>> {
        self.0.fetch_add(1, Ordering::SeqCst);
        Ok(Box::new(Cursor::new(b"\0webc002dependency")))
    }
}
fn image(name: &str, bytes: &[u8]) -> Artifact {
    Artifact {
        reference: ArtifactReference::parse(format!("wasmer.io/fixture/{name}@1.0.0")).unwrap(),
        digest: Digest::of(bytes),
        kind: ArtifactKind::Webc,
        driver: "wasmer-local".into(),
        platform: "wasm32-wasix".into(),
        commands: vec!["run".into()],
        size_bytes: bytes.len() as u64,
        labels: BTreeMap::from([(WEBC_VERSION_LABEL.into(), "2".into())]),
    }
}
#[test]
fn verifies_closure_and_repairs_only_reviewed_identity_without_starting() {
    let directory = tempfile::tempdir().unwrap();
    let session = EngineSession::open(directory.path()).unwrap();
    let db = session.state();
    let store = ContentStore::open(session.root().join("store")).unwrap();
    let mut root = image("app", b"\0webc002app");
    let dependency = image("lib", b"\0webc002dependency");
    let unrelated = image("unrelated", b"\0webc002unused");
    root.labels.insert(
        DEPENDENCIES_LABEL.into(),
        serde_json::to_string(&[&dependency.reference]).unwrap(),
    );
    for image in [&root, &dependency, &unrelated] {
        db.put_artifact(image).unwrap();
    }
    std::fs::write(store.path(&root.digest), b"\0webc002app").unwrap();
    let spec: InstanceSpec =
        serde_json::from_value(serde_json::json!({"artifact_ref":root.reference,"command":"run"}))
            .unwrap();
    let instance = db.create_instance("app", &spec).unwrap();
    let target = db
        .application_target(ApplicationTargetKind::Application, "app")
        .unwrap()
        .target;
    let check = || offline::verify(db, &store, &target).unwrap();
    assert_eq!(check().len(), 2);
    assert_eq!(check()[0].status, FileStatus::Available);
    assert_eq!(check()[1].status, FileStatus::Missing);
    std::fs::write(store.path(&dependency.digest), b"\0webc002dependencY").unwrap();
    assert_eq!(check()[1].status, FileStatus::Corrupt);
    assert!(check()[1].repairable);
    let reviewed = check();
    let mut wrong_header = root.clone();
    wrong_header
        .labels
        .insert(WEBC_VERSION_LABEL.into(), "3".into());
    db.put_artifact(&wrong_header).unwrap();
    assert_eq!(check()[0].status, FileStatus::Corrupt);
    db.put_artifact(&root).unwrap();
    let downloads = Downloads(AtomicUsize::new(0));
    let budget = InstallBudget {
        max_new_bytes: dependency.size_bytes,
        max_store_bytes: None,
    };
    let resolve = |image: Artifact| ResolvedArtifact {
        artifact: image,
        download_url: String::new(),
        dependencies: vec![],
    };
    assert!(
        offline::repair(
            db,
            &store,
            &target,
            &downloads,
            |_| panic!("stale reports cannot resolve registry packages"),
            budget,
            &reviewed[..1]
        )
        .is_err()
    );
    assert!(
        offline::repair(
            db,
            &store,
            &target,
            &downloads,
            |_| Ok(resolve(unrelated.clone())),
            budget,
            &reviewed
        )
        .is_err()
    );
    assert_eq!(downloads.0.load(Ordering::SeqCst), 0);
    let repaired = offline::repair(
        db,
        &store,
        &target,
        &downloads,
        |image| Ok(resolve(image.clone())),
        budget,
        &reviewed,
    )
    .unwrap();
    assert!(
        repaired
            .iter()
            .all(|file| file.status == FileStatus::Available)
    );
    assert_eq!(downloads.0.load(Ordering::SeqCst), 1);
    assert_eq!(db.instance("app").unwrap().state, InstanceState::Created);
    assert_eq!(db.instance("app").unwrap().version, instance.version);
    db.start_instance("app", instance.version, &[]).unwrap();
    assert!(offline::verify(db, &store, &target).is_err());
}
