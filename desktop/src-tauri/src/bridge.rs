use hyperfocus_core::{EnforcementMode, APP_VERSION};
use hyperfocus_win32::wall_time_ms;
use serde::Serialize;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

pub const BROWSER_BRIDGE_PORT: u16 = 47921;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowserBridgePayload {
    pub app_version: String,
    pub active_mode: EnforcementMode,
    pub strict_focus_active: bool,
    pub blocked_domains: Vec<String>,
    pub release_epoch_ms: Option<i64>,
    pub server_epoch_ms: i64,
    pub tray_exit_locked: bool,
}

impl Default for BrowserBridgePayload {
    fn default() -> Self {
        Self {
            app_version: APP_VERSION.to_string(),
            active_mode: EnforcementMode::None,
            strict_focus_active: false,
            blocked_domains: Vec::new(),
            release_epoch_ms: None,
            server_epoch_ms: 0,
            tray_exit_locked: false,
        }
    }
}

/// Pure-stdlib read-only loopback HTTP server (`127.0.0.1:47921`) that exposes active blocked
/// domains and strict lock state exclusively to the local MV3 companion browser extension.
/// Parks in kernel `accept()` with 0% idle CPU and zero external network access.
pub struct BrowserBridgeServer {
    running: Arc<AtomicBool>,
    payload: Arc<Mutex<BrowserBridgePayload>>,
    last_poll: Arc<Mutex<Option<Instant>>>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl BrowserBridgeServer {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            running: Arc::new(AtomicBool::new(false)),
            payload: Arc::new(Mutex::new(BrowserBridgePayload::default())),
            last_poll: Arc::new(Mutex::new(None)),
            thread: Mutex::new(None),
        })
    }

    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::SeqCst)
    }

    pub fn is_extension_connected(&self) -> bool {
        self.last_poll
            .lock()
            .ok()
            .and_then(|g| *g)
            .is_some_and(|t| t.elapsed() <= Duration::from_secs(90))
    }

    pub fn update_state(
        &self,
        active_mode: EnforcementMode,
        strict_focus_active: bool,
        blocked_domains: Vec<String>,
        release_epoch_ms: Option<i64>,
        tray_exit_locked: bool,
    ) {
        if let Ok(mut guard) = self.payload.lock() {
            guard.active_mode = active_mode;
            guard.strict_focus_active = strict_focus_active;
            guard.blocked_domains = blocked_domains;
            guard.release_epoch_ms = release_epoch_ms;
            guard.tray_exit_locked = tray_exit_locked;
        }
    }

    pub fn start(&self) -> Result<(), String> {
        let mut slot = self
            .thread
            .lock()
            .map_err(|_| "قفل پل مرورگر در دسترس نیست.".to_string())?;
        if slot.is_some() && self.running.load(Ordering::SeqCst) {
            return Ok(());
        }

        let listener = TcpListener::bind(("127.0.0.1", BROWSER_BRIDGE_PORT)).map_err(|e| {
            format!("راه‌اندازی پل محلی مرورگر روی پورت {BROWSER_BRIDGE_PORT} ناموفق بود: {e}")
        })?;

        let running = Arc::clone(&self.running);
        let payload = Arc::clone(&self.payload);
        let last_poll = Arc::clone(&self.last_poll);
        running.store(true, Ordering::SeqCst);

        let handle = thread::Builder::new()
            .name("hf-browser-bridge".to_string())
            .spawn(move || {
                for incoming in listener.incoming() {
                    if !running.load(Ordering::SeqCst) {
                        break;
                    }
                    let Ok(mut stream) = incoming else {
                        continue;
                    };
                    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));
                    let _ = stream.set_write_timeout(Some(Duration::from_millis(500)));
                    handle_connection(&mut stream, &payload, &last_poll);
                }
                running.store(false, Ordering::SeqCst);
            })
            .map_err(|e| format!("ایجاد نخ پل محلی مرورگر ناموفق بود: {e}"))?;

        *slot = Some(handle);
        Ok(())
    }

    pub fn stop(&self) {
        self.running.store(false, Ordering::SeqCst);
        // Wake blocking `accept()` cleanly via a local loopback poke.
        let _ = TcpStream::connect_timeout(
            &([127, 0, 0, 1], BROWSER_BRIDGE_PORT).into(),
            Duration::from_millis(150),
        );
        if let Ok(mut slot) = self.thread.lock() {
            if let Some(j) = slot.take() {
                let _ = j.join();
            }
        }
    }
}

fn handle_connection(
    stream: &mut TcpStream,
    payload: &Arc<Mutex<BrowserBridgePayload>>,
    last_poll: &Arc<Mutex<Option<Instant>>>,
) {
    let mut buf = [0u8; 1024];
    let n = match stream.read(&mut buf) {
        Ok(0) | Err(_) => return,
        Ok(n) => n,
    };
    let req = String::from_utf8_lossy(&buf[..n]);
    let first_line = req.lines().next().unwrap_or("");
    let mut parts = first_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("");

    if method == "OPTIONS" && path == "/v1/status" {
        let resp = concat!(
            "HTTP/1.1 204 No Content\r\n",
            "Access-Control-Allow-Origin: *\r\n",
            "Access-Control-Allow-Methods: GET, OPTIONS\r\n",
            "Access-Control-Allow-Headers: Content-Type\r\n",
            "Connection: close\r\n\r\n"
        );
        let _ = stream.write_all(resp.as_bytes());
        return;
    }

    if method == "GET" && (path == "/v1/status" || path.starts_with("/v1/status?")) {
        if let Ok(mut poll) = last_poll.lock() {
            *poll = Some(Instant::now());
        }
        let mut snap = payload.lock().map(|g| g.clone()).unwrap_or_default();
        snap.server_epoch_ms = wall_time_ms();
        let body = serde_json::to_string(&snap).unwrap_or_else(|_| "{}".to_string());
        let resp = format!(
            "HTTP/1.1 200 OK\r\n\
             Content-Type: application/json; charset=utf-8\r\n\
             Access-Control-Allow-Origin: *\r\n\
             Cache-Control: no-store\r\n\
             Content-Length: {}\r\n\
             Connection: close\r\n\r\n{}",
            body.len(),
            body
        );
        let _ = stream.write_all(resp.as_bytes());
        return;
    }

    let resp = concat!(
        "HTTP/1.1 404 Not Found\r\n",
        "Content-Length: 0\r\n",
        "Connection: close\r\n\r\n"
    );
    let _ = stream.write_all(resp.as_bytes());
}
