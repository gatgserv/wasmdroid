// SPDX-License-Identifier: Apache-2.0
use std::{
    fs,
    io::{Read, Write},
    net::{Shutdown, TcpListener, TcpStream},
    path::PathBuf,
    sync::atomic::{AtomicU64, Ordering},
    thread,
    time::Duration,
};
use wasmdroid_notes_db::{
    database_connection, web_connection, Database, MAX_DATA, MAX_JOURNAL, MAX_KEYS, MAX_VALUE,
};

static NEXT: AtomicU64 = AtomicU64::new(0);
struct Directory(PathBuf);
impl Directory {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!(
            "wasmdroid-notes-fixture-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&path).unwrap();
        Self(path)
    }
    fn journal(&self) -> PathBuf {
        self.0.join("notes-v1.journal")
    }
}
impl Drop for Directory {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.0).unwrap();
    }
}

#[test]
fn replacement_empty_unicode_and_restart_preserve_committed_values() {
    let dir = Directory::new();
    let mut db = Database::open(&dir.0).unwrap();
    db.put("main", "First α note".as_bytes()).unwrap();
    db.put("peer", b"Unchanged peer").unwrap();
    db.put("main", b"").unwrap();
    drop(db);
    let db = Database::open(&dir.0).unwrap();
    assert_eq!(db.get("main").unwrap(), Some(b"".as_slice()));
    assert_eq!(db.get("peer").unwrap(), Some(b"Unchanged peer".as_slice()));
    assert_eq!(db.get("missing").unwrap(), None);
}

#[test]
fn every_interrupted_tail_recovers_only_complete_records_and_accepts_a_new_write() {
    let original = Directory::new();
    let mut db = Database::open(&original.0).unwrap();
    db.put("main", b"Committed").unwrap();
    let prefix = fs::read(original.journal()).unwrap();
    db.put("main", b"Second complete value").unwrap();
    drop(db);
    let full = fs::read(original.journal()).unwrap();
    for cut in prefix.len()..full.len() {
        let target = Directory::new();
        fs::write(target.journal(), &full[..cut]).unwrap();
        let mut recovered = Database::open(&target.0).unwrap();
        assert_eq!(
            recovered.get("main").unwrap(),
            Some(b"Committed".as_slice()),
            "cut {cut}"
        );
        assert_eq!(fs::read(target.journal()).unwrap(), prefix);
        recovered.put("after", b"Recovery write").unwrap();
        drop(recovered);
        assert_eq!(
            Database::open(&target.0).unwrap().get("after").unwrap(),
            Some(b"Recovery write".as_slice())
        );
    }
}

#[test]
fn complete_corruption_fails_without_truncating_or_overwriting() {
    let dir = Directory::new();
    let mut db = Database::open(&dir.0).unwrap();
    db.put("main", b"Secret note").unwrap();
    drop(db);
    let mut corrupt = fs::read(dir.journal()).unwrap();
    corrupt[25] ^= 1;
    fs::write(dir.journal(), &corrupt).unwrap();
    assert!(Database::open(&dir.0).is_err());
    assert_eq!(fs::read(dir.journal()).unwrap(), corrupt);
}

#[test]
fn unrelated_short_file_and_unknown_tail_are_preserved_on_rejection() {
    let dir = Directory::new();
    fs::write(dir.journal(), b"User content").unwrap();
    assert!(Database::open(&dir.0).is_err());
    assert_eq!(fs::read(dir.journal()).unwrap(), b"User content");
    fs::write(dir.journal(), b"").unwrap();
    let mut db = Database::open(&dir.0).unwrap();
    db.put("main", b"Committed").unwrap();
    drop(db);
    let mut bytes = fs::read(dir.journal()).unwrap();
    bytes.extend_from_slice(b"unknown");
    fs::write(dir.journal(), &bytes).unwrap();
    assert!(Database::open(&dir.0).is_err());
    assert_eq!(fs::read(dir.journal()).unwrap(), bytes);
}

#[test]
fn note_limits_invalid_utf8_and_path_keys_do_not_mutate_existing_data() {
    let dir = Directory::new();
    let mut db = Database::open(&dir.0).unwrap();
    db.put("main", b"Kept").unwrap();
    let before = fs::read(dir.journal()).unwrap();
    for key in ["", "../main", "a/b", "a\\b", "bad.name", "with space"] {
        assert!(db.put(key, b"x").is_err());
    }
    assert!(db.put("main", &[255]).is_err());
    assert!(db.put("main", &vec![b'a'; MAX_VALUE + 1]).is_err());
    assert_eq!(fs::read(dir.journal()).unwrap(), before);
    assert_eq!(db.get("main").unwrap(), Some(b"Kept".as_slice()));
}

#[test]
fn total_key_and_journal_capacity_are_explicit_and_same_value_retry_is_idempotent() {
    let dir = Directory::new();
    let mut db = Database::open(&dir.0).unwrap();
    for n in 0..MAX_KEYS {
        db.put(&format!("k{n}"), b"").unwrap();
    }
    assert!(db.put("overflow", b"").is_err());
    for n in 0..MAX_DATA / MAX_VALUE {
        db.put(&format!("k{n}"), &vec![b'a'; MAX_VALUE]).unwrap();
    }
    assert!(db.put("k63", b"x").is_err());
    drop(db);
    let journal = Directory::new();
    let mut db = Database::open(&journal.0).unwrap();
    let mut last = vec![b'a'; MAX_VALUE];
    for n in 0..400 {
        let next = vec![if n % 2 == 0 { b'a' } else { b'b' }; MAX_VALUE];
        if db.put("main", &next).is_err() {
            break;
        }
        last = next;
    }
    let before = fs::metadata(journal.journal()).unwrap().len();
    assert!(before <= MAX_JOURNAL as u64);
    assert!(before > (MAX_JOURNAL - MAX_VALUE - 64) as u64);
    db.put("main", &last).unwrap();
    assert_eq!(fs::metadata(journal.journal()).unwrap().len(), before);
    assert_eq!(db.get("main").unwrap(), Some(last.as_slice()));
}

fn serve_db(dir: &Directory, count: usize) -> (String, thread::JoinHandle<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let endpoint = listener.local_addr().unwrap().to_string();
    let mut db = Database::open(&dir.0).unwrap();
    let task = thread::spawn(move || {
        for _ in 0..count {
            database_connection(listener.accept().unwrap().0, &mut db).unwrap();
        }
    });
    (endpoint, task)
}
fn http(endpoint: &str, bytes: &[u8]) -> Vec<u8> {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let address = listener.local_addr().unwrap();
    let database = endpoint.to_string();
    let task = thread::spawn(move || {
        web_connection(listener.accept().unwrap().0, &database).unwrap();
    });
    let mut stream = TcpStream::connect(address).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    stream.write_all(bytes).unwrap();
    stream.shutdown(Shutdown::Write).unwrap();
    let mut result = Vec::new();
    stream.read_to_end(&mut result).unwrap();
    task.join().unwrap();
    result
}
fn body(response: &[u8]) -> &[u8] {
    let position = response
        .windows(4)
        .position(|bytes| bytes == b"\r\n\r\n")
        .unwrap();
    &response[position + 4..]
}
fn put(value: &str) -> Vec<u8> {
    format!("PUT /v1/notes/main HTTP/1.1\r\nHost: 127.0.0.1:8080\r\nX-WasmDroid-Note: 1\r\nContent-Type: text/plain;charset=UTF-8\r\nContent-Length: {}\r\n\r\n{value}", value.len()).into_bytes()
}

#[test]
fn real_tcp_web_database_save_restart_read_and_peer_dataset_isolation() {
    let dir = Directory::new();
    let peer = Directory::new();
    Database::open(&peer.0)
        .unwrap()
        .put("main", b"Other app")
        .unwrap();
    let (endpoint, task) = serve_db(&dir, 2);
    let missing = http(
        &endpoint,
        b"GET /v1/notes/main HTTP/1.1\r\nHost: localhost\r\n\r\n",
    );
    assert!(missing.starts_with(b"HTTP/1.1 404"));
    assert!(http(&endpoint, &put("A persistent α note")).starts_with(b"HTTP/1.1 200"));
    task.join().unwrap();
    // Database owner and listener were dropped. Reopen the same private files.
    let (endpoint, restarted) = serve_db(&dir, 1);
    let read = http(
        &endpoint,
        b"GET /v1/notes/main HTTP/1.1\r\nHost: localhost\r\n\r\n",
    );
    assert_eq!(body(&read), "A persistent α note".as_bytes());
    restarted.join().unwrap();
    assert_eq!(
        Database::open(&peer.0).unwrap().get("main").unwrap(),
        Some(b"Other app".as_slice())
    );
}

#[test]
fn page_is_local_and_malformed_or_cross_origin_mutations_never_reach_database() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    listener.set_nonblocking(true).unwrap();
    let endpoint = listener.local_addr().unwrap().to_string();
    let page = http(&endpoint, b"GET / HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(page.starts_with(b"HTTP/1.1 200"));
    assert!(std::str::from_utf8(body(&page))
        .unwrap()
        .contains("Private notes"));
    let malformed: &[&[u8]] = &[
        b"PUT /v1/notes/main HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1\r\n\r\nx",
        b"OPTIONS /v1/notes/main HTTP/1.1\r\nHost: localhost\r\n\r\n",
        b"GET /v1/notes/../main HTTP/1.1\r\nHost: localhost\r\n\r\n",
        b"PUT /v1/notes/main HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nContent-Length: 1\r\n\r\n",
        b"GET / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n",
        b"GET / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 99999999\r\n\r\n",
    ];
    for request in malformed {
        let response = http(&endpoint, request);
        assert!(!response.starts_with(b"HTTP/1.1 200"));
        assert!(!response
            .windows(27)
            .any(|bytes| bytes == b"Access-Control-Allow-Origin"));
    }
    assert_eq!(
        listener.accept().unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );
}

#[test]
fn unavailable_database_is_a_truthful_failure_not_an_empty_success() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let endpoint = listener.local_addr().unwrap().to_string();
    drop(listener);
    assert!(http(
        &endpoint,
        b"GET /v1/notes/main HTTP/1.1\r\nHost: localhost\r\n\r\n"
    )
    .starts_with(b"HTTP/1.1 503"));
}
