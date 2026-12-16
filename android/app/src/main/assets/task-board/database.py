# SPDX-License-Identifier: Apache-2.0
"""Single writer inside the private group. One bounded JSON request per connection."""
import json
import socket
import sqlite3

db = sqlite3.connect("/data/tasks.db")
db.execute("PRAGMA journal_mode=DELETE")
db.execute("PRAGMA synchronous=FULL")
db.execute("CREATE TABLE IF NOT EXISTS tasks(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, done INTEGER NOT NULL DEFAULT 0)")
db.commit()


def perform(request):
    if not isinstance(request, dict):
        raise ValueError()
    op = request.get("op")
    with db:
        if op == "add":
            title = request.get("title")
            if not isinstance(title, str) or not title.strip() or len(title.encode()) > 240 or "\x00" in title:
                raise ValueError()
            if db.execute("SELECT COUNT(*) FROM tasks").fetchone()[0] >= 100:
                raise ValueError()
            db.execute("INSERT INTO tasks(title) VALUES (?)", (title.strip(),))
        elif op in ("check", "uncheck", "delete"):
            key = request.get("id")
            if type(key) is not int or not 1 <= key < 2**63:
                raise ValueError()
            if op == "delete":
                result = db.execute("DELETE FROM tasks WHERE id=?", (key,))
            else:
                result = db.execute("UPDATE tasks SET done=? WHERE id=?", (op == "check", key))
            if result.rowcount != 1:
                raise ValueError()
        elif op != "list":
            raise ValueError()
        return db.execute("SELECT id,title,done FROM tasks ORDER BY id DESC LIMIT 100").fetchall()


with socket.socket() as listener:
    listener.bind(("0.0.0.0", 9090))
    listener.listen(8)
    print("Task database ready", flush=True)
    while True:
        peer, _ = listener.accept()
        with peer:
            try:
                peer.settimeout(5)
                with peer.makefile("rb") as stream:
                    line = stream.readline(2049)
                if len(line) > 2048 or not line.endswith(b"\n"):
                    continue
                try:
                    reply = perform(json.loads(line))
                except (ValueError, RecursionError):
                    reply = None
                peer.sendall(json.dumps(reply, ensure_ascii=False).encode() + b"\n")
            except (OSError, sqlite3.Error):
                continue
