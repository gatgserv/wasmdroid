use std::collections::BTreeMap;
use wasmdroid_engine::{
    api::{Artifact, ArtifactKind, ArtifactReference, InstanceSpec, InstanceState, RestartPolicy},
    session::EngineSession,
    state::{ReleasePin, ReleaseSwitch},
    store::{ContentStore, Digest},
    volumes::VolumeManager,
};

fn install(session: &EngineSession, store: &ContentStore, name: &str, command: &str) -> ReleasePin {
    let bytes = format!("\0webc003{name}");
    let pin = ReleasePin {
        reference: ArtifactReference::parse(format!("wasmer.io/{name}")).unwrap(),
        digest: Digest::of(bytes.as_bytes()),
    };
    let image = Artifact {
        reference: pin.reference.clone(),
        digest: pin.digest.clone(),
        kind: ArtifactKind::Webc,
        driver: "wasmer-local".into(),
        platform: "wasm32-wasix".into(),
        commands: vec![command.into()],
        size_bytes: bytes.len() as u64,
        labels: BTreeMap::new(),
    };
    store
        .ingest(bytes.as_bytes(), &image.digest, image.size_bytes)
        .unwrap();
    session.state().put_artifact(&image).unwrap();
    pin
}

fn fixture() -> (
    tempfile::TempDir,
    EngineSession,
    ContentStore,
    ReleaseSwitch,
) {
    let dir = tempfile::tempdir().unwrap();
    let session = EngineSession::open(dir.path()).unwrap();
    let store = ContentStore::open(session.root().join("store")).unwrap();
    let current = install(&session, &store, "demo/page@1.2.3", "serve");
    let target = install(&session, &store, "demo/page@1.11.0", "serve");
    VolumeManager::open(&session)
        .unwrap()
        .create_new("data", BTreeMap::new())
        .unwrap();
    let spec: InstanceSpec = serde_json::from_value(serde_json::json!({
        "artifact_ref":current.reference, "command":"serve", "network":"loopback",
        "env":{"KEY":"PRIVATE_MARKER"}, "args":["PRIVATE_ARGUMENT"],
        "ports":[{"instance_port":8080,"host_port":8888,"protocol":"tcp"}],
        "mounts":[{"source":{"type":"volume","source":"data"},"target":"/data","read_only":false}],
        "internet_access":true,"lan_access":true,"restart_policy":"always","start_on_boot":true
    }))
    .unwrap();
    let db = session.state();
    let version = db.create_instance("app", &spec).unwrap().version;
    let identity = db.browser_identity("app").unwrap();
    (
        dir,
        session,
        store,
        ReleaseSwitch {
            current,
            target,
            version,
            identity,
            rollback: false,
        },
    )
}

#[test]
fn upgrade_and_rollback_pin_the_previous_package_and_revoke_old_authority() {
    let (_dir, session, store, mut change) = fixture();
    let db = session.state();
    let version = db.switch_service_release(&store, "app", &change).unwrap();
    assert_eq!(version, change.version + 1);
    let updated = db.instance("app").unwrap();
    assert_eq!(updated.spec.artifact_ref, change.target.reference);
    assert_eq!(updated.state, InstanceState::Created);
    assert!(
        !updated.spec.start_on_boot && !updated.spec.internet_access && !updated.spec.lan_access
    );
    assert_eq!(updated.spec.restart_policy, RestartPolicy::No);
    assert_eq!(updated.spec.ports[0].host_port, 0);
    assert_eq!(updated.spec.env["KEY"], "PRIVATE_MARKER");
    assert_eq!(db.volume_references("data").unwrap(), ["app"]);
    assert_ne!(change.identity, db.browser_identity("app").unwrap());
    assert_eq!(
        db.previous_release("app").unwrap(),
        Some(change.current.clone())
    );
    assert!(db.remove_artifact(&change.current.reference).is_err());
    assert!(db.switch_service_release(&store, "app", &change).is_err());
    change.identity = db.browser_identity("app").unwrap();
    change.version = version;
    std::mem::swap(&mut change.current, &mut change.target);
    assert!(db.switch_service_release(&store, "app", &change).is_err());
    change.rollback = true;
    let restored = db.switch_service_release(&store, "app", &change).unwrap();
    assert_eq!(
        db.instance("app").unwrap().spec.artifact_ref,
        change.target.reference
    );
    assert!(
        !serde_json::to_string(&db.events_after(0, 100).unwrap())
            .unwrap()
            .contains("PRIVATE")
    );
    db.remove_instance("app", restored).unwrap();
    db.remove_artifact(&change.current.reference).unwrap();
}

#[test]
fn different_package_prerelease_missing_command_and_forged_rollback_stay_stopped() {
    let (_dir, session, store, mut change) = fixture();
    let db = session.state();
    for (name, cmd, rollback) in [
        ("other/page@4.1.1", "serve", false),
        ("demo/page@2.0.0-beta.1", "serve", false),
        ("demo/page@1.0.0", "serve", false),
        ("demo/page@1.0.0", "serve", true),
        ("demo/page@3.0.0", "other", false),
        ("demo/page@1.2.3+build2", "serve", false),
    ] {
        change.target = install(&session, &store, name, cmd);
        change.rollback = rollback;
        assert!(db.switch_service_release(&store, "app", &change).is_err());
    }
    assert_eq!(db.instance("app").unwrap().version, change.version);
    assert_eq!(db.previous_release("app").unwrap(), None);
}

#[test]
fn invalid_pin_stale_identity_and_corrupt_file_leave_metadata_untouched() {
    let (_dir, session, store, mut change) = fixture();
    let db = session.state();
    let original = change.target.clone();
    change.target.digest = Digest::of(b"wrong");
    assert!(db.switch_service_release(&store, "app", &change).is_err());
    change.target = original;
    let identity = std::mem::replace(&mut change.identity, "other".into());
    assert!(db.switch_service_release(&store, "app", &change).is_err());
    change.identity = identity;
    std::fs::write(store.path(&change.target.digest), b"bad").unwrap();
    assert!(db.switch_service_release(&store, "app", &change).is_err());
    assert_eq!(db.browser_identity("app").unwrap(), change.identity);
    assert_eq!(db.instance("app").unwrap().version, change.version);
}

#[test]
fn ready_and_starting_instances_cannot_be_switched() {
    let (_dir, session, store, mut change) = fixture();
    let db = session.state();
    db.begin_authorized_run(
        "app",
        change.version,
        0,
        "generation",
        Some(6),
        wasmdroid_engine::state::RunStartSource::Manual,
    )
    .unwrap();
    assert!(db.switch_service_release(&store, "app", &change).is_err());
    let ports = db.instance("app").unwrap().spec.ports;
    change.version = db
        .ready_authorized_run("app", change.version, "generation", &ports)
        .unwrap()
        .version;
    assert!(db.switch_service_release(&store, "app", &change).is_err());
    assert_eq!(
        db.instance("app").unwrap().spec.artifact_ref,
        change.current.reference
    );
}
