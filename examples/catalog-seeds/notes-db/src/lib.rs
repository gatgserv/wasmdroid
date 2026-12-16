// SPDX-License-Identifier: Apache-2.0
//! First-party demonstration, not a general SQL/database or sandbox library.
use std::{
    collections::BTreeMap,
    fs::{self, File, OpenOptions},
    io::{self, Read, Seek, SeekFrom, Write},
    net::{TcpStream, ToSocketAddrs},
    path::Path,
    time::{Duration, Instant},
};

pub const MAX_VALUE: usize = 4096;
pub const MAX_KEYS: usize = 64;
pub const MAX_DATA: usize = 65536;
pub const MAX_JOURNAL: usize = 1024 * 1024;
const MAX_HEADERS: usize = 4096;
const MAGIC: &[u8; 8] = b"WDNOTE01";
const FOOTER: &[u8; 4] = b"DONE";
const TIMEOUT: Duration = Duration::from_secs(3);
pub const PAGE: &str = include_str!("../index.html");

fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}
fn valid_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= 32
        && key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
}
fn crc32(bytes: &[u8]) -> u32 {
    let mut result = !0u32;
    for byte in bytes {
        result ^= u32::from(*byte);
        for _ in 0..8 {
            result = (result >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(result & 1));
        }
    }
    !result
}
fn record(sequence: u64, key: &str, value: &[u8]) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(33 + key.len() + value.len());
    bytes.extend_from_slice(MAGIC);
    bytes.extend_from_slice(&sequence.to_le_bytes());
    bytes.push(key.len() as u8);
    bytes.extend_from_slice(&(value.len() as u32).to_le_bytes());
    bytes.extend_from_slice(key.as_bytes());
    bytes.extend_from_slice(value);
    bytes.extend_from_slice(&crc32(&bytes).to_le_bytes());
    bytes.extend_from_slice(FOOTER);
    bytes
}

/// One writer per private volume. A failed write/sync poisons this handle;
/// restart replays complete records and only truncates an incomplete final one.
pub struct Database {
    file: File,
    values: BTreeMap<String, Vec<u8>>,
    sequence: u64,
    bytes: usize,
    poisoned: bool,
}
impl Database {
    pub fn open(directory: &Path) -> io::Result<Self> {
        // The owner must supply an existing private mounted volume.
        if !fs::metadata(directory)?.is_dir() {
            return Err(invalid("database directory required"));
        }
        let path = directory.join("notes-v1.journal");
        match fs::symlink_metadata(&path) {
            Ok(meta) if !meta.file_type().is_file() => {
                return Err(invalid("journal must be a regular file"))
            }
            Ok(_) => (),
            Err(error) if error.kind() == io::ErrorKind::NotFound => (),
            Err(error) => return Err(error),
        }
        let mut file = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(path)?;
        if file.metadata()?.len() > MAX_JOURNAL as u64 {
            return Err(invalid("journal exceeds capacity"));
        }
        let mut bytes = Vec::new();
        (&mut file)
            .take((MAX_JOURNAL + 1) as u64)
            .read_to_end(&mut bytes)?;
        if bytes.len() > MAX_JOURNAL {
            return Err(invalid("journal exceeds capacity"));
        }
        let mut values = BTreeMap::new();
        let mut sequence = 0u64;
        let mut offset = 0;
        while offset < bytes.len() {
            let remaining = &bytes[offset..];
            if remaining.len() < 21 {
                // Only a recognizable unfinished record is recoverable. Never
                // truncate a pre-existing unrelated file or arbitrary garbage.
                if (remaining.len() < MAGIC.len() && !MAGIC.starts_with(remaining))
                    || (remaining.len() >= MAGIC.len() && &remaining[..8] != MAGIC)
                {
                    return Err(invalid("journal tail corrupt"));
                }
                break;
            }
            if &remaining[..8] != MAGIC {
                return Err(invalid("journal header corrupt"));
            }
            let next = u64::from_le_bytes(remaining[8..16].try_into().unwrap());
            let key_len = usize::from(remaining[16]);
            let value_len = u32::from_le_bytes(remaining[17..21].try_into().unwrap()) as usize;
            if key_len == 0 || key_len > 32 || value_len > MAX_VALUE {
                return Err(invalid("journal record exceeds bounds"));
            }
            let payload_end = 21 + key_len + value_len;
            let end = payload_end + 8;
            if remaining.len() < end {
                break;
            }
            let expected =
                u32::from_le_bytes(remaining[payload_end..payload_end + 4].try_into().unwrap());
            if &remaining[payload_end + 4..end] != FOOTER
                || crc32(&remaining[..payload_end]) != expected
            {
                return Err(invalid("journal record corrupt"));
            }
            if next
                != sequence
                    .checked_add(1)
                    .ok_or_else(|| invalid("sequence exhausted"))?
            {
                return Err(invalid("journal sequence corrupt"));
            }
            let key = std::str::from_utf8(&remaining[21..21 + key_len])
                .map_err(|_| invalid("journal key corrupt"))?;
            let value = &remaining[21 + key_len..payload_end];
            validate_value(&values, key, value)?;
            values.insert(key.to_string(), value.to_vec());
            sequence = next;
            offset += end;
        }
        if offset < bytes.len() {
            file.set_len(offset as u64)?;
            file.sync_all()?;
        }
        file.seek(SeekFrom::End(0))?;
        Ok(Self {
            file,
            values,
            sequence,
            bytes: offset,
            poisoned: false,
        })
    }
    pub fn get(&self, key: &str) -> io::Result<Option<&[u8]>> {
        if self.poisoned {
            return Err(invalid("database requires recovery"));
        }
        if !valid_key(key) {
            return Err(invalid("invalid note key"));
        }
        Ok(self.values.get(key).map(Vec::as_slice))
    }
    pub fn put(&mut self, key: &str, value: &[u8]) -> io::Result<()> {
        if self.poisoned {
            return Err(invalid("database requires recovery"));
        }
        validate_value(&self.values, key, value)?;
        // Idempotent retry uses no extra journal capacity.
        if self.values.get(key).is_some_and(|current| current == value) {
            return Ok(());
        }
        let sequence = self
            .sequence
            .checked_add(1)
            .ok_or_else(|| invalid("sequence exhausted"))?;
        let record = record(sequence, key, value);
        if self.bytes + record.len() > MAX_JOURNAL {
            return Err(invalid(
                "journal full; export notes before replacing dataset",
            ));
        }
        self.poisoned = true;
        self.file.write_all(&record)?;
        self.file.sync_all()?;
        self.values.insert(key.to_string(), value.to_vec());
        self.bytes += record.len();
        self.sequence = sequence;
        self.poisoned = false;
        Ok(())
    }
}
fn validate_value(values: &BTreeMap<String, Vec<u8>>, key: &str, value: &[u8]) -> io::Result<()> {
    if !valid_key(key) || value.len() > MAX_VALUE || std::str::from_utf8(value).is_err() {
        return Err(invalid("note key/value invalid"));
    }
    if !values.contains_key(key) && values.len() >= MAX_KEYS {
        return Err(invalid("key capacity reached"));
    }
    let total: usize = values.values().map(Vec::len).sum();
    if total - values.get(key).map_or(0, Vec::len) + value.len() > MAX_DATA {
        return Err(invalid("data capacity reached"));
    }
    Ok(())
}
fn configure(stream: &TcpStream) -> io::Result<()> {
    stream.set_read_timeout(Some(TIMEOUT))?;
    stream.set_write_timeout(Some(TIMEOUT))
}
fn read_before(stream: &mut TcpStream, mut bytes: &mut [u8], deadline: Instant) -> io::Result<()> {
    while !bytes.is_empty() {
        let remaining = deadline
            .checked_duration_since(Instant::now())
            .filter(|value| !value.is_zero())
            .ok_or_else(|| io::Error::new(io::ErrorKind::TimedOut, "request timed out"))?;
        stream.set_read_timeout(Some(remaining))?;
        let read = stream.read(bytes)?;
        if read == 0 {
            return Err(io::Error::from(io::ErrorKind::UnexpectedEof));
        }
        bytes = &mut bytes[read..];
    }
    Ok(())
}
fn db_reply(stream: &mut TcpStream, status: u8, body: &[u8]) -> io::Result<()> {
    stream.write_all(&[status])?;
    stream.write_all(&(body.len() as u32).to_be_bytes())?;
    stream.write_all(body)
}
pub fn database_connection(mut stream: TcpStream, database: &mut Database) -> io::Result<()> {
    configure(&stream)?;
    let deadline = Instant::now() + TIMEOUT;
    let mut header = [0; 6];
    read_before(&mut stream, &mut header, deadline)?;
    let key_len = usize::from(header[1]);
    let length = u32::from_be_bytes(header[2..6].try_into().unwrap()) as usize;
    if !(1..=32).contains(&key_len)
        || length > MAX_VALUE
        || !matches!(header[0], 1 | 2)
        || (header[0] == 1 && length != 0)
    {
        return db_reply(&mut stream, 3, b"");
    }
    let mut bytes = vec![0; key_len + length];
    read_before(&mut stream, &mut bytes, deadline)?;
    let key = std::str::from_utf8(&bytes[..key_len]).map_err(|_| invalid("invalid key"))?;
    if !valid_key(key) {
        return db_reply(&mut stream, 3, b"");
    }
    if header[0] == 1 {
        match database.get(key) {
            Ok(Some(value)) => db_reply(&mut stream, 0, value),
            Ok(None) => db_reply(&mut stream, 1, b""),
            Err(_) => db_reply(&mut stream, 2, b""),
        }
    } else {
        let status = if database.put(key, &bytes[key_len..]).is_ok() {
            0
        } else {
            2
        };
        db_reply(&mut stream, status, b"")
    }
}
fn database_request(
    endpoint: &str,
    method: u8,
    key: &str,
    value: &[u8],
) -> io::Result<(u8, Vec<u8>)> {
    let addresses: Vec<_> = endpoint.to_socket_addrs()?.take(9).collect();
    if addresses.is_empty() || addresses.len() > 8 {
        return Err(invalid("private endpoint unavailable"));
    }
    let deadline = Instant::now() + TIMEOUT;
    let mut connected = None;
    for address in addresses {
        let remaining = deadline
            .checked_duration_since(Instant::now())
            .filter(|value| !value.is_zero())
            .ok_or_else(|| invalid("database connection timed out"))?;
        if let Ok(stream) = TcpStream::connect_timeout(&address, remaining) {
            connected = Some(stream);
            break;
        }
    }
    let mut stream = connected.ok_or_else(|| invalid("database unavailable"))?;
    configure(&stream)?;
    stream.write_all(&[method, key.len() as u8])?;
    stream.write_all(&(value.len() as u32).to_be_bytes())?;
    stream.write_all(key.as_bytes())?;
    stream.write_all(value)?;
    let mut header = [0; 5];
    read_before(&mut stream, &mut header, deadline)?;
    let length = u32::from_be_bytes(header[1..5].try_into().unwrap()) as usize;
    if header[0] > 3 || length > MAX_VALUE || (header[0] != 0 && length != 0) {
        return Err(invalid("database response invalid"));
    }
    let mut body = vec![0; length];
    read_before(&mut stream, &mut body, deadline)?;
    std::str::from_utf8(&body).map_err(|_| invalid("database response invalid"))?;
    Ok((header[0], body))
}

struct Request {
    method: String,
    path: String,
    headers: BTreeMap<String, String>,
    body: Vec<u8>,
}
fn request(stream: &mut TcpStream) -> io::Result<Request> {
    let deadline = Instant::now() + TIMEOUT;
    let mut bytes = Vec::new();
    while !bytes.ends_with(b"\r\n\r\n") {
        if bytes.len() >= MAX_HEADERS {
            return Err(invalid("request headers too large"));
        }
        let mut byte = [0];
        read_before(stream, &mut byte, deadline)?;
        bytes.push(byte[0]);
    }
    let text = std::str::from_utf8(&bytes).map_err(|_| invalid("request headers invalid"))?;
    let mut lines = text[..text.len() - 4].split("\r\n");
    let mut first = lines.next().unwrap_or_default().split(' ');
    let method = first.next().unwrap_or_default().to_string();
    let path = first.next().unwrap_or_default().to_string();
    if first.next() != Some("HTTP/1.1") || first.next().is_some() || path.len() > 128 {
        return Err(invalid("invalid request line"));
    }
    let mut headers = BTreeMap::new();
    for line in lines {
        let (key, value) = line
            .split_once(':')
            .ok_or_else(|| invalid("invalid request header"))?;
        if key.is_empty()
            || !key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
            || value.bytes().any(|b| b < 32 || b == 127)
        {
            return Err(invalid("invalid request header"));
        }
        if headers
            .insert(key.to_ascii_lowercase(), value.trim().to_string())
            .is_some()
        {
            return Err(invalid("duplicate request header"));
        }
    }
    if headers.get("host").is_none_or(String::is_empty)
        || headers.contains_key("transfer-encoding")
        || headers.contains_key("expect")
    {
        return Err(invalid("unsupported request framing"));
    }
    let length = match headers.get("content-length") {
        None => 0,
        Some(value) if !value.is_empty() && value.bytes().all(|b| b.is_ascii_digit()) => value
            .parse::<usize>()
            .map_err(|_| invalid("invalid body length"))?,
        _ => return Err(invalid("invalid body length")),
    };
    if length > MAX_VALUE || (method == "GET" && length != 0) {
        return Err(invalid("request body too large"));
    }
    let mut body = vec![0; length];
    read_before(stream, &mut body, deadline)?;
    Ok(Request {
        method,
        path,
        headers,
        body,
    })
}
fn response(stream: &mut TcpStream, status: &str, mime: &str, body: &[u8]) -> io::Result<()> {
    write!(stream, "HTTP/1.1 {status}\r\nContent-Type: {mime}\r\nContent-Length: {}\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'\r\n\r\n", body.len())?;
    stream.write_all(body)
}
pub fn web_connection(mut stream: TcpStream, database_endpoint: &str) -> io::Result<()> {
    configure(&stream)?;
    let request = match request(&mut stream) {
        Ok(request) => request,
        Err(_) => {
            return response(
                &mut stream,
                "400 Bad Request",
                "text/plain; charset=utf-8",
                b"Invalid or oversized request.",
            )
        }
    };
    if request.method == "GET" && request.path == "/" {
        return response(
            &mut stream,
            "200 OK",
            "text/html; charset=utf-8",
            PAGE.as_bytes(),
        );
    }
    let key = match request.path.strip_prefix("/v1/notes/") {
        Some(key) if valid_key(key) => key,
        _ => return response(&mut stream, "404 Not Found", "text/plain", b"Not found."),
    };
    let method = match request.method.as_str() {
        "GET" => 1,
        "PUT"
            if request.headers.get("x-wasmdroid-note").map(String::as_str) == Some("1")
                && request.headers.get("content-type").map(String::as_str)
                    == Some("text/plain;charset=UTF-8")
                && std::str::from_utf8(&request.body).is_ok() =>
        {
            2
        }
        _ => {
            return response(
                &mut stream,
                "405 Method Not Allowed",
                "text/plain",
                b"Use the local notes page.",
            )
        }
    };
    // No CORS permission is emitted. Cross-origin scripts cannot set the
    // required non-simple header without a preflight, which is refused above.
    match database_request(database_endpoint, method, key, &request.body) {
        Ok((0, body)) => response(&mut stream, "200 OK", "text/plain; charset=utf-8", &body),
        Ok((1, _)) => response(&mut stream, "404 Not Found", "text/plain", b""),
        _ => response(
            &mut stream,
            "503 Service Unavailable",
            "text/plain",
            b"Storage unavailable or full. Keep a text copy; retry after storage is available.",
        ),
    }
}
