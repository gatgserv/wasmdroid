use super::*;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn gateway_serves_binary_stdin_through_private_tcp_and_stops_cleanly() {
    use crate::http_execution::ForwardTarget;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let code = wasmer::wat2wasm(br#"(module
      (import "wasi_snapshot_preview1" "fd_write" (func $write (param i32 i32 i32 i32) (result i32)))
      (import "wasi_snapshot_preview1" "fd_read" (func $read (param i32 i32 i32 i32) (result i32)))
      (memory (export "memory") 1)
      (data (i32.const 64) "Status: 201 Created\0d\0aContent-Type: application/octet-stream\0d\0a\0d\0a")
      (func (export "_start")
        (i32.store (i32.const 0) (i32.const 64))
        (i32.store (i32.const 4) (i32.const 63))
        (drop (call $write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))
        (i32.store (i32.const 0) (i32.const 256))
        (i32.store (i32.const 4) (i32.const 64))
        (drop (call $read (i32.const 0) (i32.const 0) (i32.const 1) (i32.const 4)))
        (if (i32.eq (i32.load8_u (i32.const 256)) (i32.const 33))
          (then (loop $busy (br $busy))))
        (drop (call $write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))))"#).unwrap().into_owned();
    let digest = wasmdroid_engine::store::Digest::of(&code);
    let package = crate::local_package::raw_package(code, &digest).unwrap();
    let network = ServiceNetwork::new(true);
    let tasks = Arc::new(TrackedTasks::new(tokio::runtime::Handle::current()));
    let mut runtime = wasmer_wasix::PluggableRuntime::new(tasks.clone());
    runtime.set_networking_implementation(network.clone());
    let spec: InstanceSpec = serde_json::from_value(serde_json::json!({
        "artifact_ref":"wasmer.io/example/server@1.0.0","command":"main",
        "ports":[{"host_port":0,"instance_port":8080,"protocol":"tcp"}]
    }))
    .unwrap();
    let mut gateway = Gateway::start(
        &network,
        &spec,
        package,
        Wasi::new("main"),
        WasiRunner::new(),
        Arc::new(runtime),
        tasks.clone(),
    )
    .await
    .unwrap();
    let mut oversized = network.ingress(8080).connect_forwarder().unwrap();
    oversized
        .write_all(b"POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1048577\r\n\r\n")
        .await
        .unwrap();
    let mut rejected = Vec::new();
    timeout(Duration::from_secs(3), oversized.read_to_end(&mut rejected))
        .await
        .unwrap()
        .unwrap();
    assert!(
        rejected.starts_with(b"HTTP/1.1 413"),
        "{:?}",
        String::from_utf8_lossy(&rejected)
    );
    let mut socket = network.ingress(8080).connect_forwarder().unwrap();
    socket
        .write_all(b"POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 4\r\n\r\na\0\xffb")
        .await
        .unwrap();
    let mut response = Vec::new();
    timeout(Duration::from_secs(8), socket.read_to_end(&mut response))
        .await
        .unwrap()
        .unwrap();
    assert!(
        response.starts_with(b"HTTP/1.1 201"),
        "{:?}",
        String::from_utf8_lossy(&response)
    );
    assert!(response.ends_with(b"\r\n\r\na\0\xffb"), "{response:?}");
    // A CPU-bound request must time out, then release the guest slot for another request.
    let busy_request = b"POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1\r\n\r\n!";
    let mut expired = network.ingress(8080).connect_forwarder().unwrap();
    expired.write_all(busy_request).await.unwrap();
    let mut deadline_response = Vec::new();
    timeout(
        Duration::from_secs(40),
        expired.read_to_end(&mut deadline_response),
    )
    .await
    .unwrap()
    .unwrap();
    assert!(
        deadline_response.starts_with(b"HTTP/1.1 504"),
        "{:?}",
        String::from_utf8_lossy(&deadline_response)
    );
    // Stop while the next request is executing guest machine code.
    timeout(Duration::from_secs(2), async {
        while tasks.active_guests() != 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    let mut busy = network.ingress(8080).connect_forwarder().unwrap();
    busy.write_all(busy_request).await.unwrap();
    timeout(Duration::from_secs(3), async {
        while tasks.active_guests() == 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    gateway.signal(Signal::Sigterm);
    timeout(Duration::from_secs(3), gateway.task.take().unwrap())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    timeout(Duration::from_secs(3), async {
        while tasks.active_guests() != 0 {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
}

#[test]
fn post_exposes_query_and_content_metadata_only_inside_cgi_namespaces() {
    let (parts, _) = Request::post("/form?item=1%202")
        .header("Content-Type", "application/octet-stream")
        .header("Host", "127.0.0.1:31415")
        .header("Connection", "X-Hop")
        .header("X-Hop", "private")
        .header("Proxy", "untrusted")
        .header("X-Request-Token", "one")
        .header("X_Request_Token", "two")
        .body(())
        .unwrap()
        .into_parts();
    let vars = request_env(&parts, 4, (Ipv4Addr::LOCALHOST, 9000).into(), 8080).unwrap();
    assert_eq!(vars["REQUEST_METHOD"], "POST");
    assert_eq!(vars["CONTENT_LENGTH"], "4");
    assert_eq!(vars["CONTENT_TYPE"], "application/octet-stream");
    assert_eq!(vars["QUERY_STRING"], "item=1%202");
    assert_eq!(vars["HTTP_HOST"], "127.0.0.1:31415");
    assert_eq!(vars["SERVER_NAME"], "127.0.0.1");
    assert_eq!(vars["SERVER_PORT"], "31415");
    assert_eq!(vars["HTTP_X_REQUEST_TOKEN"], "one");
    for key in [
        "HTTP_X_HOP",
        "HTTP_PROXY",
        "HTTP_CONNECTION",
        "SCRIPT_FILENAME",
    ] {
        assert!(!vars.contains_key(key));
    }
}

#[tokio::test]
async fn cgi_framing_preserves_status_duplicate_cookies_and_binary_body() {
    let reply = parse_reply(b"Status: 201 Created\r\nContent-Type: application/octet-stream\r\nSet-Cookie: one=x\r\nSet-Cookie: two=y\r\nConnection: X-Hop\r\nX-Hop: private\r\nContent-Length: 1111\r\n\r\n\0\xff".to_vec()).unwrap();
    assert_eq!(reply.status(), StatusCode::CREATED);
    assert_eq!(
        reply.headers().get_all(header::SET_COOKIE).iter().count(),
        2
    );
    assert!(!reply.headers().contains_key("x-hop"));
    assert!(!reply.headers().contains_key(header::CONTENT_LENGTH));
    assert_eq!(
        reply
            .into_body()
            .collect()
            .await
            .unwrap()
            .to_bytes()
            .as_ref(),
        b"\0\xff"
    );
}

#[tokio::test]
async fn oversized_or_malformed_cgi_outputs_fail_even_if_guest_ignores_write_error() {
    use tokio::io::AsyncWriteExt;
    assert!(parse_reply(b"Status: 099 Invalid\n\n".to_vec()).is_err());
    assert!(parse_reply(b"Status: 200 OK\nStatus: 404 Not Found\n\n".to_vec()).is_err());
    assert!(parse_reply(b"Content-Type: text/plain\n".to_vec()).is_err());
    assert!(parse_reply(vec![b'a'; HEADER_LIMIT + 1]).is_err());
    let mut stream = ResponseOutput::default();
    stream.write_all(&vec![0; RESPONSE_LIMIT]).await.unwrap();
    assert!(stream.write_all(&[1]).await.is_err());
    assert!(stream.take().is_err());
}
