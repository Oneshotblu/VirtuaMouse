//! Update check: the public release list of the project on GitHub is read 4 s
//! after start and every 12 hours (only when "Check automatically" is on). A
//! newer version shows a red button in the top bar; it downloads the installer
//! into the Downloads folder and starts it on request. Only the public release
//! list is read: nothing about the person or this computer is sent.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use eframe::egui::{self, Align, Layout, RichText, Ui};
use sha2::{Digest, Sha256};

use crate::ui::{DIM, RED, ROW, TEXT};

pub const REPO_URL: &str = "https://github.com/Oneshotblu/VirtuaMouse";
/// The release list (also pre-releases, which "latest" would skip).
const API: &str = "https://api.github.com/repos/Oneshotblu/VirtuaMouse/releases?per_page=20";
const AGENT: &str = "VirtuaMouse-updater";
/// Name of the installer asset: `VirtuaMouse-Setup-<x.y.z>.exe`.
const ASSET_PREFIX: &str = "VirtuaMouse-Setup-";
/// The version this program is.
const INSTALLED: &str = env!("CARGO_PKG_VERSION");

const FIRST_CHECK: Duration = Duration::from_secs(4);
const EVERY: Duration = Duration::from_secs(12 * 3600);

#[derive(Clone, Debug)]
pub struct Release {
    pub version: String,
    pub notes: String,
    pub asset_name: String,
    pub asset_url: String,
    pub asset_size: u64,
    /// `sha256:<hex>` from the release asset, lowercase, when GitHub sends it.
    pub digest: Option<String>,
    pub page: String,
}

#[derive(Clone, Debug, Default)]
pub enum Status {
    /// Not checked yet (or checking switched off).
    #[default]
    Unknown,
    Checking,
    UpToDate { latest: String },
    Available(Release),
    Failed(String),
}

#[derive(Clone, Debug, Default)]
pub enum Download {
    #[default]
    Idle,
    Running { done: u64, total: u64 },
    Done(PathBuf),
    Failed(String),
}

#[derive(Default)]
struct Shared {
    status: Status,
    download: Download,
}

pub struct UpdateUi {
    shared: Arc<Mutex<Shared>>,
    /// The update window is open.
    open: bool,
    /// "Check automatically" (default on).
    auto: bool,
    /// When the next automatic check is due (`None` until the first frame).
    next: Option<Instant>,
}

impl UpdateUi {
    pub fn new() -> Self {
        Self {
            shared: Arc::default(),
            open: false,
            auto: load_auto(),
            next: None,
        }
    }

    fn is_checking(&self) -> bool {
        matches!(self.shared.lock().unwrap().status, Status::Checking)
    }

    /// Starts a check in the background.
    pub fn check_now(&mut self, ctx: &egui::Context) {
        let shared = Arc::clone(&self.shared);
        {
            let mut s = shared.lock().unwrap();
            if matches!(s.status, Status::Checking) {
                return;
            }
            s.status = Status::Checking;
        }
        self.next = Some(Instant::now() + EVERY);
        let c = ctx.clone();
        std::thread::spawn(move || {
            let r = std::panic::catch_unwind(|| {
                net::get(API, None).and_then(|b| parse_release(&String::from_utf8_lossy(&b)))
            })
            .unwrap_or_else(|_| Err("unexpected error".into()));
            let mut s = shared.lock().unwrap();
            s.status = match r {
                Ok(rel) => {
                    if newer(&version_in(&rel.version).unwrap_or_default(), &current()) {
                        Status::Available(rel)
                    } else {
                        Status::UpToDate { latest: rel.version }
                    }
                }
                Err(e) => Status::Failed(e),
            };
            c.request_repaint();
        });
    }

    /// Every frame: does the due automatic check (`allowed` is false in the
    /// screenshot and demo modes, which never touch the network).
    pub fn tick(&mut self, ctx: &egui::Context, allowed: bool) {
        if !allowed || !self.auto {
            return;
        }
        let now = Instant::now();
        let next = *self.next.get_or_insert(now + FIRST_CHECK);
        if now >= next {
            self.check_now(ctx);
            return;
        }
        ctx.request_repaint_after((next - now).clamp(Duration::from_secs(1), Duration::from_secs(3600)));
    }

    fn available(&self) -> Option<Release> {
        match &self.shared.lock().unwrap().status {
            Status::Available(r) => Some(r.clone()),
            _ => None,
        }
    }

    /// The one-line state shown in the "This PC" card.
    pub fn status_text(&self) -> String {
        let s = self.shared.lock().unwrap();
        match &s.status {
            Status::Unknown if !self.auto => "Not checked (automatic check is off)".into(),
            Status::Unknown => "Not checked yet".into(),
            Status::Checking => "Checking...".into(),
            Status::UpToDate { latest } => format!("Up to date ({latest})"),
            Status::Available(r) => format!("Version {} available", r.version),
            Status::Failed(e) => format!("Could not check: {e}"),
        }
    }

    /// The red button, drawn just left of the status pill (nothing without an update).
    pub fn button(&mut self, ui: &mut Ui) {
        let Some(rel) = self.available() else { return };
        let button = egui::Button::new(
            RichText::new("Update")
                .size(12.5)
                .strong()
                .color(egui::Color32::WHITE),
        )
        .fill(RED)
        .corner_radius(15);
        if ui
            .add(button)
            .on_hover_text(format!(
                "VirtuaMouse {} is available (you have {INSTALLED}) - click to download and install it",
                rel.version
            ))
            .clicked()
        {
            self.open = true;
        }
    }

    /// The "Updates" row of the "This PC" card.
    pub fn row(&mut self, ui: &mut Ui) {
        let checking = self.is_checking();
        let available = self.available().is_some();
        ui.label(RichText::new("Updates").size(11.0).color(DIM));
        ui.add_space(3.0);
        ui.horizontal(|ui| {
            ui.add(
                egui::Label::new(
                    RichText::new(self.status_text())
                        .size(12.0)
                        .color(if available { RED } else { TEXT }),
                )
                .truncate(),
            );
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                let check = ui.add_enabled(
                    !checking,
                    egui::Button::new(RichText::new("Check now").size(11.5))
                        .fill(ROW)
                        .corner_radius(6),
                );
                if check.clicked() {
                    self.check_now(ui.ctx());
                }
            });
        });
        ui.add_space(4.0);
        let mut auto = self.auto;
        if ui
            .checkbox(&mut auto, RichText::new("Check automatically").size(12.0))
            .changed()
        {
            self.auto = auto;
            save_auto(auto);
        }
    }

    /// The update window: what is new, download, then install. True when the
    /// installer was started: the program must close before it runs.
    pub fn window(&mut self, ctx: &egui::Context) -> bool {
        if !self.open {
            return false;
        }
        let Some(rel) = self.available() else {
            self.open = false;
            return false;
        };
        let dl = self.shared.lock().unwrap().download.clone();
        let mut close = false;
        let mut start_dl = false;
        let mut install: Option<PathBuf> = None;
        egui::Modal::new(egui::Id::unique("update-modal")).show(ctx, |ui| {
            ui.set_width(440.0f32.min(ctx.content_rect().width() - 60.0).max(240.0));
            ui.label(
                RichText::new(format!("VirtuaMouse {} is available", rel.version))
                    .size(18.0)
                    .strong()
                    .color(TEXT),
            );
            ui.label(
                RichText::new(format!("You have version {INSTALLED}."))
                    .size(12.0)
                    .color(DIM),
            );
            if !rel.notes.trim().is_empty() {
                ui.add_space(8.0);
                egui::ScrollArea::vertical()
                    .id_salt("update-notes")
                    .max_height(200.0)
                    .auto_shrink([false, true])
                    .show(ui, |ui| {
                        ui.add(
                            egui::Label::new(RichText::new(rel.notes.trim()).size(12.0))
                                .wrap(),
                        );
                    });
            }
            ui.add_space(10.0);
            match &dl {
                Download::Idle => {
                    ui.label(
                        RichText::new(format!(
                            "The installer ({}, {}) is saved in your Downloads folder. Your paired phones and settings are kept.",
                            rel.asset_name,
                            human_size(rel.asset_size)
                        ))
                        .size(11.5)
                        .color(DIM),
                    );
                    ui.horizontal(|ui| {
                        if red_button(ui, "Download update", 170.0).clicked() {
                            start_dl = true;
                        }
                        if ui.button("Later").clicked() {
                            close = true;
                        }
                        if ui.link("Release page").clicked() {
                            ctx.open_url(egui::OpenUrl::new_tab(&rel.page));
                        }
                    });
                }
                Download::Running { done, total } => {
                    let f = if *total > 0 { *done as f32 / *total as f32 } else { 0.0 };
                    ui.add(egui::ProgressBar::new(f).show_percentage().animate(true));
                    ui.label(
                        RichText::new(format!("{} of {}", human_size(*done), human_size(*total)))
                            .size(11.5)
                            .color(DIM),
                    );
                    ctx.request_repaint_after(Duration::from_millis(100));
                    if ui.button("Hide (keeps downloading)").clicked() {
                        close = true;
                    }
                }
                Download::Done(p) => {
                    ui.label(RichText::new(format!("Downloaded: {}", p.display())).size(11.5).color(DIM));
                    ui.add_space(4.0);
                    ui.label(
                        RichText::new(
                            "Install now starts the installer and closes VirtuaMouse; the phone reconnects by itself afterwards.",
                        )
                        .size(11.5)
                        .color(DIM),
                    );
                    ui.horizontal(|ui| {
                        if red_button(ui, "Install now", 150.0).clicked() {
                            install = Some(p.clone());
                        }
                        if ui.button("Later").clicked() {
                            close = true;
                        }
                    });
                }
                Download::Failed(e) => {
                    ui.label(RichText::new(format!("The download did not succeed: {e}")).color(RED));
                    ui.horizontal(|ui| {
                        if ui.button("Try again").clicked() {
                            start_dl = true;
                        }
                        if ui.link("Release page").clicked() {
                            ctx.open_url(egui::OpenUrl::new_tab(&rel.page));
                        }
                        if ui.button("Close").clicked() {
                            close = true;
                        }
                    });
                }
            }
        });
        if ctx.input(|i| i.key_pressed(egui::Key::Escape)) {
            close = true;
        }
        if start_dl {
            self.download(ctx, rel);
        }
        let mut started = false;
        if let Some(p) = install {
            match std::process::Command::new(&p).spawn() {
                Ok(_) => {
                    self.open = false;
                    started = true;
                }
                Err(e) => {
                    self.shared.lock().unwrap().download =
                        Download::Failed(format!("the installer could not be started: {e}"));
                }
            }
        }
        if close {
            self.open = false;
        }
        started
    }

    fn download(&mut self, ctx: &egui::Context, rel: Release) {
        let shared = Arc::clone(&self.shared);
        shared.lock().unwrap().download = Download::Running {
            done: 0,
            total: rel.asset_size,
        };
        let c = ctx.clone();
        std::thread::spawn(move || {
            let dir = downloads_dir();
            let dest = dir.join(&rel.asset_name);
            let part = dir.join(format!("{}.part", rel.asset_name));
            let sh = Arc::clone(&shared);
            let c2 = c.clone();
            let progress = move |done: u64, total: u64| {
                sh.lock().unwrap().download = Download::Running {
                    done,
                    total: if total > 0 { total } else { rel.asset_size },
                };
                c2.request_repaint();
            };
            let r = (|| -> Result<PathBuf, String> {
                let bytes = net::get(&rel.asset_url, Some(&progress))?;
                if let Err(e) = check_download(&rel, &bytes) {
                    let _ = std::fs::remove_file(&part);
                    return Err(e);
                }
                std::fs::write(&part, &bytes).map_err(|e| e.to_string())?;
                let _ = std::fs::remove_file(&dest);
                std::fs::rename(&part, &dest).map_err(|e| e.to_string())?;
                Ok(dest)
            })();
            shared.lock().unwrap().download = match r {
                Ok(p) => Download::Done(p),
                Err(e) => Download::Failed(e),
            };
            c.request_repaint();
        });
    }
}

fn red_button(ui: &mut Ui, text: &str, width: f32) -> egui::Response {
    ui.add_sized(
        [width, 32.0],
        egui::Button::new(RichText::new(text).strong())
            .fill(RED)
            .corner_radius(8),
    )
}

/// "1.2.7" from "VirtuaMouse-Setup-1.2.7.exe", "v1.2.7" or "1.2.7".
fn version_in(s: &str) -> Option<Vec<u32>> {
    let mut best: Option<Vec<u32>> = None;
    for part in s.split(|c: char| !(c.is_ascii_digit() || c == '.')) {
        let p = part.trim_matches('.');
        let nums: Vec<u32> = p.split('.').filter_map(|x| x.parse().ok()).collect();
        if nums.len() >= 2
            && p.split('.').count() == nums.len()
            && best.as_ref().map(|b| nums.len() > b.len()).unwrap_or(true)
        {
            best = Some(nums);
        }
    }
    best
}

fn newer(a: &[u32], b: &[u32]) -> bool {
    let n = a.len().max(b.len());
    for i in 0..n {
        let (x, y) = (a.get(i).copied().unwrap_or(0), b.get(i).copied().unwrap_or(0));
        if x != y {
            return x > y;
        }
    }
    false
}

fn current() -> Vec<u32> {
    version_in(INSTALLED).unwrap_or_default()
}

/// Size, "MZ" header and the release digest (when given) must all match.
fn check_download(rel: &Release, bytes: &[u8]) -> Result<(), String> {
    if rel.asset_size > 0 && bytes.len() as u64 != rel.asset_size {
        return Err(format!(
            "incomplete file ({} of {} bytes)",
            bytes.len(),
            rel.asset_size
        ));
    }
    if bytes.len() < 2 || &bytes[..2] != b"MZ" {
        return Err("the file is not a Windows program".into());
    }
    if let Some(want) = &rel.digest {
        if !sha256_hex(bytes).eq_ignore_ascii_case(want) {
            return Err("the downloaded file does not match the release (checksum mismatch)".into());
        }
    }
    Ok(())
}

fn sha256_hex(data: &[u8]) -> String {
    Sha256::digest(data).iter().map(|b| format!("{b:02x}")).collect()
}

/// `sha256:<hex>` → the lowercase hex, when it is a well-formed SHA-256 digest.
fn digest_hex(digest: &str) -> Option<String> {
    let hex = digest.strip_prefix("sha256:")?.trim();
    (hex.len() == 64 && hex.chars().all(|c| c.is_ascii_hexdigit()))
        .then(|| hex.to_ascii_lowercase())
}

fn human_size(bytes: u64) -> String {
    let mb = bytes as f64 / (1024.0 * 1024.0);
    if mb >= 1.0 {
        format!("{mb:.1} MB")
    } else {
        format!("{} KB", (bytes as f64 / 1024.0).round() as u64)
    }
}

/// The Windows Downloads folder.
fn downloads_dir() -> PathBuf {
    if let Some(home) = std::env::var_os("USERPROFILE") {
        let dir = PathBuf::from(home).join("Downloads");
        if dir.is_dir() {
            return dir;
        }
    }
    std::env::temp_dir()
}

/// The switch lives in its own file next to `config.json`: the settings store
/// itself (core/src/store.rs) is outside what this task may change.
fn setting_path() -> Option<PathBuf> {
    std::env::var_os("APPDATA").map(|dir| {
        PathBuf::from(dir)
            .join("VirtuaMouse")
            .join("updates.json")
    })
}

fn load_auto() -> bool {
    setting_path()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .and_then(|s| serde_json::from_str::<serde_json::Value>(&s).ok())
        .and_then(|v| v["check_updates"].as_bool())
        .unwrap_or(true)
}

fn save_auto(on: bool) {
    let Some(path) = setting_path() else { return };
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    let _ = std::fs::write(path, format!("{{\"check_updates\":{on}}}"));
}

/// Reads the release list answer and keeps the newest published release that
/// carries an installer (drafts are skipped).
pub fn parse_release(json: &str) -> Result<Release, String> {
    let v: serde_json::Value =
        serde_json::from_str(json).map_err(|_| "The release information could not be read.".to_string())?;
    let list: Vec<serde_json::Value> = match v {
        serde_json::Value::Array(a) => a,
        other => vec![other],
    };
    let mut best: Option<Release> = None;
    let mut first_err = None;
    for r in list.iter().filter(|r| !r["draft"].as_bool().unwrap_or(false)) {
        match parse_one(r) {
            Ok(rel) => {
                let better = best
                    .as_ref()
                    .map(|b| {
                        newer(
                            &version_in(&rel.version).unwrap_or_default(),
                            &version_in(&b.version).unwrap_or_default(),
                        )
                    })
                    .unwrap_or(true);
                if better {
                    best = Some(rel);
                }
            }
            Err(e) => {
                first_err.get_or_insert(e);
            }
        }
    }
    best.ok_or_else(|| first_err.unwrap_or_else(|| "no release is published yet".into()))
}

/// One release: the installer asset, which also says the version.
fn parse_one(v: &serde_json::Value) -> Result<Release, String> {
    let assets = v["assets"].as_array().cloned().unwrap_or_default();
    let setup = assets
        .iter()
        .find(|a| {
            let name = a["name"].as_str().unwrap_or_default();
            name.get(..ASSET_PREFIX.len())
                .is_some_and(|p| p.eq_ignore_ascii_case(ASSET_PREFIX))
                && name.to_ascii_lowercase().ends_with(".exe")
                && version_in(name).is_some()
        })
        .ok_or("the newest release has no VirtuaMouse-Setup-x.y.z.exe installer")?;
    let asset_name = setup["name"].as_str().unwrap_or_default().to_string();
    let version = version_in(&asset_name).ok_or("the installer does not say its version")?;
    Ok(Release {
        version: version.iter().map(|n| n.to_string()).collect::<Vec<_>>().join("."),
        notes: v["body"].as_str().unwrap_or_default().to_string(),
        asset_url: setup["browser_download_url"].as_str().unwrap_or_default().to_string(),
        asset_size: setup["size"].as_u64().unwrap_or(0),
        digest: setup["digest"].as_str().and_then(digest_hex),
        asset_name,
        page: v["html_url"].as_str().unwrap_or(REPO_URL).to_string(),
    })
}

/// Small HTTPS client on Windows' own WinHTTP (system proxy and certificates).
mod net {
    pub fn get(url: &str, progress: Option<&dyn Fn(u64, u64)>) -> Result<Vec<u8>, String> {
        use windows_sys::Win32::Foundation::GetLastError;
        use windows_sys::Win32::Networking::WinHttp::*;
        let rest = url.strip_prefix("https://").ok_or("only https addresses are used")?;
        let (host, path) = match rest.find('/') {
            Some(i) => (&rest[..i], &rest[i..]),
            None => (rest, "/"),
        };
        let w = |s: &str| -> Vec<u16> { s.encode_utf16().chain(std::iter::once(0)).collect() };
        unsafe {
            let agent = w(super::AGENT);
            let mut session = WinHttpOpen(
                agent.as_ptr(),
                WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
                std::ptr::null(),
                std::ptr::null(),
                0,
            );
            if session.is_null() {
                session = WinHttpOpen(
                    agent.as_ptr(),
                    WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
                    std::ptr::null(),
                    std::ptr::null(),
                    0,
                );
            }
            if session.is_null() {
                return Err("no internet access".into());
            }
            WinHttpSetTimeouts(session, 10_000, 10_000, 15_000, 30_000);
            let close = |h: *mut core::ffi::c_void| {
                if !h.is_null() {
                    WinHttpCloseHandle(h);
                }
            };
            let wh = w(host);
            let conn = WinHttpConnect(session, wh.as_ptr(), INTERNET_DEFAULT_HTTPS_PORT, 0);
            if conn.is_null() {
                close(session);
                return Err("no internet connection".into());
            }
            let verb = w("GET");
            let wp = w(path);
            let req = WinHttpOpenRequest(
                conn,
                verb.as_ptr(),
                wp.as_ptr(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                WINHTTP_FLAG_SECURE,
            );
            let fail = |msg: &str| {
                close(req);
                close(conn);
                close(session);
                Err(msg.to_string())
            };
            if req.is_null() {
                return fail("the request could not be prepared");
            }
            let headers = w("Accept: application/vnd.github+json, application/octet-stream\r\n");
            if WinHttpSendRequest(req, headers.as_ptr(), u32::MAX, std::ptr::null(), 0, 0, 0) == 0
                || WinHttpReceiveResponse(req, std::ptr::null_mut()) == 0
            {
                let e = GetLastError();
                return fail(&format!(
                    "no internet connection or GitHub cannot be reached (error {e})"
                ));
            }
            let mut code: u32 = 0;
            let mut len = 4u32;
            WinHttpQueryHeaders(
                req,
                WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                std::ptr::null(),
                &mut code as *mut u32 as *mut _,
                &mut len,
                std::ptr::null_mut(),
            );
            if code == 404 {
                return fail("no release is published yet");
            }
            if code != 200 {
                return fail(&format!("GitHub answered {code}"));
            }
            let mut total: u32 = 0;
            let mut len = 4u32;
            WinHttpQueryHeaders(
                req,
                WINHTTP_QUERY_CONTENT_LENGTH | WINHTTP_QUERY_FLAG_NUMBER,
                std::ptr::null(),
                &mut total as *mut u32 as *mut _,
                &mut len,
                std::ptr::null_mut(),
            );
            let mut out: Vec<u8> = Vec::with_capacity(total as usize);
            let mut buf = vec![0u8; 256 * 1024];
            loop {
                let mut got = 0u32;
                if WinHttpReadData(req, buf.as_mut_ptr() as *mut _, buf.len() as u32, &mut got) == 0 {
                    return fail("the connection was interrupted");
                }
                if got == 0 {
                    break;
                }
                out.extend_from_slice(&buf[..got as usize]);
                if let Some(p) = progress {
                    p(out.len() as u64, total as u64);
                }
                if out.len() > 512 * 1024 * 1024 {
                    return fail("the file is too large");
                }
            }
            close(req);
            close(conn);
            close(session);
            Ok(out)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = r#"[
        {
            "tag_name": "v9.9.9", "name": "Draft", "draft": true,
            "html_url": "https://github.com/Oneshotblu/VirtuaMouse/releases/tag/draft",
            "body": "not published",
            "assets": [{"name": "VirtuaMouse-Setup-9.9.9.exe", "size": 1,
                        "browser_download_url": "https://example.com/draft.exe"}]
        },
        {
            "tag_name": "v1.0.15", "name": "1.0.15", "draft": false,
            "html_url": "https://github.com/Oneshotblu/VirtuaMouse/releases/tag/v1.0.15",
            "body": "Notes\n- faster pairing",
            "assets": [
                {"name": "VirtuaMouse.apk", "size": 5,
                 "browser_download_url": "https://example.com/app.apk"},
                {"name": "VirtuaMouse-Setup-1.0.15.exe", "size": 4096,
                 "digest": "sha256:ABCDEFabcdef0123456789abcdef0123456789abcdef0123456789abcdef0123",
                 "browser_download_url": "https://example.com/VirtuaMouse-Setup-1.0.15.exe"},
                {"name": "VirtuaMouse-Setup-1.0.15.exe.sig", "size": 3,
                 "browser_download_url": "https://example.com/sig"}
            ]
        },
        {
            "tag_name": "v1.0.20", "name": "1.0.20", "draft": false,
            "html_url": "https://github.com/Oneshotblu/VirtuaMouse/releases/tag/v1.0.20",
            "body": "no installer here",
            "assets": [{"name": "source.tar.gz", "size": 7,
                        "browser_download_url": "https://example.com/src"}]
        },
        {
            "tag_name": "v2.0.0", "name": "2.0.0", "draft": false,
            "html_url": "https://github.com/Oneshotblu/VirtuaMouse/releases/tag/v2.0.0",
            "body": "another program",
            "assets": [{"name": "OtherApp-Setup-2.0.0.exe", "size": 9,
                        "browser_download_url": "https://example.com/other.exe"}]
        }
    ]"#;

    #[test]
    fn versions_compare_number_by_number() {
        assert!(newer(&[1, 2, 10], &[1, 2, 9]));
        assert!(newer(&[1, 3], &[1, 2, 9]));
        assert!(!newer(&[1, 2, 7], &[1, 2, 7]));
        assert!(!newer(&[1, 2], &[1, 2, 0]));
        assert!(!newer(&[1, 0, 14], &[1, 0, 14, 1]));
        assert_eq!(version_in("VirtuaMouse-Setup-1.0.15.exe"), Some(vec![1, 0, 15]));
        assert_eq!(version_in("v1.0.14"), Some(vec![1, 0, 14]));
        assert_eq!(version_in("nightly"), None);
    }

    #[test]
    fn newest_setup_asset_wins() {
        let rel = parse_release(SAMPLE).expect("a release");
        // 1.0.15 is the newest release with a VirtuaMouse-Setup-x.y.z.exe: the
        // draft 9.9.9, the installer-less 1.0.20 and the other program are ignored.
        assert_eq!(rel.version, "1.0.15");
        assert_eq!(rel.asset_name, "VirtuaMouse-Setup-1.0.15.exe");
        assert_eq!(rel.asset_size, 4096);
        assert!(rel.asset_url.ends_with("/VirtuaMouse-Setup-1.0.15.exe"));
        assert_eq!(rel.notes, "Notes\n- faster pairing");
        assert!(rel.page.ends_with("/v1.0.15"));
    }

    #[test]
    fn digest_is_parsed_and_checked() {
        let rel = parse_release(SAMPLE).expect("a release");
        assert_eq!(
            rel.digest.as_deref(),
            Some("abcdefabcdef0123456789abcdef0123456789abcdef0123456789abcdef0123")
        );
        assert_eq!(digest_hex("sha256:00ff"), None);
        assert_eq!(digest_hex("md5:abcdef"), None);
        assert_eq!(
            digest_hex(&format!("sha256:{}", "0".repeat(64))),
            Some("0".repeat(64))
        );
        // A wrong digest, a short file and a file that is not a program are refused.
        let mut wrong = rel.clone();
        wrong.digest = Some("0".repeat(64));
        assert!(check_download(&wrong, b"MZ with the wrong checksum").is_err());
        let mut good = rel.clone();
        good.digest = Some(sha256_hex(b"MZ installer"));
        good.asset_size = 12;
        assert!(check_download(&good, b"MZ installer").is_ok());
        assert!(check_download(&good, b"MZ install").is_err());
        assert!(check_download(&good, b"PK installer").is_err());
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
    }

    #[test]
    fn list_without_installer_says_so() {
        assert_eq!(
            parse_release(r#"[{"draft": false, "assets": []}]"#).unwrap_err(),
            "the newest release has no VirtuaMouse-Setup-x.y.z.exe installer"
        );
        assert_eq!(parse_release("[]").unwrap_err(), "no release is published yet");
    }
}
