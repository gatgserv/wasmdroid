use serde_json::{Value, json};
use std::fs;
use wasmdroid_engine::{
    api::{Artifact, ArtifactKind, ArtifactReference, InstanceSpec},
    data_tools::apply,
    session::EngineSession,
    store::Digest,
    volumes::VolumeManager,
};

fn setup() -> (tempfile::TempDir, EngineSession) {
    let dir = tempfile::tempdir().unwrap();
    let session = EngineSession::open(dir.path()).unwrap();
    VolumeManager::open(&session)
        .unwrap()
        .create_new("files", Default::default())
        .unwrap();
    (dir, session)
}
fn call(session: &EngineSession, path: &str, request: Value) -> wasmdroid_engine::Result<Value> {
    Ok(serde_json::from_str(&apply(
        session,
        "files",
        path,
        &request.to_string(),
    )?)?)
}

#[test]
fn editor_compares_current_digest_and_stages_utf8_atomically() {
    let (_dir, s) = setup();
    let save = json!({"op":"save","text":"Café 🎶"});
    let created = call(&s, "page/index.php", save.clone()).unwrap();
    assert!(call(&s, "page/index.php", save).is_err());
    let file = call(&s, "page/index.php", json!({"op":"read"})).unwrap();
    assert_eq!(file["digest"], created["digest"]);
    assert_eq!(file["text"], "Café 🎶");
    let edit = json!({"op":"save","text":"abc\n","expected":file["digest"]});
    call(&s, "page/index.php", edit.clone()).unwrap();
    assert!(call(&s, "page/index.php", edit).is_err());
    assert_eq!(
        call(&s, "page/index.php", json!({"op":"read"})).unwrap()["text"],
        "abc\n"
    );
}

#[test]
fn editor_blocks_binary_traversal_large_payload_and_live_volume() {
    let (dir, s) = setup();
    fs::write(dir.path().join("volumes/data/files/bin"), [0, 1, 2]).unwrap();
    for file in ["bin", "../bin", "/bin"] {
        assert!(call(&s, file, json!({"op":"read"})).is_err());
    }
    assert!(call(&s, "data", json!({"op":"save","text":"q".repeat(131073)})).is_err());
    let _locked = VolumeManager::open(&s)
        .unwrap()
        .lease("files", false)
        .unwrap();
    assert!(call(&s, "data", json!({"op":"save","text":"x"})).is_err());
}

#[test]
fn rename_rejects_replacement_and_stale_identity() {
    let (_dir, s) = setup();
    for name in ["nested/a", "nested/b"] {
        call(&s, name, json!({"op":"save","text":"a"})).unwrap();
    }
    let meta = VolumeManager::open(&s)
        .unwrap()
        .exclusive("files")
        .unwrap()
        .metadata("nested/a")
        .unwrap();
    let rename = |name: &str, ts: u64| {
        call(
            &s,
            "nested/a",
            json!({"op":"rename","name":name,"modified_ns":ts,"expected_size":meta.len}),
        )
    };
    assert!(rename("b", meta.modified_ns).is_err());
    assert!(rename("c", meta.modified_ns + 1).is_err());
    assert!(rename("../other", meta.modified_ns).is_err());
    rename("c", meta.modified_ns).unwrap();
    assert_eq!(
        call(&s, "nested/c", json!({"op":"read"})).unwrap()["text"],
        "a"
    );
}

#[test]
fn sqlite_browses_paged_results_and_updates_using_bound_values() {
    let (dir, s) = setup();
    let path = dir.path().join("volumes/data/files/app.db");
    let db = rusqlite::Connection::open(&path).unwrap();
    db.execute_batch(
        "CREATE TABLE entry (note TEXT, n INTEGER); INSERT INTO entry VALUES ('one',1);",
    )
    .unwrap();
    for n in 2..20 {
        db.execute("INSERT INTO entry VALUES('more',?1)", [n])
            .unwrap();
    }
    drop(db);
    let list = call(&s, "app.db", json!({"op":"browse"})).unwrap();
    assert_eq!(list["tables"], json!(["entry"]));
    let first = call(&s, "app.db", json!({"op":"browse","table":"entry"})).unwrap();
    assert_eq!(first["more"], true);
    assert_eq!(first["rows"][0]["cells"][0]["value"], "one");
    let update = json!({"op":"update","table":"entry","expected":list["digest"],"column":"note","row":1,"value":"O'Brien","offset":0});
    let changed = call(&s, "app.db", update.clone()).unwrap();
    assert_eq!(changed["rows"][0]["cells"][0]["value"], "O'Brien");
    assert!(call(&s, "app.db", update).is_err());
    assert_eq!(
        rusqlite::Connection::open(path)
            .unwrap()
            .query_row("SELECT note FROM entry WHERE n=1", [], |r| r
                .get::<_, String>(0))
            .unwrap(),
        "O'Brien"
    );
}

#[test]
fn sqlite_rejects_sidecars_and_disables_trigger_writes() {
    let (dir, s) = setup();
    let path = dir.path().join("volumes/data/files/app.db");
    rusqlite::Connection::open(&path).unwrap().execute_batch("CREATE TABLE t(msg TEXT); INSERT INTO t VALUES('hi'); CREATE TRIGGER t1 AFTER UPDATE ON t BEGIN DELETE FROM t; END;").unwrap();
    let before = fs::read(&path).unwrap();
    let page = call(&s, "app.db", json!({"op":"browse","table":"t"})).unwrap();
    assert_eq!(page["editable"], false);
    assert!(call(&s,"app.db",json!({"op":"update","table":"t","expected":page["digest"],"column":"msg","row":1,"value":"end","offset":0})).is_err());
    fs::write(path.with_extension("db-journal"), b"journal").unwrap();
    assert!(call(&s, "app.db", json!({"op":"browse"})).is_err());
    assert_eq!(fs::read(path).unwrap(), before);
}

#[test]
fn project_import_rechecks_digest_and_forbids_automatic_authority() {
    let (_dir, s) = setup();
    let reference = ArtifactReference::parse("wasmer.io/test/web@1.2.3").unwrap();
    let digest = Digest::of(b"project");
    s.state()
        .put_artifact(&Artifact {
            reference: reference.clone(),
            digest: digest.clone(),
            kind: ArtifactKind::Webc,
            driver: "test".into(),
            platform: "wasi".into(),
            commands: vec!["php".into()],
            size_bytes: 7,
            labels: Default::default(),
        })
        .unwrap();
    let mut spec: InstanceSpec =
        serde_json::from_value(json!({"artifact_ref":reference,"command":"php"})).unwrap();
    assert!(
        s.state()
            .create_project("copy", &spec, &Digest::of(b"new"))
            .is_err()
    );
    spec.start_on_boot = true;
    assert!(s.state().create_project("copy", &spec, &digest).is_err());
    spec.start_on_boot = false;
    spec.internet_access = true;
    assert!(s.state().create_project("copy", &spec, &digest).is_err());
    spec.internet_access = false;
    spec.env.insert("SECRET".into(), "hidden".into());
    assert!(s.state().create_project("copy", &spec, &digest).is_err());
    spec.env.clear();
    spec.env
        .insert("SCRIPT_FILENAME".into(), "/public/index.php".into());
    spec.env.insert("DOCUMENT_ROOT".into(), "/public".into());
    assert_eq!(
        s.state()
            .create_project("copy", &spec, &digest)
            .unwrap()
            .state,
        wasmdroid_engine::api::InstanceState::Created
    );
}

#[test]
fn sqlite_refuses_replace_cascade_and_blob_edits() {
    let (dir, s) = setup();
    let path = dir.path().join("volumes/data/files/app.db");
    rusqlite::Connection::open(&path)
        .unwrap()
        .execute_batch(
            "
        CREATE TABLE t(k TEXT UNIQUE ON CONFLICT REPLACE, b BLOB);
        CREATE TABLE refs(k TEXT REFERENCES t(k) ON UPDATE CASCADE);
        INSERT INTO t VALUES('one', X'01'),('two', X'02');
        INSERT INTO refs VALUES('one');",
        )
        .unwrap();
    let before = fs::read(&path).unwrap();
    let page = call(&s, "app.db", json!({"op":"browse","table":"t"})).unwrap();
    for (column, value) in [("k", "two"), ("k", "new"), ("b", "changed")] {
        assert!(call(&s,"app.db",json!({"op":"update","table":"t","expected":page["digest"],"column":column,"row":1,"value":value,"offset":0})).is_err());
        assert_eq!(fs::read(&path).unwrap(), before);
    }
}
