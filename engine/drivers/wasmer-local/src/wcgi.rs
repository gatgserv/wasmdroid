//! RFC 3875 gateway on the same virtual TCP network as a supervised WASI service.
use crate::{service_network::ServiceNetwork, tasks::TrackedTasks};
use anyhow::{Context, Result, ensure};
use http_body_util::{BodyExt, Full, Limited};
use hyper::{
    HeaderMap, Method, Request, Response, StatusCode,
    body::{Body, Bytes, Incoming},
    header::{self, HeaderName, HeaderValue},
    server::conn::http1,
    service::service_fn,
};
use hyper_util::rt::{TokioIo, TokioTimer};
use std::{
    borrow::Cow,
    collections::BTreeMap,
    convert::Infallible,
    net::{Ipv4Addr, SocketAddr},
    sync::Arc,
    time::Duration,
};
use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore, watch},
    task::{JoinHandle, JoinSet},
    time::timeout,
};
use virtual_net::{VirtualNetworking, VirtualTcpListenerExt};
use wasmdroid_engine::api::{InstanceSpec, NetworkMode};
use wasmer_wasix::{
    Runtime,
    bin_factory::{BinaryPackage, import_package_mounts, spawn_exec_module},
    os::task::process::WasiProcess,
    runners::wasi::{PackageOrHash, RuntimeOrEngine, WasiRunner},
    runtime::ModuleInput,
    virtual_fs::StaticFile,
};
use wasmer_wasix_types::wasi::Signal;
use webc::metadata::{
    Command,
    annotations::{Wasi, Wcgi},
};

mod output;
use output::ResponseOutput;
const HEADER_LIMIT: usize = 16 * 1024;
const BODY_LIMIT: usize = 1024 * 1024;
const RESPONSE_LIMIT: usize = 4 * 1024 * 1024;
type Reply = Response<Full<Bytes>>;

pub(crate) fn validate(spec: &InstanceSpec, command: &Command) -> Result<()> {
    ensure!(
        spec.network == NetworkMode::Loopback && spec.ports.len() == 1,
        "WCGI requires loopback networking with one published TCP port"
    );
    ensure!(
        !spec.stdin_open && !spec.tty,
        "WCGI uses HTTP request bodies for stdin and does not support a terminal"
    );
    let wcgi: Option<Wcgi> = command.annotation(Wcgi::KEY)?;
    if let Some(dialect) = wcgi.and_then(|meta| meta.dialect) {
        ensure!(
            dialect.eq_ignore_ascii_case("rfc-3875") || dialect.eq_ignore_ascii_case("rfc3875"),
            "unsupported WCGI dialect {dialect}"
        );
    }
    Ok(())
}

pub(crate) struct Gateway {
    stop: watch::Sender<bool>,
    task: Option<JoinHandle<Result<()>>>,
    exit_code: i32,
}
impl Gateway {
    pub(crate) async fn start(
        network: &ServiceNetwork,
        spec: &InstanceSpec,
        package: BinaryPackage,
        wasi: Wasi,
        runner: WasiRunner,
        runtime: Arc<dyn Runtime + Send + Sync>,
        tasks: Arc<TrackedTasks>,
    ) -> Result<Self> {
        let port = spec.ports[0].instance_port;
        let mut listener = network
            .listen_tcp((Ipv4Addr::LOCALHOST, port).into(), false, false, false)
            .await?;
        let command = package
            .get_command(&spec.command)
            .context("WCGI command absent")?;
        let module = runtime
            .resolve_module(ModuleInput::Command(Cow::Borrowed(command)), None, None)
            .await?;
        let server = Arc::new(Server {
            command: spec.command.clone(),
            package,
            wasi,
            runner,
            runtime,
            tasks,
            module,
            port,
            slot: Arc::new(Semaphore::new(1)),
        });
        let (stop, mut stopping) = watch::channel(false);
        let task = tokio::spawn(async move {
            let mut connections = JoinSet::new();
            loop {
                tokio::select! {
                    biased;
                    _ = stopping.changed() => break,
                    Some(result) = connections.join_next(), if !connections.is_empty() => { result?; }
                    accepted = listener.accept(), if connections.len() < 8 => {
                        let (stream, peer) = accepted?;
                        connections.spawn(server.clone().serve_connection(stream, peer));
                    }
                }
            }
            connections.shutdown().await;
            Ok(())
        });
        Ok(Self {
            stop,
            task: Some(task),
            exit_code: 0,
        })
    }

    pub(crate) fn signal(&self, signal: Signal) {
        if matches!(signal, Signal::Sigint | Signal::Sigterm | Signal::Sigkill) {
            self.stop.send_replace(true);
        }
    }
    pub(crate) fn exit_code(&mut self, executor: &tokio::runtime::Runtime) -> Result<Option<i32>> {
        if let Some(task) = self.task.as_mut() {
            if !task.is_finished() {
                return Ok(None);
            }
            let outcome = executor.block_on(task);
            self.task = None;
            self.exit_code = i32::from(!matches!(outcome, Ok(Ok(()))));
            outcome??;
        }
        Ok(Some(self.exit_code))
    }
}

struct Server {
    command: String,
    package: BinaryPackage,
    wasi: Wasi,
    runner: WasiRunner,
    runtime: Arc<dyn Runtime + Send + Sync>,
    tasks: Arc<TrackedTasks>,
    module: wasmer::Module,
    port: u16,
    // A single active guest makes a store interrupt local to this request.
    slot: Arc<Semaphore>,
}

impl Server {
    async fn serve_connection(
        self: Arc<Self>,
        stream: Box<dyn virtual_net::VirtualTcpSocket + Sync>,
        peer: SocketAddr,
    ) {
        let handle = service_fn(move |request| {
            let server = self.clone();
            async move { Ok::<_, Infallible>(server.handle(request, peer).await) }
        });
        let mut http = http1::Builder::new();
        http.keep_alive(false)
            .max_headers(64)
            .max_header_size(HEADER_LIMIT)
            .max_buf_size(HEADER_LIMIT)
            .timer(TokioTimer::new())
            .header_read_timeout(Duration::from_secs(10));
        let connection = http.serve_connection(TokioIo::new(stream), handle);
        let _ = timeout(Duration::from_secs(60), connection).await;
    }

    async fn handle(&self, request: Request<Incoming>, peer: SocketAddr) -> Reply {
        let (parts, body) = request.into_parts();
        if !matches!(parts.method, Method::GET | Method::POST | Method::HEAD) {
            let mut response = error(StatusCode::METHOD_NOT_ALLOWED);
            response
                .headers_mut()
                .insert(header::ALLOW, HeaderValue::from_static("GET, HEAD, POST"));
            return response;
        }
        if body.size_hint().lower() > BODY_LIMIT as u64 {
            return error(StatusCode::PAYLOAD_TOO_LARGE);
        }
        let body = match timeout(
            Duration::from_secs(10),
            Limited::new(body, BODY_LIMIT).collect(),
        )
        .await
        {
            Ok(Ok(data)) => data.to_bytes(),
            Ok(Err(err)) if err.is::<http_body_util::LengthLimitError>() => {
                return error(StatusCode::PAYLOAD_TOO_LARGE);
            }
            Ok(Err(_)) => return error(StatusCode::BAD_REQUEST),
            Err(_) => return error(StatusCode::REQUEST_TIMEOUT),
        };
        let Ok(Ok(permit)) =
            timeout(Duration::from_secs(2), self.slot.clone().acquire_owned()).await
        else {
            return error(StatusCode::SERVICE_UNAVAILABLE);
        };
        let env = match request_env(&parts, body.len(), peer, self.port) {
            Ok(env) => env,
            Err(_) => return error(StatusCode::BAD_REQUEST),
        };
        match timeout(Duration::from_secs(30), self.execute(env, body, permit)).await {
            Ok(Ok(reply)) => reply,
            Ok(Err(_)) => error(StatusCode::BAD_GATEWAY),
            Err(_) => error(StatusCode::GATEWAY_TIMEOUT),
        }
    }

    async fn execute(
        &self,
        vars: BTreeMap<String, String>,
        body: Bytes,
        permit: OwnedSemaphorePermit,
    ) -> Result<Reply> {
        let mut runner = self.runner.clone();
        let output = ResponseOutput::default();
        runner
            .with_envs(vars)
            .with_stdin(Box::new(StaticFile::new(body.to_vec())))
            .with_stdout(Box::new(output.clone()));
        let env = runner
            .prepare_webc_env(
                &self.command,
                &self.wasi,
                PackageOrHash::Package(&self.package),
                RuntimeOrEngine::Runtime(self.runtime.clone()),
                None,
            )?
            .build()?;
        import_package_mounts(&env, &self.package).await?;
        let process = env.process.clone();
        let mut task = spawn_exec_module(self.module.clone(), env, &self.runtime)?;
        let _guard = GuestGuard {
            process,
            tasks: self.tasks.clone(),
            permit: Some(permit),
        };
        let status = task.wait_finished().await?;
        ensure!(status.raw() == 0, "WCGI guest exited with {status:?}");
        parse_reply(output.take()?)
    }
}

// Keep the request slot until native callbacks and descendants actually unwind.
// A disconnected client or an execution deadline drops this guard as well.
struct GuestGuard {
    process: WasiProcess,
    tasks: Arc<TrackedTasks>,
    permit: Option<OwnedSemaphorePermit>,
}
impl Drop for GuestGuard {
    fn drop(&mut self) {
        if self.tasks.active_guests() == 0 {
            return;
        }
        let permit = self.permit.take();
        let process = self.process.clone();
        let tasks = self.tasks.clone();
        tokio::spawn(async move {
            let _permit = permit;
            while tasks.active_guests() != 0 {
                process.signal_process(Signal::Sigkill);
                tasks.interrupt_all();
                tokio::time::sleep(Duration::from_millis(25)).await;
            }
        });
    }
}

fn error(status: StatusCode) -> Reply {
    let mut reply = Reply::new(Full::new(Bytes::from_static(
        status.canonical_reason().unwrap_or("HTTP error").as_bytes(),
    )));
    *reply.status_mut() = status;
    reply
}

fn hop_header(name: &HeaderName, headers: &HeaderMap) -> bool {
    matches!(
        name.as_str(),
        "connection"
            | "keep-alive"
            | "proxy-connection"
            | "proxy-authenticate"
            | "proxy-authorization"
            | "te"
            | "trailer"
            | "transfer-encoding"
            | "upgrade"
    ) || headers
        .get_all(header::CONNECTION)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|value| value.split(','))
        .any(|token| token.trim().eq_ignore_ascii_case(name.as_str()))
}

fn request_env(
    parts: &http::request::Parts,
    length: usize,
    peer: SocketAddr,
    port: u16,
) -> Result<BTreeMap<String, String>> {
    let path = parts.uri.path();
    ensure!(
        path.starts_with('/') && parts.uri.authority().is_none(),
        "origin-form request required"
    );
    let authority = parts
        .headers
        .get(header::HOST)
        .map(|host| {
            let value = host.to_str()?;
            ensure!(!value.contains('@'), "invalid HTTP host");
            Ok::<_, anyhow::Error>(value.parse::<http::uri::Authority>()?)
        })
        .transpose()?;
    let path_info = percent_encoding::percent_decode_str(path).decode_utf8()?;
    ensure!(!path_info.chars().any(char::is_control), "invalid CGI path");
    let mut vars = BTreeMap::from([
        ("GATEWAY_INTERFACE".into(), "CGI/1.1".into()),
        ("SERVER_PROTOCOL".into(), format!("{:?}", parts.version)),
        ("SERVER_SOFTWARE".into(), "WasmDroid".into()),
        (
            "SERVER_NAME".into(),
            authority.as_ref().map_or("localhost", |a| a.host()).into(),
        ),
        (
            "SERVER_PORT".into(),
            authority
                .as_ref()
                .and_then(|a| a.port_u16())
                .unwrap_or(port)
                .to_string(),
        ),
        ("REMOTE_ADDR".into(), peer.ip().to_string()),
        ("REMOTE_PORT".into(), peer.port().to_string()),
        ("REQUEST_METHOD".into(), parts.method.to_string()),
        ("REQUEST_URI".into(), parts.uri.to_string()),
        (
            "QUERY_STRING".into(),
            parts.uri.query().unwrap_or("").into(),
        ),
        ("PATH_INFO".into(), path_info.into_owned()),
        // One package command is mounted at the URL root. The remainder is PATH_INFO.
        ("SCRIPT_NAME".into(), String::new()),
        ("CONTENT_LENGTH".into(), length.to_string()),
        ("REDIRECT_STATUS".into(), "200".into()),
    ]);
    for name in parts.headers.keys() {
        if hop_header(name, &parts.headers)
            || name == header::CONTENT_LENGTH
            || name.as_str() == "proxy"
        {
            continue;
        }
        let key = if name == header::CONTENT_TYPE {
            "CONTENT_TYPE".into()
        } else {
            // Only represent unambiguous CGI header names.
            if !name
                .as_str()
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || c == b'-')
            {
                continue;
            }
            format!(
                "HTTP_{}",
                name.as_str().replace('-', "_").to_ascii_uppercase()
            )
        };
        let values: Result<Vec<_>, _> = parts
            .headers
            .get_all(name)
            .iter()
            .map(HeaderValue::to_str)
            .collect();
        vars.insert(
            key,
            values?.join(if name == header::COOKIE { "; " } else { ", " }),
        );
    }
    Ok(vars)
}

fn parse_reply(bytes: Vec<u8>) -> Result<Reply> {
    let mut offset = 0;
    let mut headers = HeaderMap::new();
    let mut status = None;
    loop {
        let available = bytes
            .get(offset..bytes.len().min(HEADER_LIMIT))
            .context("CGI headers too large")?;
        let end = available
            .iter()
            .position(|b| *b == b'\n')
            .context("incomplete CGI headers")?;
        let line = &available[..end];
        let line = line.strip_suffix(b"\r").unwrap_or(line);
        offset += end + 1;
        if line.is_empty() {
            break;
        }
        ensure!(headers.len() < 64, "too many CGI headers");
        let colon = line
            .iter()
            .position(|b| *b == b':')
            .context("invalid CGI header")?;
        let name = HeaderName::from_bytes(&line[..colon])?;
        let value = HeaderValue::from_bytes(line[colon + 1..].trim_ascii())?;
        if name.as_str() == "status" {
            ensure!(status.is_none(), "duplicate CGI status");
            let code = value
                .to_str()?
                .split_ascii_whitespace()
                .next()
                .context("missing CGI status")?;
            let parsed = StatusCode::from_bytes(code.as_bytes())?;
            ensure!(
                parsed.as_u16() >= 200,
                "unsupported informational CGI status"
            );
            status = Some(parsed);
        } else {
            headers.append(name, value);
        }
    }
    let status = status.unwrap_or_else(|| {
        if headers.contains_key(header::LOCATION) {
            StatusCode::FOUND
        } else {
            StatusCode::OK
        }
    });
    let body = Bytes::from(bytes).slice(offset..);
    let mut reply = Reply::new(Full::new(body));
    *reply.status_mut() = status;
    for (name, value) in &headers {
        if name != header::CONTENT_LENGTH && !hop_header(name, &headers) {
            reply.headers_mut().append(name, value.clone());
        }
    }
    Ok(reply)
}

#[cfg(test)]
mod tests;
