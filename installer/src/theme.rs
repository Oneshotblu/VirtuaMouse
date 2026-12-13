//! Dark theme, accent colour and the handful of styled widgets the window uses.

use eframe::egui::{self, Color32, RichText, Stroke};

pub const ACCENT: Color32 = Color32::from_rgb(0x4F, 0x8C, 0xFF);

pub const BG: Color32 = Color32::from_rgb(0x14, 0x17, 0x1D);
pub const CARD: Color32 = Color32::from_rgb(0x1B, 0x20, 0x29);
pub const CARD_BORDER: Color32 = Color32::from_rgb(0x2A, 0x31, 0x3D);
pub const TEXT: Color32 = Color32::from_rgb(0xE7, 0xEB, 0xF2);
pub const TEXT_DIM: Color32 = Color32::from_rgb(0x93, 0x9D, 0xAD);
pub const OK: Color32 = Color32::from_rgb(0x45, 0xC4, 0x83);
pub const ERROR: Color32 = Color32::from_rgb(0xFF, 0x6B, 0x6B);

pub fn apply(ctx: &egui::Context) {
    let mut visuals = egui::Visuals::dark();
    visuals.panel_fill = BG;
    visuals.window_fill = CARD;
    visuals.window_stroke = Stroke::new(1.0, CARD_BORDER);
    visuals.extreme_bg_color = Color32::from_rgb(0x0F, 0x12, 0x17);
    visuals.override_text_color = Some(TEXT);
    visuals.selection.bg_fill = ACCENT.gamma_multiply(0.45);
    visuals.hyperlink_color = ACCENT;

    let widgets = &mut visuals.widgets;
    widgets.noninteractive.bg_fill = CARD;
    widgets.noninteractive.weak_bg_fill = CARD;
    widgets.noninteractive.bg_stroke = Stroke::new(1.0, CARD_BORDER);
    widgets.inactive.bg_fill = Color32::from_rgb(0x23, 0x2A, 0x35);
    widgets.inactive.weak_bg_fill = Color32::from_rgb(0x23, 0x2A, 0x35);
    widgets.inactive.bg_stroke = Stroke::new(1.0, CARD_BORDER);
    widgets.hovered.bg_fill = Color32::from_rgb(0x2C, 0x35, 0x43);
    widgets.hovered.weak_bg_fill = Color32::from_rgb(0x2C, 0x35, 0x43);
    widgets.hovered.bg_stroke = Stroke::new(1.0, ACCENT.gamma_multiply(0.7));
    widgets.active.bg_fill = ACCENT.gamma_multiply(0.55);
    widgets.active.weak_bg_fill = ACCENT.gamma_multiply(0.55);
    widgets.active.bg_stroke = Stroke::new(1.0, ACCENT);

    ctx.set_visuals_of(egui::Theme::Dark, visuals);
    ctx.set_theme(egui::ThemePreference::Dark);
    ctx.all_styles_mut(|style| {
        style.spacing.item_spacing = egui::vec2(10.0, 10.0);
        style.spacing.button_padding = egui::vec2(14.0, 7.0);
    });
}

/// The one blue call-to-action button.
pub fn primary(ui: &mut egui::Ui, label: &str, width: f32) -> egui::Response {
    ui.add(
        egui::Button::new(RichText::new(label).color(Color32::WHITE).strong())
            .fill(ACCENT)
            .corner_radius(8.0)
            .min_size(egui::vec2(width, 34.0)),
    )
}

pub fn secondary(ui: &mut egui::Ui, label: &str) -> egui::Response {
    ui.add(
        egui::Button::new(RichText::new(label).color(TEXT))
            .fill(Color32::TRANSPARENT)
            .stroke(Stroke::new(1.0, CARD_BORDER))
            .corner_radius(8.0)
            .min_size(egui::vec2(96.0, 34.0)),
    )
}

pub fn section_label(ui: &mut egui::Ui, text: &str) {
    ui.label(RichText::new(text).size(11.5).color(TEXT_DIM).strong());
}

pub fn path_field(ui: &mut egui::Ui, text: &str) {
    egui::Frame::NONE
        .fill(Color32::from_rgb(0x0F, 0x12, 0x17))
        .stroke(Stroke::new(1.0, CARD_BORDER))
        .corner_radius(6.0)
        .inner_margin(egui::Margin::symmetric(10, 8))
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.add(
                egui::Label::new(
                    RichText::new(text)
                        .monospace()
                        .size(12.5)
                        .color(TEXT_DIM),
                )
                .truncate(),
            );
        });
}

/// Progress line shown while an installation step is running.
pub fn progress(ui: &mut egui::Ui, fraction: f32, status: &str) {
    ui.add(
        egui::ProgressBar::new(fraction.clamp(0.0, 1.0))
            .animate(true)
            .desired_width(ui.available_width())
            .corner_radius(4.0)
            .fill(ACCENT),
    );
    ui.label(RichText::new(status).size(12.5).color(TEXT_DIM));
}
