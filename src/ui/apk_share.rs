//! "Get the Android app" panel: the PC serves `VirtuaMouse.apk` from a temporary local web page
//! that a QR code points to, so the phone can install the app with no internet.
//!
//! * Same Wi-Fi network: the QR holds the page address on one of the PC's network adapters.
//! * PC's own Wi-Fi: the PC creates a temporary Wi-Fi network (Wi-Fi Direct, random name and
//!   password); the first QR joins it, the second opens the page.
//!
//! The mouse itself stays Bluetooth-only. The server (and the Wi-Fi network) run only while the
//! panel is open, and for 15 minutes at most.

use std::net::Ipv4Addr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use vm_core::apk_share::ApkServer;
use vm_platform::{local_ipv4s, wifi_qr, PcHotspot};

use super::*;

const TTL: Duration = Duration::from_secs(15 * 60);
const APK_NAME: &str = "VirtuaMouse.apk";

/// `VirtuaMouse.apk` next to the executable (installed app); for development, the newest `.apk`
/// in a `dist` folder found going up from there.
pub fn find_apk() -> Option<PathBuf> {
    find_apk_from(std::env::current_exe().ok()?.parent()?)
}

fn find_apk_from(exe_dir: &Path) -> Option<PathBuf> {
    let beside = exe_dir.join(APK_NAME);
    if beside.is_file() {
        return Some(beside);
    }
    exe_dir.ancestors().find_map(|dir| {
        std::fs::read_dir(dir.join("dist"))
            .ok()?
            .flatten()
            .filter(|e| e.path().extension().is_some_and(|x| x.eq_ignore_ascii_case("apk")))
            .filter_map(|e| Some((e.metadata().ok()?.modified().ok()?, e.path())))
            .max()
            .map(|(_, path)| path)
    })
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Mode {
    SameNetwork,
    OwnWifi,
}

/// The PC's own Wi-Fi network, started on a worker thread (it takes seconds).
#[derive(Default)]
enum Hot {
    #[default]
    Idle,
    Starting,
    Ready(PcHotspot),
    Failed(String),
}

struct Share {
    server: ApkServer,
    started: Instant,
    mode: Mode,
    adapters: Vec<(String, Ipv4Addr)>,
    chosen: usize,
    hot: Arc<Mutex<Hot>>,
    /// The Wi-Fi network's notes/failure already went to the Activity log.
    hot_logged: bool,
}

enum View {
    Closed,
    NoApk,
    NoServer(String),
    Share(Share),
}

/// A QR texture: the text it encodes, the texture and its side in points.
type QrTex = (String, TextureHandle, f32);

pub struct ApkPanel {
    view: View,
    qr: [Option<QrTex>; 2],
}

fn locked(hot: &Mutex<Hot>) -> std::sync::MutexGuard<'_, Hot> {
    hot.lock().unwrap_or_else(|p| p.into_inner())
}

impl Share {
    fn url(&self) -> Option<String> {
        let ip = match self.mode {
            Mode::SameNetwork => self.adapters.get(self.chosen)?.1,
            Mode::OwnWifi => match &*locked(&self.hot) {
                Hot::Ready(h) => h.ipv4()?,
                _ => return None,
            },
        };
        Some(self.server.url_for(ip))
    }

    fn start_hotspot(&mut self, ctx: &egui::Context) {
        let shared = Arc::new(Mutex::new(Hot::Starting));
        self.hot = shared.clone();
        self.hot_logged = false;
        let ctx = ctx.clone();
        thread::spawn(move || {
            let result = PcHotspot::start();
            *locked(&shared) = match result {
                Ok(h) => Hot::Ready(h),
                Err(e) => Hot::Failed(e),
            };
            ctx.request_repaint();
        });
    }

    /// Stops the Wi-Fi network off the UI thread. While it is still starting, the worker thread
    /// holds the other reference and the network stops as soon as it finishes starting.
    /// shortcut: leaving and coming back within seconds can hit "adapter busy", press Try again.
    fn stop_hotspot(&mut self) {
        let old = std::mem::take(&mut self.hot);
        thread::spawn(move || drop(old));
    }

    fn set_mode(&mut self, mode: Mode, ctx: &egui::Context) {
        if mode == self.mode {
            return;
        }
        self.mode = mode;
        match mode {
            Mode::OwnWifi => {
                if matches!(*locked(&self.hot), Hot::Idle | Hot::Failed(_)) {
                    self.start_hotspot(ctx);
                }
            }
            Mode::SameNetwork => self.stop_hotspot(),
        }
    }
}

impl ApkPanel {
    pub fn new() -> Self {
        Self { view: View::Closed, qr: [None, None] }
    }

    /// Opens the panel and starts the web page. Only called on a click, never in screenshot mode.
    pub fn open(&mut self, ctx: &egui::Context, apk: Option<PathBuf>, commands: &mut Vec<Command>) {
        self.open_with(ctx, apk, local_ipv4s(), commands);
    }

    fn open_with(
        &mut self,
        ctx: &egui::Context,
        apk: Option<PathBuf>,
        adapters: Vec<(String, Ipv4Addr)>,
        commands: &mut Vec<Command>,
    ) {
        if !matches!(self.view, View::Closed) {
            return;
        }
        let Some(file) = apk else {
            self.view = View::NoApk;
            return;
        };
        self.view = match ApkServer::start(file, TTL) {
            Ok(server) => {
                let mode = if adapters.is_empty() { Mode::OwnWifi } else { Mode::SameNetwork };
                let mut share = Share {
                    server,
                    started: Instant::now(),
                    mode,
                    adapters,
                    chosen: 0,
                    hot: Arc::default(),
                    hot_logged: false,
                };
                if mode == Mode::OwnWifi {
                    share.start_hotspot(ctx);
                }
                commands.push(Command::Log("Android app download page started (15 minutes)".to_owned()));
                View::Share(share)
            }
            Err(e) => View::NoServer(format!("Could not start the download page: {e}")),
        };
    }

    /// Stops the web page and the Wi-Fi network.
    pub fn close(&mut self, commands: &mut Vec<Command>) {
        if let View::Share(share) = &mut self.view {
            share.stop_hotspot();
            share.server.stop();
            commands.push(Command::Log(format!(
                "Android app download page stopped ({} download{})",
                share.server.downloads(),
                if share.server.downloads() == 1 { "" } else { "s" }
            )));
        }
        self.view = View::Closed;
    }

    pub fn window(&mut self, ctx: &egui::Context, commands: &mut Vec<Command>) {
        if matches!(self.view, View::Closed) {
            return;
        }
        let mut close = ctx.input(|i| i.key_pressed(egui::Key::Escape));
        egui::Window::new("Get the Android app")
            .id(egui::Id::unique("apk-share-window"))
            .collapsible(false)
            .resizable(false)
            .anchor(Align2::CENTER_CENTER, [0.0, 0.0])
            .show(ctx, |ui| {
                // A fixed width keeps centred content from stretching the window.
                let wide = matches!(&self.view, View::Share(s) if s.mode == Mode::OwnWifi);
                ui.set_width(if wide { 560.0 } else { 340.0 });
                match &mut self.view {
                    View::NoApk => {
                        ui.label(RichText::new(format!(
                            "{APK_NAME} was not found next to VirtuaMouse.exe, so there is nothing to share. \
                             Reinstall VirtuaMouse to get it back."
                        )).color(RED));
                    }
                    View::NoServer(e) => {
                        ui.label(RichText::new(e.as_str()).color(RED));
                    }
                    View::Share(share) => share_body(ui, ctx, share, &mut self.qr, commands),
                    View::Closed => {}
                }
                ui.add_space(10.0);
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if ui.add(egui::Button::new("Close").fill(ROW).corner_radius(7)).clicked() {
                        close = true;
                    }
                });
            });
        if close {
            self.close(commands);
        }
    }
}

fn share_body(
    ui: &mut Ui,
    ctx: &egui::Context,
    share: &mut Share,
    qr: &mut [Option<QrTex>; 2],
    commands: &mut Vec<Command>,
) {
    let running = share.server.is_running();
    if !running && matches!(*locked(&share.hot), Hot::Ready(_) | Hot::Starting) {
        share.stop_hotspot(); // time is up: nothing left to serve
    }

    ui.horizontal(|ui| {
        let mut mode = share.mode;
        ui.selectable_value(&mut mode, Mode::SameNetwork, "Same Wi-Fi network");
        ui.selectable_value(&mut mode, Mode::OwnWifi, "PC's own Wi-Fi");
        share.set_mode(mode, ctx);
    });
    ui.add_space(8.0);

    let hot = match &*locked(&share.hot) {
        Hot::Idle | Hot::Starting => None,
        Hot::Failed(e) => Some(Err(e.clone())),
        Hot::Ready(h) => Some(Ok((h.ssid().to_owned(), h.passphrase().to_owned(), h.note().map(str::to_owned)))),
    };
    if !share.hot_logged {
        match &hot {
            Some(Err(e)) => commands.push(Command::Log(format!("PC Wi-Fi network for the Android app failed: {e}"))),
            Some(Ok((_, _, Some(note)))) => commands.push(Command::Log(note.clone())),
            _ => {}
        }
        share.hot_logged = hot.is_some();
    }

    let url = share.url();
    let mut retry = false;
    // (chip text, colour)
    let phase = if !running {
        ("Expired", GREY)
    } else if share.mode == Mode::OwnWifi && matches!(hot, Some(Err(_))) {
        ("Error", RED)
    } else if url.is_some() {
        ("Ready", GREEN)
    } else if share.mode == Mode::SameNetwork {
        ("Error", RED)
    } else {
        ("Starting", AMBER)
    };

    if !running {
        ui.label(RichText::new("The link has expired. Close this window and open it again for a new one.").color(DIM));
    } else {
        match share.mode {
            Mode::SameNetwork => {
                if share.adapters.is_empty() {
                    ui.label(RichText::new("No network connection was found. Pick \"PC's own Wi-Fi\" instead.").color(RED));
                } else if let Some(url) = &url {
                    if share.adapters.len() > 1 {
                        let current = &share.adapters[share.chosen.min(share.adapters.len() - 1)];
                        egui::ComboBox::from_id_salt("apk-adapter")
                            .selected_text(format!("{} \u{b7} {}", current.0, current.1))
                            .show_ui(ui, |ui| {
                                for (i, (name, ip)) in share.adapters.iter().enumerate() {
                                    ui.selectable_value(&mut share.chosen, i, format!("{name} \u{b7} {ip}"));
                                }
                            });
                        ui.add_space(6.0);
                    }
                    ui.vertical_centered(|ui| {
                        qr_block(ui, ctx, &mut qr[0], "apk-qr-url", url);
                        ui.add_space(4.0);
                        url_text(ui, url);
                    });
                }
            }
            Mode::OwnWifi => match (&hot, &url) {
                (Some(Ok((ssid, pass, _))), Some(url)) => {
                    ui.horizontal_top(|ui| {
                        ui.vertical(|ui| {
                            step(ui, 1, "Join this Wi-Fi network");
                            qr_block(ui, ctx, &mut qr[0], "apk-qr-wifi", &wifi_qr(ssid, pass));
                            ui.add_space(4.0);
                            field(ui, "Network", ssid);
                            field(ui, "Password", pass);
                        });
                        ui.add_space(14.0);
                        ui.vertical(|ui| {
                            step(ui, 2, "Open the download page");
                            qr_block(ui, ctx, &mut qr[1], "apk-qr-url", url);
                            ui.add_space(4.0);
                            url_text(ui, url);
                        });
                    });
                }
                (Some(Err(e)), _) => {
                    ui.label(RichText::new(e.as_str()).color(RED));
                    ui.add_space(4.0);
                    retry = ui.add(egui::Button::new("Try again").fill(ROW).corner_radius(7)).clicked();
                }
                _ => {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label(RichText::new("Starting the PC's Wi-Fi network, this can take a few seconds...").color(DIM));
                    });
                }
            },
        }
    }
    if retry {
        share.start_hotspot(ctx);
    }

    ui.add_space(10.0);
    for text in [
        "Scan with the phone camera, then allow installing from unknown sources",
        "If the page doesn't open, turn off mobile data for a moment",
        "Windows may ask to allow VirtuaMouse through the firewall: allow it",
    ] {
        ui.add(egui::Label::new(RichText::new(text).size(11.0).color(DIM)).wrap());
    }
    ui.add_space(8.0);
    ui.horizontal(|ui| {
        chip(ui, phase.0, phase.1);
        let n = share.server.downloads();
        ui.label(RichText::new(format!("Downloads: {n}")).size(11.5).color(TEXT));
        if running {
            let left = TTL.saturating_sub(share.started.elapsed()).as_secs() as u32;
            ui.label(RichText::new(format!("Time left: {}", mmss(left))).size(11.5).color(DIM));
        }
    });

    if running {
        // The countdown and the download count; a starting network wakes the window by itself.
        ctx.request_repaint_after(Duration::from_secs(1));
    }
}

fn field(ui: &mut Ui, label: &str, value: &str) {
    ui.horizontal(|ui| {
        ui.label(RichText::new(label).size(11.0).color(DIM));
        ui.add(egui::Label::new(RichText::new(value).size(12.0).monospace().color(TEXT)).selectable(true));
    });
}

fn url_text(ui: &mut Ui, url: &str) {
    ui.add(egui::Label::new(RichText::new(url).size(11.0).monospace().color(TEXT)).selectable(true));
}

fn qr_block(ui: &mut Ui, ctx: &egui::Context, slot: &mut Option<QrTex>, name: &str, text: &str) {
    if slot.as_ref().is_none_or(|(t, _, _)| t != text) {
        let (image, side) = qr_image(text);
        *slot = Some((text.to_owned(), ctx.load_texture(name, image, TextureOptions::NEAREST), side));
    }
    let Some((_, tex, side)) = slot.as_ref() else { return };
    Frame::new().fill(Color32::WHITE).corner_radius(10).inner_margin(Margin::same(6)).show(ui, |ui| {
        ui.add(egui::Image::new(egui::load::SizedTexture::new(tex.id(), Vec2::splat(*side))));
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("vm-apk-panel-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn apk_is_found_beside_the_exe_first_then_newest_in_dist() {
        let root = temp_dir("find");
        let exe_dir = root.join("target").join("debug");
        std::fs::create_dir_all(&exe_dir).unwrap();
        std::fs::create_dir_all(root.join("dist")).unwrap();
        assert_eq!(find_apk_from(&exe_dir), None);

        let old = root.join("dist").join("VirtuaMouse-1.0.1.apk");
        let new = root.join("dist").join("VirtuaMouse-1.0.2.APK");
        std::fs::write(&old, b"old").unwrap();
        std::fs::write(&new, b"new").unwrap();
        std::fs::write(root.join("dist").join("notes.txt"), b"x").unwrap();
        let t0 = std::time::SystemTime::now();
        std::fs::File::options().write(true).open(&old).unwrap().set_modified(t0 - Duration::from_secs(60)).unwrap();
        std::fs::File::options().write(true).open(&new).unwrap().set_modified(t0).unwrap();
        assert_eq!(find_apk_from(&exe_dir), Some(new));

        let beside = exe_dir.join(APK_NAME);
        std::fs::write(&beside, b"installed").unwrap();
        assert_eq!(find_apk_from(&exe_dir), Some(beside));
        let _ = std::fs::remove_dir_all(&root);
    }

    /// The panel starts the server on open, draws a frame with a QR, and stops the server on close.
    #[test]
    fn panel_serves_while_open_and_stops_on_close() {
        let dir = temp_dir("panel");
        let apk = dir.join(APK_NAME);
        std::fs::write(&apk, b"PK-test").unwrap();
        let ctx = egui::Context::default();
        let mut panel = ApkPanel::new();
        let mut commands = Vec::new();
        let adapters = vec![("Test Wi-Fi".to_owned(), Ipv4Addr::new(192, 168, 1, 50))];
        panel.open_with(&ctx, Some(apk), adapters, &mut commands);

        let View::Share(share) = &panel.view else { panic!("panel did not open") };
        assert_eq!(share.mode, Mode::SameNetwork, "an address exists: no Wi-Fi network is started");
        assert!(matches!(*locked(&share.hot), Hot::Idle));
        assert!(share.server.is_running());
        let url = share.url().expect("url");
        assert!(url.starts_with("http://192.168.1.50:"), "{url}");
        let server_url = url.clone();

        for _ in 0..2 {
            ctx.begin_pass(egui::RawInput::default());
            panel.window(&ctx, &mut commands);
            ctx.end_pass().textures_delta.clear(); // nothing paints these textures here
        }
        assert_eq!(panel.qr[0].as_ref().map(|q| q.0.as_str()), Some(server_url.as_str()));

        let View::Share(share) = &panel.view else { panic!() };
        let port = share.server.port();
        panel.close(&mut commands);
        assert!(matches!(panel.view, View::Closed));
        assert!(std::net::TcpStream::connect(("127.0.0.1", port)).is_err(), "port closed after close");
        assert!(commands.iter().any(|c| matches!(c, Command::Log(t) if t.contains("stopped"))));

        // Without an APK nothing starts.
        panel.open_with(&ctx, None, Vec::new(), &mut commands);
        assert!(matches!(panel.view, View::NoApk));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
