//! Small, bounded editor requests. Only UTF-8 data and structured SQLite
//! selections cross the interface. An exclusive lease covers read/compare/save.
use crate::{
    EngineError, Result,
    data::{CHUNK_BYTES, DataImport, file_path},
    session::EngineSession,
    store::Digest,
    volumes::{VolumeDirectory, VolumeManager, VolumeOpenOptions},
};
use rusqlite::{Connection, OpenFlags, config::DbConfig, limits::Limit, types::ValueRef};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{io::Read, path::Path};

const TEXT_MAX: usize = 128 * 1024;
const DB_MAX: usize = 16 * 1024 * 1024;
const PAGE: usize = 16;

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
enum Request {
    Read,
    Save {
        expected: Option<Digest>,
        text: String,
    },
    Rename {
        name: String,
        expected_size: u64,
        modified_ns: u64,
    },
    Browse {
        table: Option<String>,
        #[serde(default)]
        offset: u32,
    },
    Update {
        table: String,
        offset: u32,
        expected: Digest,
        row: i64,
        column: String,
        value: String,
    },
}

fn invalid(message: &str) -> EngineError {
    EngineError::Invalid(message.into())
}

fn read(dir: &VolumeDirectory, path: &Path, max: usize) -> Result<Vec<u8>> {
    let metadata = dir.symlink_metadata(path)?;
    if !metadata.is_file || metadata.is_symlink || metadata.len > max as u64 {
        return Err(invalid("select a regular file within the size limit"));
    }
    let file = dir.open_file(
        path,
        VolumeOpenOptions {
            read: true,
            ..Default::default()
        },
    )?;
    let mut bytes = Vec::new();
    file.take(max as u64 + 1).read_to_end(&mut bytes)?;
    if metadata.len != bytes.len() as u64 {
        return Err(invalid("file changed while reading"));
    }
    Ok(bytes)
}

fn publish(mut writer: DataImport, bytes: &[u8]) -> Result<()> {
    for chunk in bytes.chunks(CHUNK_BYTES) {
        writer.append(chunk)?;
    }
    writer.commit()?;
    Ok(())
}

fn checked_text(bytes: &[u8]) -> Result<&str> {
    if bytes.len() > TEXT_MAX || bytes.contains(&0) {
        return Err(invalid("expected small text file"));
    }
    std::str::from_utf8(bytes).map_err(|_| invalid("expected UTF-8 text"))
}

fn current(bytes: &[u8], expected: &Digest) -> Result<()> {
    if &Digest::of(bytes) != expected {
        return Err(EngineError::Conflict(
            "file has changed; reload before editing".into(),
        ));
    }
    Ok(())
}

pub fn apply(session: &EngineSession, volume: &str, path: &str, request: &str) -> Result<String> {
    if request.len() > TEXT_MAX * 6 + 512 || path.split('/').any(|p| p.is_empty() || p == ".") {
        return Err(invalid("invalid editor request"));
    }
    let request: Request =
        serde_json::from_str(request).map_err(|_| invalid("invalid editor request"))?;
    let target = file_path(path)?;
    let lease = || VolumeManager::open(session)?.exclusive(volume);
    let write = |overwrite, max| {
        DataImport::begin(
            session,
            volume,
            path,
            overwrite,
            None,
            max,
            Default::default(),
        )
    };
    let result = match request {
        Request::Read => {
            let bytes = read(&lease()?, &target, TEXT_MAX)?;
            json!({"text":checked_text(&bytes)?,"digest":Digest::of(&bytes)})
        }
        Request::Save { expected, text } => {
            checked_text(text.as_bytes())?;
            let writer = write(expected.is_some(), TEXT_MAX as u64)?;
            if let Some(expected) = expected {
                let bytes = read(writer.destination(), &target, TEXT_MAX)?;
                checked_text(&bytes)?;
                current(&bytes, &expected)?;
            }
            publish(writer, text.as_bytes())?;
            json!({"digest":Digest::of(text.as_bytes())})
        }
        Request::Rename {
            name,
            expected_size,
            modified_ns,
        } => {
            if name.trim().is_empty()
                || name.contains(['/', '\\', ':'])
                || name == "."
                || name == ".."
                || name.chars().any(char::is_control)
            {
                return Err(invalid("invalid file name"));
            }
            let dir = lease()?;
            let metadata = dir.symlink_metadata(&target)?;
            if metadata.is_symlink
                || !(metadata.is_file || metadata.is_dir)
                || metadata.len != expected_size
                || metadata.modified_ns != modified_ns
            {
                return Err(invalid("entry changed; reload before renaming"));
            }
            let dest = crate::data::join_relative(
                target.parent().unwrap_or(Path::new("")),
                Path::new(&name),
            )?;
            match dir.symlink_metadata(&dest) {
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => dir.rename(&target, &dest)?,
                Err(e) => return Err(e.into()),
                Ok(_) => return Err(EngineError::Conflict("destination already exists".into())),
            }
            json!({})
        }
        Request::Browse { table, offset } => {
            let dir = lease()?;
            let bytes = database_bytes(&dir, path)?;
            let (_tmp, db) = open_database(session, &bytes)?;
            browse(&db, &bytes, table, offset)?
        }
        Request::Update {
            table,
            offset,
            expected,
            row,
            column,
            value,
        } => {
            if value.len() > 4096 || value.contains('\0') {
                return Err(invalid("invalid cell value"));
            }
            let writer = write(true, DB_MAX as u64)?;
            let bytes = database_bytes(writer.destination(), path)?;
            current(&bytes, &expected)?;
            let (tmp, db) = open_database(session, &bytes)?;
            let schema = schema(&db, &table)?;
            if !schema.editable || !schema.columns.contains(&column) {
                return Err(invalid("column is read only"));
            }
            let lookup = format!(
                "SELECT {} FROM main.{} WHERE _rowid_=?1",
                quoted(&column),
                quoted(&table)
            );
            {
                let mut statement = db.prepare(&lookup)?;
                let mut rows = statement.query([row])?;
                let record = rows.next()?.ok_or_else(|| invalid("row not found"))?;
                if cell(record.get_ref(0)?)?["locked"] == true {
                    return Err(invalid("cell is read only"));
                }
            }
            // Never replace a different row or publish a foreign-key cascade.
            let sql = format!(
                "UPDATE OR ABORT main.{} SET {}=?1 WHERE _rowid_=?2",
                quoted(&table),
                quoted(&column)
            );
            if db.execute(&sql, rusqlite::params![value, row])? != 1 || db.total_changes() != 1 {
                return Err(invalid("expected one affected row"));
            }
            let check: String = db.query_row("PRAGMA quick_check(1)", [], |r| r.get(0))?;
            if check != "ok" {
                return Err(invalid("database check failed"));
            }
            let bytes = std::fs::read(tmp.path())?;
            if bytes.len() > DB_MAX {
                return Err(invalid("edited database exceeds limit"));
            }
            let page = browse(&db, &bytes, Some(table), offset)?;
            drop(db);
            publish(writer, &bytes)?;
            page
        }
    };
    Ok(result.to_string())
}

fn database_bytes(dir: &VolumeDirectory, path: &str) -> Result<Vec<u8>> {
    for suffix in ["-wal", "-shm", "-journal"] {
        match dir.symlink_metadata(format!("{path}{suffix}")) {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
            Ok(_) => return Err(invalid("database has sidecar files")),
        }
    }
    let bytes = read(dir, Path::new(path), DB_MAX)?;
    if !bytes.starts_with(b"SQLite format 3\0") || bytes.get(18..20) != Some(&[1, 1]) {
        return Err(invalid(
            "select a standalone SQLite database in rollback journal mode",
        ));
    }
    Ok(bytes)
}

// SQLite receives only a private scratch file. It cannot consult guest-created
// sidecars. No arbitrary SQL, ATTACH, extension loading or trigger execution.
fn open_database(
    session: &EngineSession,
    bytes: &[u8],
) -> Result<(tempfile::NamedTempFile, Connection)> {
    use std::io::Write;
    let cache = session.root().join("transfers/cache");
    std::fs::create_dir_all(&cache)?;
    let mut tmp = tempfile::Builder::new()
        .prefix("wasmdroid-cache-")
        .tempfile_in(cache)?;
    tmp.write_all(bytes)?;
    tmp.flush()?;
    let db = Connection::open_with_flags(
        tmp.path(),
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_DEFENSIVE, true)?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_TRUSTED_SCHEMA, false)?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_ENABLE_TRIGGER, false)?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_ENABLE_VIEW, false)?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_DQS_DML, false)?;
    db.set_limit(Limit::SQLITE_LIMIT_ATTACHED, 0)?;
    db.set_limit(Limit::SQLITE_LIMIT_LENGTH, 1024 * 1024)?;
    db.set_limit(Limit::SQLITE_LIMIT_COLUMN, 128)?;
    db.set_limit(Limit::SQLITE_LIMIT_EXPR_DEPTH, 64)?;
    db.set_limit(Limit::SQLITE_LIMIT_SQL_LENGTH, 64 * 1024)?;
    db.set_limit(Limit::SQLITE_LIMIT_VDBE_OP, 50000)?;
    let mut remaining = 10000;
    db.progress_handler(
        1000,
        Some(move || {
            remaining -= 1;
            remaining <= 0
        }),
    )?;
    db.execute_batch(
        "PRAGMA temp_store=MEMORY; PRAGMA foreign_keys=ON; PRAGMA journal_mode=MEMORY;",
    )?;
    let page_size: u32 = db.query_row("PRAGMA page_size", [], |row| row.get(0))?;
    if page_size == 0 {
        return Err(invalid("invalid database"));
    }
    db.pragma_update(None, "max_page_count", DB_MAX as u32 / page_size)?;
    Ok((tmp, db))
}

fn quoted(identifier: &str) -> String {
    format!("\"{}\"", identifier.replace('"', "\"\""))
}

fn tables(db: &Connection) -> Result<Vec<String>> {
    let mut query = db.prepare("PRAGMA main.table_list")?;
    let mut rows = query.query([])?;
    let mut names = vec![];
    while let Some(row) = rows.next()? {
        let name: String = row.get(1)?;
        if row.get::<_, String>(2)? == "table"
            && !name.to_ascii_lowercase().starts_with("sqlite_")
            && row.get::<_, i64>(4)? == 0
            && !name.is_empty()
            && name.len() <= 256
            && !name.chars().any(char::is_control)
        {
            names.push(name);
            if names.len() > 128 {
                return Err(invalid("too many tables"));
            }
        }
    }
    names.sort();
    Ok(names)
}

struct Schema {
    columns: Vec<String>,
    editable: bool,
}
fn schema(db: &Connection, table: &str) -> Result<Schema> {
    if !tables(db)?.iter().any(|name| name == table) {
        return Err(invalid("table not available"));
    }
    let mut cols = db.prepare(&format!("PRAGMA main.table_xinfo({})", quoted(table)))?;
    let mut rows = cols.query([])?;
    let mut columns = vec![];
    while let Some(row) = rows.next()? {
        let name: String = row.get(1)?;
        if name.eq_ignore_ascii_case("_rowid_")
            || name.len() > 256
            || name.chars().any(char::is_control)
        {
            return Err(invalid("unsupported table"));
        }
        if row.get::<_, i64>(6)? == 0 {
            columns.push(name)
        }
    }
    if columns.is_empty() || columns.len() > 32 {
        return Err(invalid("unsupported column count"));
    }
    let editable = db.query_row(
        "SELECT NOT EXISTS(SELECT 1 FROM sqlite_schema WHERE type='trigger')",
        [],
        |r| r.get(0),
    )?;
    Ok(Schema { columns, editable })
}

fn cell(value: ValueRef<'_>) -> Result<Value> {
    let value = match value {
        ValueRef::Null => json!({"value":"NULL","locked":true}),
        ValueRef::Blob(b) => json!({"value":format!("{} bytes",b.len()),"locked":true}),
        ValueRef::Integer(i) => json!({"value":i.to_string()}),
        ValueRef::Real(f) => json!({"value":f.to_string()}),
        ValueRef::Text(t) => {
            let s = std::str::from_utf8(t).map_err(|_| invalid("non UTF-8 cell"))?;
            if s.len() > 4096 || s.contains('\0') {
                json!({"value":format!("Text · {} bytes",s.len()),"locked":true})
            } else {
                json!({"value":s})
            }
        }
    };
    Ok(value)
}

fn browse(db: &Connection, bytes: &[u8], table: Option<String>, offset: u32) -> Result<Value> {
    let names = tables(db)?;
    let mut result = json!({"tables":names,"digest":Digest::of(bytes)});
    let Some(table) = table else {
        return Ok(result);
    };
    let schema = schema(db, &table)?;
    let columns = schema
        .columns
        .iter()
        .map(|name| quoted(name))
        .collect::<Vec<_>>()
        .join(",");
    let mut stmt = db.prepare(&format!(
        "SELECT _rowid_, {columns} FROM main.{} ORDER BY _rowid_ LIMIT ?1 OFFSET ?2",
        quoted(&table)
    ))?;
    let mut rows = stmt.query(rusqlite::params![PAGE as u32 + 1, offset])?;
    let mut records = vec![];
    let mut budget = 192 * 1024usize;
    let mut more = false;
    while let Some(row) = rows.next()? {
        if records.len() == PAGE {
            more = true;
            break;
        }
        let mut cells = Vec::new();
        for i in 0..schema.columns.len() {
            cells.push(cell(row.get_ref(i + 1)?)?)
        }
        let record = json!({"id":row.get::<_,i64>(0)?.to_string(),"cells":cells});
        let size = record.to_string().len();
        if size > budget {
            if records.is_empty() {
                return Err(invalid("row too large"));
            }
            more = true;
            break;
        }
        budget -= size;
        records.push(record);
    }
    result["table"] = json!(table);
    result["columns"] = json!(schema.columns);
    result["editable"] = json!(schema.editable);
    result["rows"] = json!(records);
    result["offset"] = json!(offset);
    result["more"] = json!(more);
    Ok(result)
}
