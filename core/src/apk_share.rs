//! Temporary local HTTP server that hands the Android APK to the phone.
//!
//! Only used once, before the phone has an app able to receive a file: the PC
//! listens on a random port, the URL carries a random token, and the server
//! stops on `stop()` or when the TTL expires. Standard library only.

use std::fs::File;
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use subtle::ConstantTimeEq;

use crate::protocol::random_bytes;

const MAX_CONNECTIONS: usize = 8;
const MAX_HEADER: usize = 8 * 1024;
const IO_TIMEOUT: Duration = Duration::from_secs(15);
const ACCEPT_POLL: Duration = Duration::from_millis(20);
const COPY_CHUNK: usize = 64 * 1024;

const PAGE: &str = "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">\
<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\
<title>VirtuaMouse</title></head><body style=\"font-family:sans-serif;text-align:center;padding:24px\">\
<h1>VirtuaMouse</h1><p>Download the Android app on this phone.</p>\
<p><a href=\"VirtuaMouse.apk\" style=\"display:inline-block;padding:20px 40px;font-size:24px;\
background:#2f6f4f;color:#fff;border-radius:12px;text-decoration:none\">Download VirtuaMouse.apk</a></p>\
</body></html>";

/// Serves one APK file over HTTP for a limited time.
pub struct ApkServer {
    port: u16,
    token: String,
    running: Arc<AtomicBool>,
    downloads: Arc<AtomicU32>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl ApkServer {
    /// Listen on 0.0.0.0 with a system-chosen port. Serves `file` until stopped or `ttl` expires.
    pub fn start(file: PathBuf, ttl: Duration) -> io::Result<ApkServer> {
        let listener = TcpListener::bind((Ipv4Addr::UNSPECIFIED, 0))?;
        let port = listener.local_addr()?.port();
        listener.set_nonblocking(true)?;

        let token = hex16(random_bytes::<16>());
        let running = Arc::new(AtomicBool::new(true));
        let downloads = Arc::new(AtomicU32::new(0));

        let thread = {
            let running = running.clone();
            let downloads = downloads.clone();
            let token = token.clone();
            let file = file.clone();
            thread::spawn(move || serve(listener, file, token, ttl, running, downloads))
        };

        Ok(ApkServer {
            port,
            token,
            running,
            downloads,
            thread: Mutex::new(Some(thread)),
        })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    /// 16 random bytes as 32 lowercase hex characters.
    pub fn token(&self) -> &str {
        &self.token
    }

    pub fn url_for(&self, ip: Ipv4Addr) -> String {
        format!("http://{ip}:{}/{}/", self.port, self.token)
    }

    /// Completed downloads (whole file sent).
    pub fn downloads(&self) -> u32 {
        self.downloads.load(Ordering::SeqCst)
    }

    /// False after `stop()` or after the TTL expired.
    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::SeqCst)
    }

    pub fn stop(&self) {
        self.running.store(false, Ordering::SeqCst);
        let handle = self.thread.lock().unwrap_or_else(|e| e.into_inner()).take();
        if let Some(handle) = handle {
            let _ = handle.join();
        }
    }
}

impl Drop for ApkServer {
    fn drop(&mut self) {
        self.stop();
    }
}

fn hex16(bytes: [u8; 16]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(32);
    for byte in bytes {
        let _ = write!(out, "{byte:02x}");
    }
    out
}

fn serve(
    listener: TcpListener,
    file: PathBuf,
    token: String,
    ttl: Duration,
    running: Arc<AtomicBool>,
    downloads: Arc<AtomicU32>,
) {
    let deadline = Instant::now() + ttl;
    let active = Arc::new(AtomicUsize::new(0));

    while running.load(Ordering::SeqCst) && Instant::now() < deadline {
        match listener.accept() {
            Ok((stream, _)) => {
                if active.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
                    active.fetch_sub(1, Ordering::SeqCst);
                    drop(stream);
                    continue;
                }
                let active = active.clone();
                let file = file.clone();
                let token = token.clone();
                let downloads = downloads.clone();
                thread::spawn(move || {
                    let mut stream = stream;
                    handle(&mut stream, &file, &token, &downloads);
                    active.fetch_sub(1, Ordering::SeqCst);
                });
            }
            Err(ref e) if e.kind() == io::ErrorKind::WouldBlock => thread::sleep(ACCEPT_POLL),
            Err(_) => thread::sleep(ACCEPT_POLL),
        }
    }
    running.store(false, Ordering::SeqCst);
}

fn handle(stream: &mut TcpStream, file: &Path, token: &str, downloads: &AtomicU32) {
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_nodelay(true);

    let mut buf = Vec::with_capacity(1024);
    let mut chunk = [0u8; 1024];
    let mut too_big = false;
    let head_end = loop {
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break Some(pos);
        }
        if buf.len() >= MAX_HEADER {
            too_big = true;
            break None;
        }
        match stream.read(&mut chunk) {
            Ok(0) => break None,
            Ok(n) => buf.extend_from_slice(&chunk[..n]),
            Err(ref e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return,
        }
    };
    let Some(head_end) = head_end else {
        if too_big {
            let _ = stream.write_all(
                b"HTTP/1.1 431 Request Header Fields Too Large\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            );
        }
        return;
    };

    let line = String::from_utf8_lossy(&buf[..head_end]);
    let mut parts = line.lines().next().unwrap_or("").split_whitespace();
    let method = parts.next().unwrap_or("");
    let target = parts.next().unwrap_or("");
    let ok_http = parts.next().is_some_and(|v| v.starts_with("HTTP/1."));
    if !ok_http {
        let _ = stream.write_all(
            b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        );
        return;
    }

    let rest = target.strip_prefix('/').unwrap_or("");
    let (given, path) = match rest.split_once('/') {
        Some((given, path)) => (given, path),
        None => ("", ""),
    };
    let token_ok = given.as_bytes().ct_eq(token.as_bytes()).unwrap_u8() == 1;

    if token_ok && method == "GET" && path.is_empty() {
        let head = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            PAGE.len()
        );
        if stream.write_all(head.as_bytes()).is_ok() {
            let _ = stream.write_all(PAGE.as_bytes());
        }
        return;
    }

    if token_ok && (method == "GET" || method == "HEAD") && path == "VirtuaMouse.apk" {
        let Ok(mut file) = File::open(file) else {
            write_404(stream);
            return;
        };
        let Ok(len) = file.metadata().map(|m| m.len()) else {
            write_404(stream);
            return;
        };
        let head = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\nContent-Length: {len}\r\nContent-Disposition: attachment; filename=\"VirtuaMouse.apk\"\r\nConnection: close\r\n\r\n"
        );
        if stream.write_all(head.as_bytes()).is_err() {
            return;
        }
        if method == "HEAD" {
            return;
        }
        let mut chunk = vec![0u8; COPY_CHUNK];
        loop {
            match file.read(&mut chunk) {
                Ok(0) => break,
                Ok(n) => {
                    if stream.write_all(&chunk[..n]).is_err() {
                        return;
                    }
                }
                Err(_) => return,
            }
        }
        if stream.flush().is_ok() {
            downloads.fetch_add(1, Ordering::SeqCst);
        }
        return;
    }

    write_404(stream);
}

fn write_404(stream: &mut TcpStream) {
    let _ = stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::net::TcpStream;
    use std::thread;

    fn temp_apk(content: &[u8]) -> PathBuf {
        let name = format!("virtuamouse_apk_{}.apk", hex::encode(random_bytes::<8>()));
        let path = std::env::temp_dir().join(name);
        fs::write(&path, content).unwrap();
        path
    }

    fn http(port: u16, request: &str) -> Vec<u8> {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
        stream.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        stream.write_all(request.as_bytes()).unwrap();
        let mut out = Vec::new();
        stream.read_to_end(&mut out).unwrap();
        out
    }

    fn split(resp: &[u8]) -> (String, Vec<u8>) {
        let pos = resp.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
        (
            String::from_utf8_lossy(&resp[..pos]).into_owned(),
            resp[pos + 4..].to_vec(),
        )
    }

    #[test]
    fn page_with_right_token() {
        let path = temp_apk(b"apk-bytes");
        let server = ApkServer::start(path.clone(), Duration::from_secs(30)).unwrap();
        assert_eq!(server.token().len(), 32);
        let resp = http(server.port(), &format!("GET /{}/ HTTP/1.1\r\nHost: x\r\n\r\n", server.token()));
        let (head, body) = split(&resp);
        assert!(head.starts_with("HTTP/1.1 200"), "{head}");
        assert!(String::from_utf8(body).unwrap().contains("VirtuaMouse.apk"));
        server.stop();
        let _ = fs::remove_file(path);
    }

    #[test]
    fn apk_download() {
        let content: Vec<u8> = (0..200_000u32).map(|i| (i % 251) as u8).collect();
        let path = temp_apk(&content);
        let server = ApkServer::start(path.clone(), Duration::from_secs(30)).unwrap();
        let resp = http(
            server.port(),
            &format!("GET /{}/VirtuaMouse.apk HTTP/1.1\r\nHost: x\r\n\r\n", server.token()),
        );
        let (head, body) = split(&resp);
        assert!(head.starts_with("HTTP/1.1 200"), "{head}");
        assert!(head.contains("Content-Type: application/vnd.android.package-archive"));
        assert!(head.contains(&format!("Content-Length: {}", content.len())));
        assert!(head.contains("Content-Disposition: attachment; filename=\"VirtuaMouse.apk\""));
        assert!(head.contains("Connection: close"));
        assert_eq!(body, content);
        assert_eq!(server.downloads(), 1);
        server.stop();
        let _ = fs::remove_file(path);
    }

    #[test]
    fn wrong_token_and_traversal() {
        let path = temp_apk(b"apk-bytes");
        let server = ApkServer::start(path.clone(), Duration::from_secs(30)).unwrap();
        let wrong = "0".repeat(32);
        let resp = http(server.port(), &format!("GET /{wrong}/ HTTP/1.1\r\nHost: x\r\n\r\n"));
        assert!(resp.starts_with(b"HTTP/1.1 404"), "{}", String::from_utf8_lossy(&resp));
        let resp = http(server.port(), "GET /../ HTTP/1.1\r\nHost: x\r\n\r\n");
        assert!(resp.starts_with(b"HTTP/1.1 404"), "{}", String::from_utf8_lossy(&resp));
        server.stop();
        let _ = fs::remove_file(path);
    }

    #[test]
    fn stop_closes_the_port() {
        let path = temp_apk(b"apk-bytes");
        let server = ApkServer::start(path.clone(), Duration::from_secs(30)).unwrap();
        let port = server.port();
        server.stop();
        assert!(!server.is_running());
        assert!(TcpStream::connect(("127.0.0.1", port)).is_err());
        let _ = fs::remove_file(path);
    }

    #[test]
    fn ttl_stops_the_server() {
        let path = temp_apk(b"apk-bytes");
        let server = ApkServer::start(path.clone(), Duration::from_millis(300)).unwrap();
        thread::sleep(Duration::from_secs(1));
        assert!(!server.is_running());
        drop(server);
        let _ = fs::remove_file(path);
    }
}
