//! The setup window: one page to install, one page to remove.

use std::path::PathBuf;
use std::sync::mpsc::{channel, Receiver};
use std::thread;
use std::time::{Duration, Instant};

use eframe::egui::{self, RichText, Stroke};

use crate::install::{self, Options};
use crate::sys;
use crate::theme::{self, ACCENT, CARD, CARD_BORDER, ERROR, OK, TEXT, TEXT_DIM};

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    Install,
    Uninstall,
}

enum Msg {
    Progress(String, f32),
    Done(PathBuf),
    Failed(String),
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Phase {
    Ready,
    Working,
    Done,
    Failed,
}

struct Notice {
    ok: bool,
    title: String,
    body: String,
}

pub struct SetupApp {
    mode: Mode,
    version: String,
    previous: Option<String>,
    dir: PathBuf,
    settings: PathBuf,

    desktop: bool,
    autostart: bool,
    launch: bool,
    remove_data: bool,

    phase: Phase,
    status: String,
    progress: f32,
    notice: Option<Notice>,
    ask_close: bool,
    rx: Option<Receiver<Msg>>,

    logo: Option<egui::TextureHandle>,
    finished_at: Option<Instant>,
}

impl SetupApp {
    pub fn new(cc: &eframe::CreationContext<'_>, mode: Mode) -> Self {
        theme::apply(&cc.egui_ctx);

        let (width, height, rgba) = sys::icon_rgba();
        let logo = cc.egui_ctx.load_texture(
            "virtuamouse-logo",
            egui::ColorImage::from_rgba_unmultiplied([width, height], &rgba),
            egui::TextureOptions::LINEAR,
        );

        let previous = install::installed_version();
        let version = match (&mode, &previous) {
            (Mode::Uninstall, Some(v)) => v.clone(),
            _ => sys::version().to_string(),
        };

        Self {
            mode,
            version,
            previous,
            dir: sys::install_dir(),
            settings: sys::settings_dir(),
            desktop: true,
            autostart: false,
            launch: true,
            remove_data: false,
            phase: Phase::Ready,
            status: String::new(),
            progress: 0.0,
            notice: None,
            ask_close: false,
            rx: None,
            logo: Some(logo),
            finished_at: None,
        }
    }

    /// Ask before touching a running app, then start the worker.
    fn request_start(&mut self) {
        if sys::running_pids().is_empty() {
            self.start();
        } else {
            self.ask_close = true;
        }
    }

    fn start(&mut self) {
        self.phase = Phase::Working;
        self.progress = 0.0;
        self.status = "Preparing…".to_string();
        self.notice = None;
        self.finished_at = None;

        let (tx, rx) = channel();
        self.rx = Some(rx);

        let uninstall = self.mode == Mode::Uninstall;
        let version = self.version.clone();
        let opts = Options {
            desktop_shortcut: self.desktop,
            start_with_windows: self.autostart,
            launch: self.launch,
        };
        let remove_data = self.remove_data;

        thread::spawn(move || {
            sys::init_com(); // shortcuts are COM objects, and COM is per thread
            let mut report = |message: &str, fraction: f32| {
                let _ = tx.send(Msg::Progress(message.to_string(), fraction));
            };
            let result = if uninstall {
                install::uninstall(remove_data, &mut report)
            } else {
                install::run(&version, &opts, &mut report)
            };
            match result {
                Ok(dir) => {
                    let _ = tx.send(Msg::Done(dir));
                }
                Err(error) => {
                    let _ = tx.send(Msg::Failed(error));
                }
            }
        });
    }

    fn poll_worker(&mut self, ctx: &egui::Context) {
        let Some(rx) = &self.rx else { return };
        let mut finished = false;
        while let Ok(message) = rx.try_recv() {
            match message {
                Msg::Progress(text, fraction) => {
                    self.status = text;
                    self.progress = fraction;
                }
                Msg::Done(_dir) => {
                    // Leave Working first: its close guard would cancel our own Close.
                    self.phase = Phase::Done;
                    self.progress = 1.0;
                    if self.launch {
                        self.close(ctx);
                    } else {
                        self.notice = Some(self.done_notice());
                        self.finished_at = Some(Instant::now());
                    }
                    finished = true;
                }
                Msg::Failed(error) => {
                    let title = if self.mode == Mode::Install {
                        "Installation failed".to_string()
                    } else {
                        "Removal failed".to_string()
                    };
                    self.phase = Phase::Failed;
                    self.notice = Some(Notice {
                        ok: false,
                        title,
                        body: error,
                    });
                    finished = true;
                }
            }
        }
        if finished {
            self.rx = None;
        }
    }

    fn done_notice(&self) -> Notice {
        match self.mode {
            Mode::Install => {
                let mut body = format!("Installed to {}", self.dir.display());
                body.push_str("\nA Start menu shortcut was created");
                if self.desktop {
                    body.push_str(", and one on the desktop");
                }
                body.push_str(".");
                if self.autostart {
                    body.push_str("\nVirtuaMouse will start with Windows.");
                }
                Notice {
                    ok: true,
                    title: format!("VirtuaMouse {} is installed", self.version),
                    body,
                }
            }
            Mode::Uninstall => {
                let body = if self.remove_data {
                    "Files, shortcuts, registry entries, pairings and settings are gone.".to_string()
                } else {
                    "Files, shortcuts and registry entries are gone. Your pairings and settings were kept."
                        .to_string()
                };
                Notice {
                    ok: true,
                    title: "VirtuaMouse was removed".to_string(),
                    body,
                }
            }
        }
    }

    fn close(&self, ctx: &egui::Context) {
        ctx.send_viewport_cmd(egui::ViewportCommand::Close);
    }

    fn header(&self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            if let Some(logo) = &self.logo {
                ui.add(
                    egui::Image::new((logo.id(), egui::vec2(58.0, 58.0)))
                        .corner_radius(12.0),
                );
                ui.add_space(6.0);
            }
            ui.vertical(|ui| {
                let title = match self.mode {
                    Mode::Install => format!("Install VirtuaMouse {}", self.version),
                    Mode::Uninstall => format!("Remove VirtuaMouse {}", self.version),
                };
                ui.label(RichText::new(title).size(21.0).strong().color(TEXT));
                let subtitle = match self.mode {
                    Mode::Install => "Mouse, keyboard and touch for your Android phone.",
                    Mode::Uninstall => "This removes VirtuaMouse from this PC.",
                };
                ui.label(RichText::new(subtitle).size(12.5).color(TEXT_DIM));
            });
        });
    }

    fn install_body(&mut self, ui: &mut egui::Ui) {
        theme::section_label(ui, "INSTALL FOLDER");
        theme::path_field(ui, &self.dir.display().to_string());
        ui.label(
            RichText::new("For this user only — no administrator rights needed.")
                .size(11.5)
                .color(TEXT_DIM),
        );

        if let Some(previous) = &self.previous {
            if previous != &self.version {
                ui.add_space(2.0);
                ui.label(
                    RichText::new(format!(
                        "VirtuaMouse {previous} is already installed and will be replaced."
                    ))
                    .size(11.5)
                    .color(ACCENT),
                );
            }
        }

        ui.add_space(8.0);
        ui.checkbox(&mut self.desktop, "Desktop shortcut");
        ui.checkbox(&mut self.autostart, "Start VirtuaMouse with Windows");
        ui.checkbox(&mut self.launch, "Launch VirtuaMouse when done");
    }

    fn uninstall_body(&mut self, ui: &mut egui::Ui) {
        theme::section_label(ui, "INSTALL FOLDER");
        theme::path_field(ui, &self.dir.display().to_string());

        ui.add_space(8.0);
        ui.checkbox(&mut self.remove_data, "Also remove pairings and settings");
        ui.label(
            RichText::new(format!("{} — pairing keys, settings and logs", self.settings.display()))
                .size(11.5)
                .color(TEXT_DIM),
        );
    }

    fn notice_box(ui: &mut egui::Ui, notice: &Notice) {
        let (color, fill) = if notice.ok {
            (OK, OK.gamma_multiply(0.12))
        } else {
            (ERROR, ERROR.gamma_multiply(0.12))
        };
        egui::Frame::NONE
            .fill(fill)
            .stroke(Stroke::new(1.0, color.gamma_multiply(0.5)))
            .corner_radius(8.0)
            .inner_margin(egui::Margin::symmetric(12, 10))
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.label(RichText::new(&notice.title).size(13.5).strong().color(color));
                ui.label(RichText::new(&notice.body).size(12.0).color(TEXT_DIM));
            });
    }

    fn footer(&mut self, ui: &mut egui::Ui, ctx: &egui::Context) {
        let hint = match self.mode {
            Mode::Install => format!(
                "VirtuaMouse {} · {:.1} MB",
                self.version,
                sys::payload().len() as f32 / (1024.0 * 1024.0)
            ),
            Mode::Uninstall => "Removal takes a second.".to_string(),
        };

        ui.horizontal(|ui| {
            ui.label(RichText::new(hint).size(11.0).color(TEXT_DIM));
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                match self.phase {
                    Phase::Working => {
                        ui.label(RichText::new("Working…").size(12.0).color(TEXT_DIM));
                    }
                    Phase::Done => {
                        if theme::primary(ui, "Close", 104.0).clicked() {
                            self.close(ctx);
                        }
                        if self.mode == Mode::Install && theme::secondary(ui, "Open folder").clicked() {
                            let _ = std::process::Command::new("explorer.exe").arg(&self.dir).spawn();
                        }
                    }
                    _ => {
                        let label = if self.mode == Mode::Install { "Install" } else { "Remove" };
                        if theme::primary(ui, label, 110.0).clicked() {
                            self.request_start();
                        }
                        if theme::secondary(ui, "Cancel").clicked() {
                            self.close(ctx);
                        }
                    }
                }
            });
        });
    }

    fn close_modal(&mut self, ctx: &egui::Context) {
        let answer = egui::Modal::new(egui::Id::unique("virtuamouse-running"))
            .show(ctx, |ui| {
                ui.set_width(390.0);
                ui.label(RichText::new("VirtuaMouse is running").size(15.0).strong().color(TEXT));
                ui.add_space(3.0);
                ui.label(
                    RichText::new(
                        "Setup has to close it before replacing its files. \
                         Anything unsaved in the app is lost.",
                    )
                    .size(12.0)
                    .color(TEXT_DIM),
                );
                ui.add_space(10.0);
                let mut answer: Option<bool> = None;
                ui.horizontal(|ui| {
                    if theme::primary(ui, "Close it and continue", 186.0).clicked() {
                        answer = Some(true);
                    }
                    if theme::secondary(ui, "Cancel").clicked() {
                        answer = Some(false);
                    }
                });
                answer
            });

        if answer.should_close() {
            self.ask_close = false;
        }
        match answer.inner {
            Some(true) => {
                self.ask_close = false;
                self.start();
            }
            Some(false) => self.ask_close = false,
            None => {}
        }
    }
}

impl eframe::App for SetupApp {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        let ctx = ui.ctx().clone();
        self.poll_worker(&ctx);

        if self.phase == Phase::Working {
            ctx.request_repaint_after(Duration::from_millis(60));
            if ctx.input(|i| i.viewport().close_requested()) {
                // Do not let a stray click interrupt a copy half-way through.
                ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
            }
        }

        // Every finished run closes itself; an uninstall's cleanup script also needs the process gone.
        if let Some(finished) = self.finished_at {
            if finished.elapsed() > Duration::from_millis(2500) {
                self.close(&ctx);
            }
            ctx.request_repaint_after(Duration::from_millis(250));
        }

        egui::Panel::bottom("footer")
            .show_separator_line(false)
            .frame(
                egui::Frame::NONE
                    .fill(theme::BG)
                    .inner_margin(egui::Margin::symmetric(24, 16)),
            )
            .show(ui, |ui| self.footer(ui, &ctx));

        egui::CentralPanel::default()
            .frame(
                egui::Frame::NONE
                    .fill(theme::BG)
                    .inner_margin(egui::Margin::symmetric(24, 18)),
            )
            .show(ui, |ui| {
                self.header(ui);
                ui.add_space(14.0);

                egui::Frame::NONE
                    .fill(CARD)
                    .stroke(Stroke::new(1.0, CARD_BORDER))
                    .corner_radius(10.0)
                    .inner_margin(egui::Margin::same(18))
                    .show(ui, |ui| {
                        ui.set_width(ui.available_width());
                        match self.mode {
                            Mode::Install => self.install_body(ui),
                            Mode::Uninstall => self.uninstall_body(ui),
                        }
                    });

                ui.add_space(12.0);
                if self.phase == Phase::Working {
                    theme::progress(ui, self.progress, &self.status);
                    ui.add_space(6.0);
                }
                if let Some(notice) = &self.notice {
                    Self::notice_box(ui, notice);
                }
            });

        if self.ask_close {
            self.close_modal(&ctx);
        }
    }
}
