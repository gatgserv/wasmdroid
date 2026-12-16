//! Synchronous bounded capture prevents guest writes from queuing unbounded chunks.
use std::{
    io,
    pin::Pin,
    sync::{Arc, Mutex},
    task::{Context, Poll},
};
use tokio::io::{AsyncRead, AsyncSeek, AsyncWrite, ReadBuf};
use wasmer_wasix::virtual_fs::{self, FsError, VirtualFile};

#[derive(Debug, Default, Clone)]
pub(super) struct ResponseOutput(Arc<Mutex<Capture>>);
#[derive(Debug, Default)]
struct Capture {
    bytes: Vec<u8>,
    overflow: bool,
}
impl ResponseOutput {
    pub(super) fn take(&self) -> anyhow::Result<Vec<u8>> {
        let mut capture = self
            .0
            .lock()
            .map_err(|_| io::Error::other("CGI output capture failed"))?;
        anyhow::ensure!(!capture.overflow, "CGI response exceeded the output limit");
        Ok(std::mem::take(&mut capture.bytes))
    }
}
impl AsyncWrite for ResponseOutput {
    fn poll_write(
        self: Pin<&mut Self>,
        _: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        let mut capture = self
            .0
            .lock()
            .map_err(|_| io::Error::other("CGI output capture failed"))?;
        if data.len() > super::RESPONSE_LIMIT - capture.bytes.len() {
            capture.overflow = true;
            return Poll::Ready(Err(io::Error::other("CGI output limit exceeded")));
        }
        capture.bytes.extend_from_slice(data);
        Poll::Ready(Ok(data.len()))
    }
    fn poll_flush(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }
    fn poll_shutdown(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(Ok(()))
    }
}
impl AsyncRead for ResponseOutput {
    fn poll_read(
        self: Pin<&mut Self>,
        _: &mut Context<'_>,
        _: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Poll::Ready(Err(io::ErrorKind::PermissionDenied.into()))
    }
}
impl AsyncSeek for ResponseOutput {
    fn start_seek(self: Pin<&mut Self>, _: io::SeekFrom) -> io::Result<()> {
        Err(io::ErrorKind::Unsupported.into())
    }
    fn poll_complete(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<u64>> {
        Poll::Ready(Err(io::ErrorKind::Unsupported.into()))
    }
}
impl VirtualFile for ResponseOutput {
    fn last_accessed(&self) -> u64 {
        0
    }
    fn last_modified(&self) -> u64 {
        0
    }
    fn created_time(&self) -> u64 {
        0
    }
    fn size(&self) -> u64 {
        0
    }
    fn set_len(&mut self, _: u64) -> virtual_fs::Result<()> {
        Err(FsError::Unsupported)
    }
    fn unlink(&mut self) -> virtual_fs::Result<()> {
        Err(FsError::Unsupported)
    }
    fn get_special_fd(&self) -> Option<u32> {
        Some(1)
    }
    fn poll_read_ready(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<usize>> {
        Poll::Ready(Err(io::ErrorKind::PermissionDenied.into()))
    }
    fn poll_write_ready(self: Pin<&mut Self>, _: &mut Context<'_>) -> Poll<io::Result<usize>> {
        Poll::Ready(Ok(super::RESPONSE_LIMIT))
    }
}
