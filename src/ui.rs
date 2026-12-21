//! egui user interface for VirtuaMouse.

use std::sync::atomic::{AtomicBool, AtomicIsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use eframe::egui;
use egui::{
    Align, Align2, Color32, FontId, Frame, Layout, Margin, RichText, Sense, Stroke, TextStyle,
    TextureHandle, TextureId, TextureOptions, Ui, Vec2,
};
use qrcode::{EcLevel, QrCode};

use crate::backend::{
    Backend, Command, LinkStatus, PairRequest, QrStatus, QuickAction, QuickSlot, UiState,
};
use vm_platform::ShowSignal;

mod apk_share;
mod quick_edit;
use quick_edit::{quick_card, QuickEdit};

const BG: Color32 = Color32::from_rgb(18, 21, 28);
const CARD: Color32 = Color32::from_rgb(27, 32, 48);
pub(crate) const ROW: Color32 = Color32::from_rgb(35, 41, 59);
const BORDER: Color32 = Color32::from_rgb(44, 51, 71);
const ACCENT: Color32 = Color32::from_rgb(79, 140, 255);
pub(crate) const TEXT: Color32 = Color32::from_rgb(230, 234, 242);
pub(crate) const DIM: Color32 = Color32::from_rgb(138, 147, 168);
const GREEN: Color32 = Color32::from_rgb(53, 199, 122);
const AMBER: Color32 = Color32::from_rgb(240, 180, 41);
pub(crate) const RED: Color32 = Color32::from_rgb(255, 92, 108);
const GREY: Color32 = Color32::from_rgb(139, 146, 161);

/// Shown next to the title in the header.
const VERSION: &str = concat!("v", env!("CARGO_PKG_VERSION"));

/// Hide-on-connect never fires during this time after launch: the phone reconnects by itself within
/// seconds of the start and the person has just opened the window.
const HIDE_STARTUP_GRACE: Duration = Duration::from_secs(60);
/// ... and only when the window has not been the foreground window for this long.
const HIDE_UNUSED_FOR: Duration = Duration::from_secs(10);

pub struct VirtuaUi {
    backend: Arc<dyn Backend>,
    name_edit: String,
    name_loaded: bool,
    revoke_confirm: Option<String>,
    qr_tex: Option<(String, TextureHandle, f32)>,
    icon: Option<TextureHandle>,
    tray: Option<Tray>,
    was_connected: bool,
    started: Instant,
    /// Last time the window was visible and in front (hide-on-connect only for an unused window).
    last_in_use: Instant,
    /// Quit was chosen (tray menu): the close request must go through instead of hiding to the tray.
    quitting: bool,
    screenshot: Option<ShotState>,
    painted_frames: u32,
    shot_requested: bool,
    /// Slot being edited in the Quick launch window, if any.
    quick_editor: Option<QuickEditor>,
    /// Decoded Quick launch icons, keyed by slot (`(icon Arc identity, texture)`).
    quick_icons: Vec<Option<(u64, TextureHandle)>>,
    /// Quick launch edit mode (long press: buttons wiggle, drag to swap, x to remove).
    quick_edit: QuickEdit,
    /// "Get the Android app" window: serves the APK on a temporary local page.
    apk: apk_share::ApkPanel,
    /// Update check, the red Update button and its window.
    update: crate::updates::UpdateUi,
    /// `--demo`: the update check never touches the network.
    demo: bool,
    /// Textures dropped when the window went to the tray (reloaded when shown again).
    assets_freed: bool,
}

struct ShotState {
    path: std::path::PathBuf,
    saved: Arc<AtomicBool>,
}

impl VirtuaUi {
    pub fn new(
        cc: &eframe::CreationContext<'_>,
        backend: Arc<dyn Backend>,
        screenshot_path: Option<std::path::PathBuf>,
        tray: bool,
        show_signal: Option<Arc<ShowSignal>>,
        demo: bool,
    ) -> Self {
        configure_style(&cc.egui_ctx);
        let tray = if tray {
            Tray::new(&cc.egui_ctx, backend.clone(), window_hwnd(cc), show_signal)
        } else {
            None
        };
        // Status, log, pairing and icon changes wake the window instead of a periodic timer. A
        // window hidden in the tray gets no wake (it only burns CPU and memory): showing it again
        // requests a repaint, which reads the latest state.
        let repaint_ctx = cc.egui_ctx.clone();
        let win = tray.as_ref().map(|tray| tray.win.clone());
        backend.watch(Arc::new(move || {
            if !win.as_ref().is_some_and(|win| win.hidden.load(Ordering::SeqCst)) {
                repaint_ctx.request_repaint();
            }
        }));
        let has_shot = screenshot_path.is_some();
        let (width, height, rgba) = crate::icon_rgba();
        let icon = Some(cc.egui_ctx.load_texture(
            "app-icon",
            egui::ColorImage::from_rgba_unmultiplied([width, height], &rgba),
            TextureOptions::LINEAR,
        ));
        Self {
            tray,
            backend,
            name_edit: String::new(),
            name_loaded: false,
            revoke_confirm: None,
            qr_tex: None,
            icon,
            was_connected: false,
            started: Instant::now(),
            last_in_use: Instant::now(),
            quitting: false,
            screenshot: screenshot_path.map(|path| ShotState {
                path,
                saved: Arc::new(AtomicBool::new(false)),
            }),
            painted_frames: 0,
            shot_requested: false,
            quick_editor: None,
            quick_icons: vec![None; QL_SLOTS],
            // VM_QUICK_EDIT only matters for the development screenshot (`--screenshot`).
            quick_edit: QuickEdit::new(has_shot && std::env::var_os("VM_QUICK_EDIT").is_some()),
            apk: apk_share::ApkPanel::new(),
            update: crate::updates::UpdateUi::new(),
            demo,
            assets_freed: false,
        }
    }

    fn qr_texture(&mut self, ctx: &egui::Context, uri: &str) -> (TextureId, f32) {
        let stale = match &self.qr_tex {
            Some((cached, _, _)) => cached != uri,
            None => true,
        };
        if stale {
            let (image, side) = qr_image(uri);
            let handle = ctx.load_texture("pairing-qr", image, TextureOptions::NEAREST);
            self.qr_tex = Some((uri.to_owned(), handle, side));
        }
        let (_, handle, side) = self.qr_tex.as_ref().expect("QR texture");
        (handle.id(), *side)
    }

    /// Tray actions, tooltip and the hide-on-connect transition. Everything the person needs while
    /// the window is hidden (open, disconnect, quit, hide on minimize) is also done straight from
    /// the tray handlers and the watcher thread, so none of it waits for this to run.
    fn poll_tray(&mut self, ctx: &egui::Context, frame: &mut eframe::Frame) {
        let Some(tray) = self.tray.as_mut() else {
            return;
        };
        tray.win.set_hwnd_if_unknown(window_hwnd(frame));

        if tray.quit.swap(false, Ordering::SeqCst) {
            self.quitting = true;
            self.backend.shutdown();
            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            return;
        }

        let text = tray.pending_tooltip.lock().unwrap().clone();
        if text != tray.applied_tooltip {
            let _ = tray.icon.set_tooltip(Some(text.as_str()));
            tray.applied_tooltip = text;
        }

        if tray.win.in_use() {
            self.last_in_use = Instant::now();
        }
        let state = self.backend.snapshot();
        let connected = matches!(state.status, LinkStatus::Connected { .. });
        let open_requested = tray.open.swap(false, Ordering::SeqCst);
        let hidden = tray.win.hidden.load(Ordering::SeqCst);
        let pairing_while_hidden = state.pair_request.is_some() && hidden;

        if pairing_while_hidden {
            tray.win.show_async();
        }
        if open_requested || pairing_while_hidden {
            ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
            ctx.request_repaint();
        } else if connected
            && !self.was_connected
            && state.tray_on_connect
            && !hidden
            && self.started.elapsed() >= HIDE_STARTUP_GRACE
            && self.last_in_use.elapsed() >= HIDE_UNUSED_FOR
        {
            tray.win.hide_async();
        }
        self.was_connected = connected;
    }

    fn pairing_modal(&mut self, ctx: &egui::Context, request: &PairRequest, commands: &mut Vec<Command>) {
        let screen = ctx.viewport_rect();
        egui::Area::new(egui::Id::unique("pairing-dim"))
            .order(egui::Order::Middle)
            .fixed_pos(screen.min)
            .show(ctx, |ui| {
                ui.painter()
                    .rect_filled(screen, 0.0, Color32::from_black_alpha(190));
                ui.allocate_rect(screen, Sense::click());
            });

        egui::Window::new("pairing-request")
            .order(egui::Order::Foreground)
            .title_bar(false)
            .resizable(false)
            .collapsible(false)
            .movable(false)
            .anchor(Align2::CENTER_CENTER, [0.0, 0.0])
            .frame(
                Frame::new()
                    .fill(CARD)
                    .corner_radius(16)
                    .stroke(Stroke::new(1.0, BORDER))
                    .inner_margin(Margin::same(28)),
            )
            .show(ctx, |ui| {
                ui.set_width(340.0);
                ui.vertical_centered(|ui| {
                    ui.add_space(4.0);
                    ui.label(
                        RichText::new(format!("{} wants to pair", request.phone_name))
                            .size(18.0)
                            .strong()
                            .color(TEXT),
                    );
                    ui.add_space(18.0);
                    let code = request.code.as_bytes();
                    let spaced = if code.len() == 6 {
                        format!(
                            "{} {}",
                            String::from_utf8_lossy(&code[..3]),
                            String::from_utf8_lossy(&code[3..])
                        )
                    } else {
                        request.code.clone()
                    };
                    ui.label(
                        RichText::new(spaced)
                            .size(46.0)
                            .strong()
                            .monospace()
                            .color(TEXT),
                    );
                    ui.add_space(12.0);
                    ui.label(
                        RichText::new("Check that your phone shows the same code")
                            .size(12.5)
                            .color(DIM),
                    );
                    ui.add_space(4.0);
                    ui.label(
                        RichText::new(format!("{} s left", request.seconds_left))
                            .size(12.0)
                            .color(AMBER),
                    );
                    ui.add_space(22.0);
                    ui.horizontal(|ui| {
                        let authorize = ui.add_sized(
                            [150.0, 38.0],
                            egui::Button::new(RichText::new("Authorize").strong().color(Color32::WHITE))
                                .fill(ACCENT)
                                .corner_radius(8),
                        );
                        if authorize.clicked() {
                            commands.push(Command::AnswerPairing(true));
                        }
                        let reject = ui.add_sized(
                            [120.0, 38.0],
                            egui::Button::new(RichText::new("Reject").color(TEXT))
                                .fill(ROW)
                                .corner_radius(8),
                        );
                        if reject.clicked() {
                            commands.push(Command::AnswerPairing(false));
                        }
                    });
                    ui.add_space(2.0);
                });
            });
    }
}

impl eframe::App for VirtuaUi {
    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        let mut commands = Vec::new();
        self.apk.close(&mut commands);
        for command in commands {
            self.backend.send(command);
        }
        self.backend.shutdown();
    }

    fn logic(&mut self, ctx: &egui::Context, frame: &mut eframe::Frame) {
        if let Some(tray) = &self.tray {
            let hidden = tray.win.hidden.load(Ordering::SeqCst);
            if hidden && !self.assets_freed {
                // QR and Quick launch icons are not visible in the tray and reload on demand.
                self.qr_tex = None;
                self.quick_icons = vec![None; QL_SLOTS];
                self.assets_freed = true;
            } else if !hidden {
                self.assets_freed = false;
            }
        }
        if self.tray.is_some() {
            self.poll_tray(ctx, frame);
            // No periodic repaint here: the backend wakes the window when status, log or
            // pairing changes, and the tray handlers request a repaint for their own actions.

            // The X button and Alt+F4 hide the window to the tray; only the tray menu quits. A close
            // request that reaches a window that is already hidden cannot come from the person
            // (it is the installer or Windows): that one really closes.
            if !self.quitting && ctx.input(|i| i.viewport().close_requested()) {
                if let Some(tray) = &self.tray {
                    if !tray.win.hidden.load(Ordering::SeqCst) {
                        ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
                        tray.win.hide_async();
                    }
                }
            }
        }

        if let Some(shot) = &self.screenshot {
            if shot.saved.load(Ordering::SeqCst) {
                ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                return;
            }
            // Keep painting even if the window is behind everything else.
            ctx.send_viewport_cmd(egui::ViewportCommand::RequestPaintWhileHidden);
            ctx.request_repaint();
        }
    }

    fn ui(&mut self, ui: &mut Ui, _frame: &mut eframe::Frame) {
        let ctx = ui.ctx().clone();
        // Screenshots and --demo never touch the network.
        self.update.tick(&ctx, self.screenshot.is_none() && !self.demo);
        let state = self.backend.snapshot();
        if !self.name_loaded {
            self.name_edit = state.pc_name.clone();
            self.name_loaded = true;
        }

        let mut commands: Vec<Command> = Vec::new();
        let mut want_apk = false;
        // No QR once the code expired or was used: it is only replaced by "New code".
        // The muted panel that replaces it keeps the size of the last QR (207 before the first one).
        let qr = if state.qr_status == QrStatus::Active {
            let (id, side) = self.qr_texture(&ctx, &state.qr_uri);
            (Some(id), side)
        } else {
            (None, self.qr_tex.as_ref().map_or(207.0, |(_, _, side)| *side))
        };

        top_bar(
            ui,
            &state,
            self.icon.as_ref().map(|tex| tex.id()),
            &mut self.update,
        );

        egui::CentralPanel::default()
            .frame(Frame::new().fill(BG).inner_margin(Margin::symmetric(22, 18)))
            .show(ui, |ui| {
                ui.horizontal_top(|ui| {
                    ui.vertical(|ui| {
                        ui.set_width(392.0);
                        pair_card(ui, &state, qr, &mut commands, &mut want_apk);
                    });
                    ui.add_space(18.0);
                    ui.vertical(|ui| {
                        ui.set_width(ui.available_width());
                        egui::ScrollArea::vertical()
                            .id_salt("right-column")
                            .auto_shrink([false, false])
                            .show(ui, |ui| {
                                this_pc_card(
                                    ui,
                                    &state,
                                    &mut self.name_edit,
                                    &mut self.update,
                                    &mut commands,
                                );
                                ui.add_space(14.0);
                                connection_card(ui, &state, &mut commands);
                                ui.add_space(14.0);
                                quick_card(
                                    ui,
                                    &state,
                                    &mut self.quick_editor,
                                    &mut self.quick_icons,
                                    &mut self.quick_edit,
                                    &mut commands,
                                    &ctx,
                                );
                                ui.add_space(14.0);
                                phones_card(
                                    ui,
                                    &state,
                                    &mut self.revoke_confirm,
                                    &mut commands,
                                );
                                ui.add_space(14.0);
                                activity_card(ui, &state, &mut commands);
                            });
                    });
                });
            });

        if let Some(request) = state.pair_request.clone() {
            self.pairing_modal(&ctx, &request, &mut commands);
        }

        quick_editor_window(&ctx, &mut self.quick_editor, &mut commands);

        // Never in a screenshot: the page and the Wi-Fi network only start from a click.
        if want_apk && self.screenshot.is_none() {
            self.apk.open(&ctx, apk_share::find_apk(), &mut commands);
        }
        self.apk.window(&ctx, &mut commands);

        // The installer runs after this program closes (as after a tray Quit).
        if self.update.window(&ctx) {
            self.quitting = true;
            self.backend.shutdown();
            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
        }

        for command in commands {
            self.backend.send(command);
        }

        // Repaint only while something time-based is on screen (countdowns, live latency); every
        // other change comes from `Backend::watch`. A hidden or minimized window gets no timer.
        let visible = self.tray.as_ref().is_none_or(|tray| {
            !tray.win.hidden.load(Ordering::SeqCst) && !tray.win.is_minimized()
        });
        let time_based = state.pair_request.is_some()
            || (state.qr_status == QrStatus::Active && !state.qr_uri.is_empty())
            || matches!(state.status, LinkStatus::Connected { .. });
        if visible && time_based {
            ctx.request_repaint_after(Duration::from_secs(1));
        }
        // The wiggle is the only thing that animates continuously, and only in edit mode.
        if visible && self.quick_edit.active() {
            ctx.request_repaint_after(Duration::from_millis(16));
        }

        self.painted_frames += 1;
        if let Some(shot) = &self.screenshot {
            ctx.request_repaint();
            if !self.shot_requested && self.painted_frames >= 120 {
                self.shot_requested = true;
                let path = shot.path.clone();
                let saved = shot.saved.clone();
                ctx.request_screenshot(move |image| {
                    let [width, height] = image.resolution();
                    if let Some(parent) = path.parent() {
                        if !parent.as_os_str().is_empty() {
                            let _ = std::fs::create_dir_all(parent);
                        }
                    }
                    let result = image::save_buffer(
                        &path,
                        image.as_raw(),
                        width as u32,
                        height as u32,
                        image::ColorType::Rgba8,
                    );
                    match result {
                        Ok(()) => println!("Screenshot saved to {}", path.display()),
                        Err(err) => eprintln!("Failed to save screenshot: {err}"),
                    }
                    saved.store(true, Ordering::SeqCst);
                });
            }
            if shot.saved.load(Ordering::SeqCst) || self.painted_frames > 600 {
                ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            }
        }
    }
}

fn configure_style(ctx: &egui::Context) {
    ctx.set_theme(egui::ThemePreference::Dark);
    ctx.all_styles_mut(|style| {
        style.visuals = egui::Visuals::dark();
        style.visuals.panel_fill = BG;
        style.visuals.window_fill = CARD;
        style.visuals.extreme_bg_color = Color32::from_rgb(16, 19, 26);
        style.visuals.override_text_color = Some(TEXT);
        style.visuals.selection.bg_fill = ACCENT.gamma_multiply(0.45);
        style.visuals.hyperlink_color = ACCENT;
        style.visuals.widgets.noninteractive.bg_fill = CARD;
        style.visuals.widgets.noninteractive.weak_bg_fill = CARD;
        style.visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0, BORDER);
        style.visuals.widgets.noninteractive.fg_stroke = Stroke::new(1.0, DIM);
        style.visuals.widgets.inactive.bg_fill = ROW;
        style.visuals.widgets.inactive.weak_bg_fill = ROW;
        style.visuals.widgets.inactive.bg_stroke = Stroke::new(1.0, BORDER);
        style.visuals.widgets.inactive.fg_stroke = Stroke::new(1.0, TEXT);
        style.visuals.widgets.hovered.bg_fill = Color32::from_rgb(45, 54, 78);
        style.visuals.widgets.hovered.weak_bg_fill = Color32::from_rgb(45, 54, 78);
        style.visuals.widgets.hovered.bg_stroke = Stroke::new(1.0, ACCENT.gamma_multiply(0.7));
        style.visuals.widgets.hovered.fg_stroke = Stroke::new(1.0, TEXT);
        style.visuals.widgets.active.bg_fill = ACCENT.gamma_multiply(0.8);
        style.visuals.widgets.active.weak_bg_fill = ACCENT.gamma_multiply(0.8);
        style.visuals.widgets.active.bg_stroke = Stroke::new(1.0, ACCENT);
        style.visuals.widgets.active.fg_stroke = Stroke::new(1.0, Color32::WHITE);
        style.spacing.item_spacing = Vec2::new(8.0, 7.0);
        style.spacing.button_padding = Vec2::new(13.0, 7.0);
        style.spacing.interact_size.y = 28.0;
        style.animation_time = 0.15;
        style.text_styles.insert(TextStyle::Body, FontId::proportional(13.5));
        style.text_styles.insert(TextStyle::Button, FontId::proportional(13.5));
        style.text_styles.insert(TextStyle::Small, FontId::proportional(11.0));
        style.text_styles.insert(TextStyle::Heading, FontId::proportional(24.0));
        style.text_styles.insert(TextStyle::Monospace, FontId::monospace(12.0));
    });
}

fn top_bar(
    ui: &mut Ui,
    state: &UiState,
    icon: Option<TextureId>,
    update: &mut crate::updates::UpdateUi,
) {
    egui::Panel::top("top-bar")
        .frame(
            Frame::new()
                .fill(BG)
                .inner_margin(Margin::symmetric(22, 12)),
        )
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                if let Some(icon) = icon {
                    ui.add(
                        egui::Image::new(egui::load::SizedTexture::new(icon, Vec2::splat(34.0)))
                            .corner_radius(9),
                    );
                    ui.add_space(8.0);
                }
                ui.label(RichText::new("VirtuaMouse").size(23.0).strong().color(TEXT));
                ui.label(RichText::new(VERSION).size(12.0).color(ACCENT));
                ui.add_space(4.0);
                ui.label(
                    RichText::new("Bluetooth mouse")
                        .size(11.5)
                        .color(DIM),
                );
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    status_pill(ui, &state.status);
                    // Right to left: the Update button sits just left of the pill.
                    update.button(ui);
                });
            });
        });
}

fn status_pill(ui: &mut Ui, status: &LinkStatus) {
    let (color, text) = match status {
        LinkStatus::Connected { phone } => (GREEN, format!("Connected - {phone}")),
        LinkStatus::Waiting => (ACCENT, "Waiting for phone".to_owned()),
        LinkStatus::PairingRequest => (AMBER, "Pairing request".to_owned()),
        LinkStatus::BluetoothOff => (GREY, "Bluetooth is off or missing".to_owned()),
        LinkStatus::Error(message) => (RED, message.clone()),
    };
    Frame::new()
        .fill(color.gamma_multiply(0.16))
        .corner_radius(20)
        .inner_margin(Margin::symmetric(13, 7))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(RichText::new(text).size(12.5).color(color).strong());
                let (rect, _) = ui.allocate_exact_size(Vec2::new(9.0, 9.0), Sense::hover());
                ui.painter().circle_filled(rect.center(), 4.5, color);
            });
        });
}

fn card<R>(ui: &mut Ui, title: &str, add: impl FnOnce(&mut Ui) -> R) -> R {
    Frame::new()
        .fill(CARD)
        .corner_radius(12)
        .stroke(Stroke::new(1.0, BORDER))
        .inner_margin(Margin::same(16))
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(RichText::new(title).size(15.5).strong().color(TEXT));
            ui.add_space(8.0);
            add(ui)
        })
        .inner
}

fn pair_card(
    ui: &mut Ui,
    state: &UiState,
    qr: (Option<TextureId>, f32),
    commands: &mut Vec<Command>,
    want_apk: &mut bool,
) {
    card(ui, "Pair a new phone", |ui| {
        let max_qr = (ui.available_height() - 300.0).clamp(140.0, 260.0);
        let shown = qr.1.min(max_qr);
        match qr.0 {
            Some(id) => {
                Frame::new()
                    .fill(Color32::WHITE)
                    .corner_radius(10)
                    .inner_margin(Margin::same(10))
                    .show(ui, |ui| {
                        ui.add(egui::Image::new(egui::load::SizedTexture::new(
                            id,
                            Vec2::new(shown, shown),
                        )));
                    });
            }
            None => {
                let text = match state.qr_status {
                    QrStatus::Used => "Code used \u{2014} press New code",
                    _ => "Code expired \u{2014} press New code",
                };
                Frame::new()
                    .fill(ROW)
                    .stroke(Stroke::new(1.0, BORDER))
                    .corner_radius(10)
                    .inner_margin(Margin::same(10))
                    .show(ui, |ui| {
                        ui.add_sized(
                            [shown, shown],
                            egui::Label::new(RichText::new(text).size(14.0).color(DIM)).wrap(),
                        );
                    });
            }
        }
        ui.add_space(7.0);
        ui.add(
            egui::Label::new(
                RichText::new(
                    "Open VirtuaMouse on your phone -> Pair with PC -> scan this code",
                )
                .size(12.0)
                .color(DIM),
            )
            .wrap(),
        );
        ui.add_space(7.0);
        let fraction = if state.qr_lifetime == 0 {
            0.0
        } else {
            state.qr_seconds_left as f32 / state.qr_lifetime as f32
        };
        ui.add(
            egui::ProgressBar::new(fraction)
                .desired_width(ui.available_width())
                .fill(ACCENT)
                .corner_radius(4)
                .text(
                    RichText::new(if state.qr_status == QrStatus::Active {
                        format!("Code expires in {}", mmss(state.qr_seconds_left))
                    } else {
                        "No active code".to_owned()
                    })
                    .size(11.0)
                    .color(TEXT),
                ),
        );
        ui.add_space(6.0);
        let (new_code, get_app) = ui
            .horizontal(|ui| {
                let app_width = 150.0;
                let new_code = ui.add_sized(
                    [ui.available_width() - app_width - ui.spacing().item_spacing.x, 34.0],
                    egui::Button::new(RichText::new("New code").strong())
                        .fill(ACCENT)
                        .corner_radius(8),
                );
                let get_app = ui.add_sized(
                    [app_width, 34.0],
                    egui::Button::new(RichText::new("Get the Android app").size(12.0).color(TEXT))
                        .fill(ROW)
                        .corner_radius(8),
                );
                (new_code, get_app)
            })
            .inner;
        if new_code.clicked() {
            commands.push(Command::NewCode);
        }
        if get_app
            .on_hover_text("Install VirtuaMouse on the phone from this PC, no internet needed")
            .clicked()
        {
            *want_apk = true;
        }
        ui.add_space(6.0);
        ui.add(
            egui::Label::new(
                RichText::new(
                    "Works offline over Bluetooth. The code is single-use and contains no password.",
                )
                .size(10.5)
                .color(DIM),
            )
            .wrap(),
        );
        ui.add_space(9.0);
        step(ui, 1, "Scan the code with the phone");
        step(ui, 2, "Check the 6-digit code matches");
        step(ui, 3, "Click Authorize");
        step(ui, 4, "The phone reconnects automatically next time");
    });
}

fn step(ui: &mut Ui, number: u32, text: &str) {
    ui.horizontal(|ui| {
        let (rect, _) = ui.allocate_exact_size(Vec2::new(20.0, 20.0), Sense::hover());
        ui.painter().circle_filled(rect.center(), 10.0, ROW);
        ui.painter().text(
            rect.center(),
            Align2::CENTER_CENTER,
            number.to_string(),
            FontId::proportional(11.0),
            ACCENT,
        );
        ui.add(egui::Label::new(RichText::new(text).size(11.5).color(DIM)).wrap());
    });
    ui.add_space(1.0);
}

fn this_pc_card(
    ui: &mut Ui,
    state: &UiState,
    name_edit: &mut String,
    update: &mut crate::updates::UpdateUi,
    commands: &mut Vec<Command>,
) {
    card(ui, "This PC", |ui| {
        ui.label(RichText::new("Computer name").size(11.0).color(DIM));
        ui.add_space(5.0);
        ui.horizontal(|ui| {
            ui.add(
                egui::TextEdit::singleline(name_edit)
                    .desired_width(ui.available_width() - 78.0)
                    .margin(Margin::symmetric(9, 6)),
            );
            let save = ui.add_sized(
                [64.0, 30.0],
                egui::Button::new(RichText::new("Save").color(Color32::WHITE))
                    .fill(ACCENT)
                    .corner_radius(7),
            );
            if save.clicked() {
                commands.push(Command::SetPcName(name_edit.clone()));
            }
        });
        ui.add_space(10.0);
        let short = short_device_id(&state.device_id);
        ui.horizontal(|ui| {
            ui.vertical(|ui| {
                ui.label(RichText::new("Device ID").size(11.0).color(DIM));
                ui.label(RichText::new(short).size(12.5).monospace().color(TEXT));
            });
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                let copy = ui.add(
                    egui::Button::new(RichText::new("Copy").size(11.5))
                        .fill(ROW)
                        .corner_radius(6),
                );
                if copy.clicked() {
                    ui.ctx().copy_text(state.device_id.clone());
                }
            });
        });
        ui.add_space(10.0);
        kv(ui, "Bluetooth address", &state.bt_address);
        kv(ui, "Adapter", &state.adapter_name);
        let listener = match state.channel {
            Some(channel) => format!("Bluetooth Classic · RFCOMM channel {channel}"),
            None => "Bluetooth listener not running".to_owned(),
        };
        kv(ui, "Listener", &listener);
        ui.add_space(10.0);
        update.row(ui);
    });
}

fn connection_card(ui: &mut Ui, state: &UiState, commands: &mut Vec<Command>) {
    card(ui, "Connection", |ui| {
        tray_option(ui, state, commands);
        ui.add_space(10.0);
        let connected = state.connected_phone.clone();
        let phone = connected.clone().unwrap_or_else(|| "No phone connected".to_owned());
        ui.horizontal(|ui| {
            ui.label(RichText::new(phone).size(15.0).strong().color(TEXT));
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                let is_connected = connected.is_some();
                let disconnect = ui.add_enabled(
                    is_connected,
                    egui::Button::new(RichText::new("Disconnect").size(12.0))
                        .fill(ROW)
                        .corner_radius(7),
                );
                if disconnect.clicked() {
                    commands.push(Command::Disconnect);
                }
            });
        });
        ui.add_space(8.0);
        let since = state.connected_since.clone().unwrap_or_else(|| "-".to_owned());
        kv(ui, "Connected since", &since);
        let activity = match state.last_activity_ms {
            Some(ms) => format!("{ms} ms ago"),
            None => "-".to_owned(),
        };
        kv(ui, "Last activity", &activity);
        kv(ui, "Input events/s", &format!("{:.0}", state.events_per_sec));
        kv(ui, "Encrypted", "AES-256-GCM · P-256 ECDH");
    });
}

fn tray_option(ui: &mut Ui, state: &UiState, commands: &mut Vec<Command>) {
    let mut hide_to_tray = state.tray_on_connect;
    if ui
        .checkbox(
            &mut hide_to_tray,
            RichText::new("Hide to tray after connecting").size(12.0),
        )
        .changed()
    {
        commands.push(Command::SetTrayOnConnect(hide_to_tray));
    }
    ui.add_space(10.0);
}

fn phones_card(
    ui: &mut Ui,
    state: &UiState,
    revoke_confirm: &mut Option<String>,
    commands: &mut Vec<Command>,
) {
    card(ui, "Authorized phones", |ui| {
        if state.phones.is_empty() {
            ui.label(
                RichText::new("No phones authorized yet.")
                    .size(12.5)
                    .color(DIM),
            );
            return;
        }
        for phone in &state.phones {
            Frame::new()
                .fill(ROW)
                .corner_radius(8)
                .inner_margin(Margin::symmetric(11, 8))
                .show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal(|ui| {
                        ui.vertical(|ui| {
                            ui.label(
                                RichText::new(&phone.name).size(13.0).strong().color(TEXT),
                            );
                            ui.label(
                                RichText::new(format!(
                                    "{} · paired {} · last seen {}",
                                    phone.short_id, phone.paired_at, phone.last_seen
                                ))
                                .size(10.5)
                                .color(DIM),
                            );
                        });
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            if *revoke_confirm == Some(phone.id.clone()) {
                                let cancel = ui.add(
                                    egui::Button::new(RichText::new("Cancel").size(11.0))
                                        .fill(CARD)
                                        .corner_radius(6),
                                );
                                if cancel.clicked() {
                                    *revoke_confirm = None;
                                }
                                let yes = ui.add(
                                    egui::Button::new(
                                        RichText::new("Confirm").size(11.0).color(RED),
                                    )
                                    .fill(CARD)
                                    .corner_radius(6),
                                );
                                if yes.clicked() {
                                    commands.push(Command::Revoke(phone.id.clone()));
                                    *revoke_confirm = None;
                                }
                            } else {
                                let revoke = ui.add(
                                    egui::Button::new(RichText::new("Revoke").size(11.0))
                                        .fill(CARD)
                                        .corner_radius(6),
                                );
                                if revoke.clicked() {
                                    *revoke_confirm = Some(phone.id.clone());
                                }
                                let (label, color) = if phone.active {
                                    ("Active", GREEN)
                                } else {
                                    ("Offline", GREY)
                                };
                                chip(ui, label, color);
                            }
                        });
                    });
                });
            ui.add_space(6.0);
        }
        if revoke_confirm.is_some() {
            ui.label(
                RichText::new("Revoke this phone? It will need to pair again.")
                    .size(11.0)
                    .color(AMBER),
            );
        }
    });
}

fn activity_card(ui: &mut Ui, state: &UiState, commands: &mut Vec<Command>) {
    card(ui, "Activity", |ui| {
        egui::ScrollArea::vertical()
            .id_salt("activity-log")
            .max_height(160.0)
            .auto_shrink([false, false])
            .stick_to_bottom(true)
            .show(ui, |ui| {
                if state.log.is_empty() {
                    ui.label(RichText::new("No activity yet.").size(12.0).color(DIM));
                }
                for (time, text) in state.log.iter() {
                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new(time)
                                .size(10.5)
                                .monospace()
                                .color(DIM),
                        );
                        ui.add(
                            egui::Label::new(RichText::new(text).size(12.0).color(TEXT))
                                .wrap(),
                        );
                    });
                }
            });
        ui.add_space(8.0);
        ui.horizontal(|ui| {
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                let button = ui
                    .add(
                        egui::Button::new(RichText::new("Open log folder").size(11.0))
                            .fill(ROW)
                            .corner_radius(7),
                    )
                    .on_hover_text(format!("{}\\virtuamouse.log", state.log_dir));
                if button.clicked() {
                    commands.push(Command::OpenLogFolder);
                }
            });
        });
    });
}

// ---------------------------------------------------------------------------
// Quick launch (PC side of TASK-21)
// ---------------------------------------------------------------------------

const QL_SLOTS: usize = 20;
const QL_LABEL_MAX: usize = 24;

const MODIFIERS: [&str; 4] = ["Ctrl", "Shift", "Alt", "Win"];

const MAIN_KEYS: &[&str] = &[
    "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M", "N", "O", "P", "Q", "R", "S",
    "T", "U", "V", "W", "X", "Y", "Z", "0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "F1",
    "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12", "F13", "F14", "F15",
    "F16", "F17", "F18", "F19", "F20", "F21", "F22", "F23", "F24", "Enter", "Esc", "Tab", "Space",
    "Backspace", "Delete", "Insert", "Home", "End", "PageUp", "PageDown", "Up", "Down", "Left",
    "Right", "PrintScreen", "CapsLock", "VolumeUp", "VolumeDown", "VolumeMute", "MediaPlayPause",
    "MediaNext", "MediaPrev", "MediaStop", "BrowserBack", "BrowserForward",
];

struct Preset {
    name: &'static str,
    keys: &'static [&'static str],
}

const PRESETS: &[Preset] = &[
    Preset { name: "Copy", keys: &["Ctrl", "C"] },
    Preset { name: "Paste", keys: &["Ctrl", "V"] },
    Preset { name: "Cut", keys: &["Ctrl", "X"] },
    Preset { name: "Undo", keys: &["Ctrl", "Z"] },
    Preset { name: "Redo", keys: &["Ctrl", "Y"] },
    Preset { name: "Select all", keys: &["Ctrl", "A"] },
    Preset { name: "Save", keys: &["Ctrl", "S"] },
    Preset { name: "Find", keys: &["Ctrl", "F"] },
    Preset { name: "Close window", keys: &["Alt", "F4"] },
    Preset { name: "Switch app", keys: &["Alt", "Tab"] },
    Preset { name: "Task view", keys: &["Win", "Tab"] },
    Preset { name: "Show desktop", keys: &["Win", "D"] },
    Preset { name: "File Explorer", keys: &["Win", "E"] },
    Preset { name: "Screenshot", keys: &["Win", "Shift", "S"] },
    Preset { name: "Task Manager", keys: &["Ctrl", "Shift", "Esc"] },
    Preset { name: "Volume up", keys: &["VolumeUp"] },
    Preset { name: "Volume down", keys: &["VolumeDown"] },
    Preset { name: "Mute", keys: &["VolumeMute"] },
    Preset { name: "Play/Pause", keys: &["MediaPlayPause"] },
    Preset { name: "Next track", keys: &["MediaNext"] },
    Preset { name: "Previous track", keys: &["MediaPrev"] },
];

#[derive(Clone, Copy, PartialEq, Eq)]
enum QuickKind {
    Empty,
    Program,
    Keys,
}

struct QuickEditor {
    slot: usize,
    kind: QuickKind,
    label: String,
    path: String,
    args: String,
    mods: [bool; 4],
    /// Empty = no main key (a single modifier is a valid action).
    key: String,
    preset: Option<usize>,
}

impl QuickEditor {
    fn from_slot(slot: usize, saved: &QuickSlot) -> Self {
        let mut editor = QuickEditor {
            slot,
            kind: QuickKind::Empty,
            label: saved.label.clone(),
            path: String::new(),
            args: String::new(),
            mods: [false; 4],
            key: String::new(),
            preset: None,
        };
        match &saved.action {
            QuickAction::Empty => {}
            QuickAction::Program { path, args } => {
                editor.kind = QuickKind::Program;
                editor.path = path.clone();
                editor.args = args.clone();
            }
            QuickAction::Keys { keys } => {
                editor.kind = QuickKind::Keys;
                for key in keys {
                    match MODIFIERS.iter().position(|name| name == key) {
                        Some(i) => editor.mods[i] = true,
                        None => editor.key = key.clone(),
                    }
                }
                editor.preset = PRESETS.iter().position(|preset| {
                    preset.keys.len() == keys.len()
                        && preset.keys.iter().zip(keys).all(|(a, b)| a == b)
                });
            }
        }
        editor
    }

    fn keys(&self) -> Vec<String> {
        let mut keys: Vec<String> = MODIFIERS
            .iter()
            .enumerate()
            .filter(|(i, _)| self.mods[*i])
            .map(|(_, name)| (*name).to_owned())
            .collect();
        if !self.key.is_empty() {
            keys.push(self.key.clone());
        }
        keys
    }

    fn default_label(&self) -> String {
        match self.kind {
            QuickKind::Empty => String::new(),
            QuickKind::Program => std::path::Path::new(self.path.trim())
                .file_stem()
                .map(|stem| stem.to_string_lossy().into_owned())
                .unwrap_or_default(),
            QuickKind::Keys => match self.preset {
                Some(i) => PRESETS[i].name.to_owned(),
                None => self.keys().join("+"),
            },
        }
    }

    fn to_slot(&self) -> QuickSlot {
        let action = match self.kind {
            QuickKind::Empty => QuickAction::Empty,
            QuickKind::Program => QuickAction::Program {
                path: self.path.trim().to_owned(),
                args: self.args.trim().to_owned(),
            },
            QuickKind::Keys => QuickAction::Keys { keys: self.keys() },
        };
        let label = if self.label.trim().is_empty() {
            self.default_label()
        } else {
            self.label.trim().to_owned()
        };
        QuickSlot {
            label: cut_bytes(&label, QL_LABEL_MAX),
            action,
            icon_png: None,
        }
    }
}

fn cut_bytes(text: &str, max: usize) -> String {
    let mut end = text.len().min(max);
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    text[..end].to_owned()
}

fn cut_chars(text: &str, max: usize) -> String {
    if text.chars().count() <= max {
        return text.to_owned();
    }
    let mut out: String = text.chars().take(max).collect();
    out.push('\u{2026}');
    out
}

fn slot_texture(
    ctx: &egui::Context,
    icons: &mut Vec<Option<(u64, TextureHandle)>>,
    index: usize,
    png: Option<&Arc<[u8]>>,
) -> Option<TextureId> {
    let png = png?;
    // The Arc identity is the cache key: a new icon is a new allocation, so the PNG bytes are
    // never hashed on a frame.
    let key = png.as_ptr() as usize as u64;
    if icons.len() <= index {
        icons.resize_with(index + 1, || None);
    }
    if let Some((cached, texture)) = &icons[index] {
        if *cached == key {
            return Some(texture.id());
        }
    }
    let image = image::load_from_memory(png).ok()?.to_rgba8();
    let size = [image.width() as usize, image.height() as usize];
    let texture = ctx.load_texture(
        format!("quick-icon-{index}"),
        egui::ColorImage::from_rgba_unmultiplied(size, image.as_raw()),
        TextureOptions::LINEAR,
    );
    let id = texture.id();
    icons[index] = Some((key, texture));
    Some(id)
}

fn quick_editor_window(ctx: &egui::Context, editor: &mut Option<QuickEditor>, commands: &mut Vec<Command>) {
    let Some(current) = editor.as_mut() else {
        return;
    };
    let mut close = false;
    egui::Window::new(format!("Quick launch \u{b7} button {}", current.slot + 1))
        .id(egui::Id::unique("quick-slot-editor"))
        .collapsible(false)
        .resizable(false)
        .default_width(460.0)
        .anchor(Align2::CENTER_CENTER, [0.0, 0.0])
        .show(ctx, |ui| {
            ui.horizontal(|ui| {
                ui.label(RichText::new("Type").size(11.0).color(DIM));
                ui.selectable_value(&mut current.kind, QuickKind::Empty, "Empty");
                ui.selectable_value(&mut current.kind, QuickKind::Program, "Program");
                ui.selectable_value(&mut current.kind, QuickKind::Keys, "Keys");
            });
            ui.add_space(8.0);
            let hint = current.default_label();
            ui.horizontal(|ui| {
                ui.label(RichText::new("Label").size(11.0).color(DIM));
                ui.add(
                    egui::TextEdit::singleline(&mut current.label)
                        .hint_text(hint)
                        .char_limit(QL_LABEL_MAX)
                        .desired_width(ui.available_width() - 44.0),
                );
                ui.label(
                    RichText::new(format!("{}/{QL_LABEL_MAX}", current.label.len()))
                        .size(9.5)
                        .color(DIM),
                );
            });
            ui.add_space(8.0);
            match current.kind {
                QuickKind::Empty => {
                    ui.label(
                        RichText::new("This button is empty on the phone.")
                            .size(11.0)
                            .color(DIM),
                    );
                }
                QuickKind::Program => quick_editor_program(current, ui),
                QuickKind::Keys => quick_editor_keys(current, ui),
            }
            ui.add_space(14.0);
            ui.horizontal(|ui| {
                let valid = current.kind != QuickKind::Program || !current.path.trim().is_empty();
                let save = ui.add_enabled(
                    valid,
                    egui::Button::new(RichText::new("Save").strong())
                        .fill(ACCENT)
                        .corner_radius(7),
                );
                if save.clicked() {
                    commands.push(Command::SetQuickSlot(current.slot, current.to_slot()));
                    close = true;
                }
                let test = ui.add_enabled(
                    valid,
                    egui::Button::new(RichText::new("Test").color(TEXT))
                        .fill(ROW)
                        .corner_radius(7),
                );
                if test.clicked() {
                    commands.push(Command::SetQuickSlot(current.slot, current.to_slot()));
                    commands.push(Command::TestQuickSlot(current.slot));
                    close = true;
                }
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if ui
                        .add(
                            egui::Button::new(RichText::new("Cancel").size(12.0))
                                .fill(ROW)
                                .corner_radius(7),
                        )
                        .clicked()
                    {
                        close = true;
                    }
                    if ui
                        .add(
                            egui::Button::new(RichText::new("Clear").size(12.0).color(RED))
                                .fill(ROW)
                                .corner_radius(7),
                        )
                        .clicked()
                    {
                        commands.push(Command::SetQuickSlot(current.slot, QuickSlot::default()));
                        close = true;
                    }
                });
            });
        });
    if close {
        *editor = None;
    }
}

fn quick_editor_program(editor: &mut QuickEditor, ui: &mut Ui) {
    ui.horizontal(|ui| {
        ui.label(RichText::new("Program").size(11.0).color(DIM));
        ui.add(
            egui::TextEdit::singleline(&mut editor.path)
                .hint_text(r"C:\Windows\System32\notepad.exe")
                .desired_width(ui.available_width() - 78.0),
        );
        if ui
            .add(
                egui::Button::new(RichText::new("Browse\u{2026}").size(11.5))
                    .fill(ROW)
                    .corner_radius(6),
            )
            .clicked()
        {
            if let Some(path) = rfd::FileDialog::new()
                .add_filter("Programs", &["exe", "lnk"])
                .add_filter("All files", &["*"])
                .pick_file()
            {
                editor.path = path.display().to_string();
                if editor.label.trim().is_empty() {
                    editor.label = std::path::Path::new(&editor.path)
                        .file_stem()
                        .map(|stem| stem.to_string_lossy().into_owned())
                        .unwrap_or_default();
                }
            }
        }
    });
    ui.add_space(5.0);
    ui.horizontal(|ui| {
        ui.label(RichText::new("Arguments").size(11.0).color(DIM));
        ui.add(
            egui::TextEdit::singleline(&mut editor.args)
                .hint_text("optional")
                .desired_width(ui.available_width() - 70.0),
        );
    });
    ui.add_space(5.0);
    ui.add(
        egui::Label::new(
            RichText::new(
                "Started on this PC with the arguments above. The phone never sees or sends the path.",
            )
            .size(10.0)
            .color(DIM),
        )
        .wrap(),
    );
}

fn quick_editor_keys(editor: &mut QuickEditor, ui: &mut Ui) {
    ui.horizontal(|ui| {
        ui.label(RichText::new("Modifiers").size(11.0).color(DIM));
        for (i, name) in MODIFIERS.iter().enumerate() {
            if ui
                .checkbox(&mut editor.mods[i], RichText::new(*name).size(11.5))
                .changed()
            {
                editor.preset = None;
            }
        }
    });
    ui.add_space(6.0);
    ui.horizontal(|ui| {
        ui.label(RichText::new("Main key").size(11.0).color(DIM));
        let current = if editor.key.is_empty() {
            "(none)".to_owned()
        } else {
            editor.key.clone()
        };
        egui::ComboBox::from_id_salt("quick-main-key")
            .selected_text(current)
            .width(150.0)
            .show_ui(ui, |ui| {
                if ui
                    .selectable_value(&mut editor.key, String::new(), "(none)")
                    .changed()
                {
                    editor.preset = None;
                }
                for key in MAIN_KEYS {
                    if ui
                        .selectable_value(&mut editor.key, (*key).to_owned(), *key)
                        .changed()
                    {
                        editor.preset = None;
                    }
                }
            });
        ui.add_space(8.0);
        ui.label(RichText::new("Presets").size(11.0).color(DIM));
        let current = editor
            .preset
            .map(|i| PRESETS[i].name.to_owned())
            .unwrap_or_else(|| "Choose\u{2026}".to_owned());
        egui::ComboBox::from_id_salt("quick-preset")
            .selected_text(current)
            .width(170.0)
            .show_ui(ui, |ui| {
                for (i, preset) in PRESETS.iter().enumerate() {
                    if ui
                        .selectable_label(editor.preset == Some(i), preset.name)
                        .clicked()
                    {
                        editor.preset = Some(i);
                        editor.mods = [false; 4];
                        editor.key.clear();
                        for key in preset.keys {
                            match MODIFIERS.iter().position(|name| name == key) {
                                Some(m) => editor.mods[m] = true,
                                None => editor.key = (*key).to_owned(),
                            }
                        }
                        editor.label = preset.name.to_owned();
                    }
                }
            });
    });
    ui.add_space(5.0);
    ui.add(
        egui::Label::new(
            RichText::new(
                "Modifiers are pressed first, then the main key; all are released in reverse order.",
            )
            .size(10.0)
            .color(DIM),
        )
        .wrap(),
    );
}

fn chip(ui: &mut Ui, text: &str, color: Color32) {
    Frame::new()
        .fill(color.gamma_multiply(0.16))
        .corner_radius(20)
        .inner_margin(Margin::symmetric(8, 3))
        .show(ui, |ui| {
            ui.label(RichText::new(text).size(10.5).color(color).strong());
        });
}

fn kv(ui: &mut Ui, label: &str, value: &str) {
    ui.horizontal(|ui| {
        ui.label(RichText::new(label).size(11.0).color(DIM));
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            ui.add(
                egui::Label::new(RichText::new(value).size(12.0).color(TEXT))
                    .truncate(),
            );
        });
    });
    ui.add_space(2.0);
}

fn short_device_id(id: &str) -> String {
    let short: String = id.chars().take(8).collect();
    format!("{short}...")
}

fn mmss(seconds: u32) -> String {
    format!("{}:{:02}", seconds / 60, seconds % 60)
}

fn qr_image(uri: &str) -> (egui::ColorImage, f32) {
    let code = QrCode::with_error_correction_level(uri.as_bytes(), EcLevel::M)
        .or_else(|_| QrCode::new(b"vmouse://pair?v=1"))
        .expect("QR code");
    let modules = code.width();
    let quiet_zone = 4usize;
    let total_modules = modules + quiet_zone * 2;
    let scale = (260 / total_modules).max(2);
    let side = total_modules * scale;
    let colors = code.to_colors();

    let mut pixels = vec![Color32::WHITE; side * side];
    for y in 0..modules {
        for x in 0..modules {
            if colors[y * modules + x] == qrcode::Color::Dark {
                let px0 = (x + quiet_zone) * scale;
                let py0 = (y + quiet_zone) * scale;
                for py in py0..py0 + scale {
                    for px in px0..px0 + scale {
                        pixels[py * side + px] = Color32::from_rgb(12, 15, 22);
                    }
                }
            }
        }
    }

    (
        egui::ColorImage::new([side, side], pixels),
        (side as f32).min(260.0),
    )
}

// ---------------------------------------------------------------------------
// System tray
// ---------------------------------------------------------------------------

/// The main window as Win32 sees it: its HWND and whether it is hidden to the tray. Shared by the
/// tray handlers and the watcher thread, which talk to Win32 directly: hiding, restoring and
/// quitting must never wait for egui to produce a frame (a hidden window gets no paint events).
struct WindowCtl {
    /// 0 = not known yet.
    hwnd: AtomicIsize,
    hidden: AtomicBool,
}

impl WindowCtl {
    fn new(hwnd: Option<isize>) -> Self {
        Self {
            hwnd: AtomicIsize::new(hwnd.unwrap_or(0)),
            hidden: AtomicBool::new(false),
        }
    }

    fn set_hwnd_if_unknown(&self, hwnd: Option<isize>) {
        if let Some(hwnd) = hwnd {
            let _ = self.hwnd.compare_exchange(0, hwnd, Ordering::SeqCst, Ordering::SeqCst);
        }
    }

    fn handle(&self) -> Option<windows::Win32::Foundation::HWND> {
        let raw = self.hwnd.load(Ordering::SeqCst);
        (raw != 0).then_some(windows::Win32::Foundation::HWND(raw as *mut core::ffi::c_void))
    }

    fn is_minimized(&self) -> bool {
        use windows::Win32::UI::WindowsAndMessaging::IsIconic;
        // SAFETY: the HWND comes from eframe's window, which lives as long as the app; Win32
        // answers `false` for a handle that has gone away.
        self.handle().is_some_and(|hwnd| unsafe { IsIconic(hwnd) }.as_bool())
    }

    /// Visible, not minimized and the foreground window: the person is using it.
    fn in_use(&self) -> bool {
        use windows::Win32::UI::WindowsAndMessaging::GetForegroundWindow;
        // SAFETY: see `is_minimized`; GetForegroundWindow takes no arguments.
        !self.hidden.load(Ordering::SeqCst)
            && !self.is_minimized()
            && self.handle().is_some_and(|hwnd| unsafe { GetForegroundWindow() } == hwnd)
    }

    /// SW_RESTORE for a minimized window, SW_SHOW otherwise (keeps a maximized window maximized).
    fn show_command(&self) -> windows::Win32::UI::WindowsAndMessaging::SHOW_WINDOW_CMD {
        use windows::Win32::UI::WindowsAndMessaging::{SW_RESTORE, SW_SHOW};
        if self.is_minimized() {
            SW_RESTORE
        } else {
            SW_SHOW
        }
    }

    /// Bring the window back and in front. Only from the thread that owns the window (the tray
    /// handlers run there): it is synchronous so the focus call that follows finds it visible.
    fn show(&self) {
        use windows::Win32::UI::WindowsAndMessaging::{SetForegroundWindow, ShowWindow};
        if let Some(hwnd) = self.handle() {
            let cmd = self.show_command();
            // SAFETY: see `is_minimized`.
            unsafe {
                let _ = ShowWindow(hwnd, cmd);
                let _ = SetForegroundWindow(hwnd);
            }
            self.hidden.store(false, Ordering::SeqCst);
        }
    }

    /// Same, from any thread (the request is queued to the window's thread).
    fn show_async(&self) {
        use windows::Win32::UI::WindowsAndMessaging::ShowWindowAsync;
        if let Some(hwnd) = self.handle() {
            let cmd = self.show_command();
            // SAFETY: see `is_minimized`.
            unsafe {
                let _ = ShowWindowAsync(hwnd, cmd);
            }
            self.hidden.store(false, Ordering::SeqCst);
        }
    }

    /// Hide the window (the tray icon stays), from any thread.
    fn hide_async(&self) {
        use windows::Win32::UI::WindowsAndMessaging::{ShowWindowAsync, SW_HIDE};
        if let Some(hwnd) = self.handle() {
            self.hidden.store(true, Ordering::SeqCst);
            // SAFETY: see `is_minimized`.
            unsafe {
                let _ = ShowWindowAsync(hwnd, SW_HIDE);
            }
        }
    }

    /// Ask the window to close (same as the X button), from any thread.
    fn close(&self) {
        use windows::Win32::Foundation::{LPARAM, WPARAM};
        use windows::Win32::UI::WindowsAndMessaging::{PostMessageW, WM_CLOSE};
        if let Some(hwnd) = self.handle() {
            // SAFETY: see `is_minimized`; WM_CLOSE carries no pointers.
            unsafe {
                let _ = PostMessageW(Some(hwnd), WM_CLOSE, WPARAM(0), LPARAM(0));
            }
        }
    }
}

/// How often the watcher looks at the window (the tooltip and the backend every other time).
const TRAY_WATCH_PERIOD: Duration = Duration::from_millis(150);

/// Pause between hiding the window and trimming the working set.
const TRIM_AFTER_HIDE: Duration = Duration::from_secs(2);

/// Ask Windows to move this process's idle pages out of the working set (what Task Manager shows).
/// They come back on demand, so it is done once per hide, never in a loop.
fn trim_memory() {
    use windows::Win32::System::Memory::{SetProcessWorkingSetSizeEx, SETPROCESSWORKINGSETSIZEEX_FLAGS};
    use windows::Win32::System::Threading::GetCurrentProcess;
    // SAFETY: pseudo-handle of the current process (not closed); (MAX, MAX) means "empty it".
    let _ = unsafe {
        SetProcessWorkingSetSizeEx(GetCurrentProcess(), usize::MAX, usize::MAX, SETPROCESSWORKINGSETSIZEEX_FLAGS(0))
    };
}

/// Tray icon plus the flags its handlers set. The icon itself must stay on the
/// main thread (`TrayIcon` is reference counted, not `Send`); the watcher thread
/// updates a tooltip string, hides the window when it is minimized and requests a repaint.
struct Tray {
    icon: tray_icon::TrayIcon,
    pending_tooltip: Arc<Mutex<String>>,
    applied_tooltip: String,
    open: Arc<AtomicBool>,
    quit: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    win: Arc<WindowCtl>,
}

impl Tray {
    fn new(
        ctx: &egui::Context,
        backend: Arc<dyn Backend>,
        hwnd: Option<isize>,
        show_signal: Option<Arc<ShowSignal>>,
    ) -> Option<Tray> {
        use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem};

        let (width, height, rgba) = crate::icon_rgba();
        let icon = tray_icon::Icon::from_rgba(rgba, width as u32, height as u32).ok()?;

        let open_item = MenuItem::with_id("open", "Open VirtuaMouse", true, None);
        let disconnect_item = MenuItem::with_id("disconnect", "Disconnect", true, None);
        let quit_item = MenuItem::with_id("quit", "Quit VirtuaMouse", true, None);
        let menu = Menu::new();
        menu.append_items(&[
            &open_item,
            &disconnect_item,
            &PredefinedMenuItem::separator(),
            &quit_item,
        ])
        .ok()?;

        let icon = tray_icon::TrayIconBuilder::new()
            .with_icon(icon)
            .with_tooltip("VirtuaMouse")
            .with_menu(Box::new(menu))
            .with_menu_on_left_click(false)
            .build()
            .ok()?;

        let open = Arc::new(AtomicBool::new(false));
        let quit = Arc::new(AtomicBool::new(false));
        let stop = Arc::new(AtomicBool::new(false));
        let pending_tooltip = Arc::new(Mutex::new("VirtuaMouse".to_owned()));
        let win = Arc::new(WindowCtl::new(hwnd));

        {
            let ctx = ctx.clone();
            let open = open.clone();
            let win = win.clone();
            tray_icon::TrayIconEvent::set_event_handler(Some(
                move |event: tray_icon::TrayIconEvent| {
                    if let tray_icon::TrayIconEvent::Click {
                        button: tray_icon::MouseButton::Left,
                        button_state: tray_icon::MouseButtonState::Up,
                        ..
                    } = event
                    {
                        win.show();
                        open.store(true, Ordering::SeqCst);
                        ctx.request_repaint();
                    }
                },
            ));
        }
        {
            let ctx = ctx.clone();
            let open = open.clone();
            let quit = quit.clone();
            let win = win.clone();
            let backend = backend.clone();
            MenuEvent::set_event_handler(Some(move |event: MenuEvent| {
                match event.id.as_ref() {
                    "open" => {
                        win.show();
                        open.store(true, Ordering::SeqCst);
                    }
                    "disconnect" => backend.send(Command::Disconnect),
                    "quit" => {
                        quit.store(true, Ordering::SeqCst);
                        win.close();
                    }
                    _ => {}
                }
                ctx.request_repaint();
            }));
        }

        {
            let ctx = ctx.clone();
            let backend = backend.clone();
            let tooltip = pending_tooltip.clone();
            let stop = stop.clone();
            let win = win.clone();
            let open = open.clone();
            let _ = std::thread::Builder::new().name("vm-tray".into()).spawn(move || {
                let mut was_minimized = false;
                // When the window went to the tray, and not yet trimmed: one trim per hide.
                let mut hidden_since: Option<Instant> = None;
                let mut was_hidden = false;
                let mut round = 0u32;
                while !stop.load(Ordering::Relaxed) {
                    std::thread::sleep(TRAY_WATCH_PERIOD);
                    if stop.load(Ordering::Relaxed) {
                        break;
                    }
                    // A second launch of the exe asks this window to come back from the tray.
                    if show_signal.as_ref().is_some_and(|s| s.wait(Duration::ZERO)) {
                        win.show_async();
                        open.store(true, Ordering::SeqCst); // `poll_tray` focuses it
                        ctx.request_repaint();
                    }
                    // The minimize button sends the window to the tray. Only the moment it
                    // becomes minimized counts, so restoring it from the tray is never undone.
                    let minimized = win.is_minimized();
                    if minimized && !was_minimized && !win.hidden.load(Ordering::SeqCst) {
                        win.hide_async();
                    }
                    was_minimized = minimized;

                    // A hidden window needs almost none of the ~90 MB the OpenGL driver and egui
                    // touched while painting: hand them back once, after the hide has settled.
                    let hidden = win.hidden.load(Ordering::SeqCst);
                    if hidden && !was_hidden {
                        hidden_since = Some(Instant::now());
                        ctx.request_repaint(); // one logic pass to drop the tray-hidden textures
                    } else if !hidden {
                        hidden_since = None;
                    }
                    was_hidden = hidden;
                    if hidden_since.is_some_and(|t| t.elapsed() >= TRIM_AFTER_HIDE) {
                        hidden_since = None;
                        trim_memory();
                    }

                    round = round.wrapping_add(1);
                    if !round.is_multiple_of(2) {
                        continue;
                    }
                    let state = backend.snapshot();
                    let text = format!("VirtuaMouse \u{2014} {}", status_text(&state.status));
                    let changed = {
                        let mut tooltip = tooltip.lock().unwrap();
                        if *tooltip == text {
                            false
                        } else {
                            *tooltip = text;
                            true
                        }
                    };
                    if changed {
                        ctx.request_repaint();
                    }
                    if state.pair_request.is_some() && win.hidden.load(Ordering::SeqCst) {
                        win.show_async(); // a pairing request must be seen
                        ctx.request_repaint();
                    }
                }
            });
        }

        Some(Tray {
            icon,
            pending_tooltip,
            applied_tooltip: "VirtuaMouse".to_owned(),
            open,
            quit,
            stop,
            win,
        })
    }
}

impl Drop for Tray {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

fn status_text(status: &LinkStatus) -> String {
    match status {
        LinkStatus::Connected { phone } => format!("Connected - {phone}"),
        LinkStatus::Waiting => "Waiting for phone".to_owned(),
        LinkStatus::PairingRequest => "Pairing request".to_owned(),
        LinkStatus::BluetoothOff => "Bluetooth is off or missing".to_owned(),
        LinkStatus::Error(message) => format!("Error: {message}"),
    }
}

fn window_hwnd(window: &impl raw_window_handle::HasWindowHandle) -> Option<isize> {
    use raw_window_handle::RawWindowHandle;
    match window.window_handle().ok()?.as_raw() {
        RawWindowHandle::Win32(handle) => Some(handle.hwnd.get()),
        _ => None,
    }
}
