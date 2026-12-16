// SPDX-License-Identifier: Apache-2.0
use std::{io, net::TcpListener, path::Path};
use wasmdroid_notes_db::{database_connection, web_connection, Database};

fn main() -> io::Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.as_slice() {
        [role, data] if role == "db" => {
            let mut database = Database::open(Path::new(data))?;
            let listener = TcpListener::bind("0.0.0.0:9090")?;
            println!("NOTES_DB_READY");
            for stream in listener.incoming() {
                let _ = database_connection(stream?, &mut database);
            }
        }
        [role] if role == "web" => {
            let listener = TcpListener::bind("0.0.0.0:8080")?;
            println!("NOTES_WEB_READY");
            for stream in listener.incoming() {
                // Fixed native group alias, never a URL or browser input.
                let _ = web_connection(stream?, "db:9090");
            }
        }
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "usage: wasmdroid-notes-db db /data | web",
            ))
        }
    }
    Ok(())
}
