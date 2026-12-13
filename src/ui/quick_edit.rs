//! Quick launch grid with its edit mode (PC side of the phone's Quick launch drawer).
//!
//! Hold a button (~0.5 s): every button wiggles. Drag one onto another to swap them (onto an empty
//! one to move it), press its x to remove it (after a short Yes/No), then end with "Done", a click
//! outside the grid or Esc. Every change goes straight to the backend, which saves it and sends the
//! new list (with a higher revision) to the connected phone.

use std::time::{Duration, Instant};

use super::*;
use egui::epaint::TextShape;
use egui::emath::Rot2;
use egui::{pos2, vec2, CursorIcon, Id, LayerId, Mesh, Order, Painter, Pos2, Rect, Shape};

const TILE_H: f32 = 66.0;
/// A press this long on a button starts the edit mode ...
const HOLD: Duration = Duration::from_millis(500);
/// ... as long as the pointer moved less than this (points) meanwhile.
const HOLD_SLOP: f32 = 6.0;
/// The Yes/No question goes away by itself after this long.
const CONFIRM_FOR: Duration = Duration::from_secs(4);
/// Wiggle: amplitude in degrees and speed in radians per second.
const WIGGLE_DEG: f32 = 2.5;
const WIGGLE_SPEED: f64 = 24.0;

/// State of the edit mode, kept by the window between frames.
#[derive(Default)]
pub struct QuickEdit {
    active: bool,
    /// Button being dragged and where the pointer holds it (relative to the button's centre).
    drag: Option<(usize, Vec2)>,
    /// Button asked "Remove?" and since when.
    confirm: Option<(usize, Instant)>,
    /// Scroll the card into view once (development screenshot only).
    reveal: bool,
}

impl QuickEdit {
    /// `active` starts with the edit mode already open (development screenshot only).
    pub fn new(active: bool) -> Self {
        Self { active, reveal: active, ..Self::default() }
    }

    pub fn active(&self) -> bool {
        self.active
    }

    pub fn stop(&mut self) {
        *self = Self::default();
    }
}

/// Rotation in radians of button `index` at time `t` (seconds): within +-`WIGGLE_DEG`, and every
/// button has its own phase so they do not move in lockstep.
fn wiggle_angle(t: f64, index: usize) -> f32 {
    (f64::from(WIGGLE_DEG.to_radians()) * (t * WIGGLE_SPEED + index as f64 * 1.7).sin()) as f32
}

/// Button under `pos`; `slack` closes the gaps between buttons.
fn tile_at(rects: &[Rect], pos: Pos2, slack: f32) -> Option<usize> {
    rects.iter().position(|rect| rect.expand(slack).contains(pos))
}

/// Outline of a rounded rectangle, clockwise on screen (rotation needs real points).
fn rounded_rect_points(rect: Rect, radius: f32) -> Vec<Pos2> {
    const STEPS: usize = 5;
    let corners = [
        (pos2(rect.right() - radius, rect.top() + radius), -90.0_f32),
        (pos2(rect.right() - radius, rect.bottom() - radius), 0.0),
        (pos2(rect.left() + radius, rect.bottom() - radius), 90.0),
        (pos2(rect.left() + radius, rect.top() + radius), 180.0),
    ];
    let mut points = Vec::with_capacity(4 * (STEPS + 1));
    for (center, start) in corners {
        for step in 0..=STEPS {
            let a = (start + 90.0 * step as f32 / STEPS as f32).to_radians();
            points.push(center + radius * vec2(a.cos(), a.sin()));
        }
    }
    points
}

struct TileLook {
    hover: bool,
    /// Another button is being dragged over this one.
    target: bool,
    /// The button being dragged: only its place is drawn.
    ghost: bool,
    /// "Remove?" is asked: the Yes/No buttons are drawn by the caller.
    confirm: bool,
    /// Edit mode: x badge instead of the number.
    edit: bool,
    x_hover: bool,
    angle: f32,
    opacity: f32,
}

impl Default for TileLook {
    fn default() -> Self {
        Self {
            hover: false,
            target: false,
            ghost: false,
            confirm: false,
            edit: false,
            x_hover: false,
            angle: 0.0,
            opacity: 1.0,
        }
    }
}

fn draw_tile(painter: &Painter, rect: Rect, index: usize, slot: &QuickSlot, icon: Option<TextureId>, look: &TileLook) {
    let rot = Rot2::from_angle(look.angle);
    let c = rect.center();
    let at = |p: Pos2| c + rot * (p - c);
    let fade = |color: Color32| color.gamma_multiply(look.opacity);
    let text = |painter: &Painter, pos: Pos2, anchor: Align2, s: String, font: FontId, color: Color32| {
        let galley = painter.layout_no_wrap(s, font, fade(color));
        let top_left = at(anchor.anchor_size(pos, galley.size()).min);
        painter.add(TextShape::new(top_left, galley, fade(color)).with_angle(look.angle));
    };

    let lit = Color32::from_rgb(45, 54, 78);
    let (fill, stroke) = if look.confirm {
        (Color32::from_rgb(58, 34, 44), Stroke::new(1.0, RED))
    } else if look.ghost {
        (ROW.gamma_multiply(0.35), Stroke::new(1.0, BORDER))
    } else if look.target {
        (lit, Stroke::new(2.0, ACCENT))
    } else if look.hover {
        (lit, Stroke::new(1.0, ACCENT))
    } else {
        (ROW, Stroke::new(1.0, BORDER))
    };
    let outline = rounded_rect_points(rect.shrink(0.5), 8.0).into_iter().map(at).collect();
    painter.add(Shape::convex_polygon(outline, fade(fill), Stroke::new(stroke.width, fade(stroke.color))));
    if look.ghost {
        return;
    }
    if look.confirm {
        text(painter, pos2(c.x, rect.top() + 16.0), Align2::CENTER_CENTER, "Remove?".into(), FontId::proportional(10.5), TEXT);
        return;
    }
    if slot.action == QuickAction::Empty {
        text(painter, c, Align2::CENTER_CENTER, "Empty".into(), FontId::proportional(10.5), DIM);
        if !look.edit {
            text(painter, rect.left_top() + vec2(5.0, 3.0), Align2::LEFT_TOP, (index + 1).to_string(), FontId::proportional(9.0), DIM);
        }
        return;
    }

    if look.edit {
        let badge = at(rect.left_top() + vec2(10.0, 10.0));
        painter.circle_filled(badge, 7.5, fade(if look.x_hover { RED } else { Color32::from_rgb(78, 86, 110) }));
        for (a, b) in [(vec2(-2.6, -2.6), vec2(2.6, 2.6)), (vec2(-2.6, 2.6), vec2(2.6, -2.6))] {
            painter.line_segment([badge + rot * a, badge + rot * b], Stroke::new(1.4, fade(Color32::WHITE)));
        }
    } else {
        text(painter, rect.left_top() + vec2(5.0, 3.0), Align2::LEFT_TOP, (index + 1).to_string(), FontId::proportional(9.0), DIM);
    }

    let middle = pos2(c.x, rect.top() + 34.0);
    match icon {
        Some(texture) => {
            let mut mesh = Mesh::with_texture(texture);
            let uv = Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0));
            mesh.add_rect_with_uv(Rect::from_center_size(middle, Vec2::splat(26.0)), uv, fade(Color32::WHITE));
            mesh.rotate(rot, c);
            painter.add(Shape::mesh(mesh));
        }
        None => {
            let label = match &slot.action {
                QuickAction::Keys { keys } => cut_chars(&keys.join("+"), 10),
                _ => slot
                    .label
                    .chars()
                    .next()
                    .map(|ch| ch.to_uppercase().to_string())
                    .unwrap_or_else(|| "?".to_owned()),
            };
            text(&painter.with_clip_rect(rect.shrink(4.0)), middle, Align2::CENTER_CENTER, label, FontId::monospace(10.0), TEXT);
        }
    }
    text(painter, pos2(c.x, rect.bottom() - 5.0), Align2::CENTER_BOTTOM, cut_chars(&slot.label, 13), FontId::proportional(9.5), TEXT);
}

pub fn quick_card(
    ui: &mut Ui,
    state: &UiState,
    editor: &mut Option<QuickEditor>,
    icons: &mut Vec<Option<(u64, TextureHandle)>>,
    edit: &mut QuickEdit,
    commands: &mut Vec<Command>,
    ctx: &egui::Context,
) {
    card(ui, "Quick launch", |ui| {
        if std::mem::take(&mut edit.reveal) {
            ui.scroll_to_cursor(Some(Align::TOP));
        }
        ui.add(
            egui::Label::new(
                RichText::new(
                    "These 20 buttons appear on the phone's Touchpad: drag the handle at the top of the touchpad down. The phone only sends the button number; this PC decides what runs. Hold a button to rearrange or remove buttons.",
                )
                .size(10.5)
                .color(DIM),
            )
            .wrap(),
        );
        ui.add_space(10.0);
        let spacing = 6.0;
        let per_row = 5;
        let width = ((ui.available_width() - spacing * (per_row - 1) as f32) / per_row as f32).max(48.0);
        let (pointer, down, released, time) =
            ctx.input(|i| (i.pointer.latest_pos(), i.pointer.any_down(), i.pointer.any_released(), i.time));
        if edit.confirm.is_some_and(|(_, since)| since.elapsed() > CONFIRM_FOR) {
            edit.confirm = None;
        }

        let mut rects: Vec<Rect> = Vec::with_capacity(QL_SLOTS);
        let mut textures: Vec<Option<TextureId>> = Vec::with_capacity(QL_SLOTS);
        for row in 0..QL_SLOTS / per_row {
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = spacing;
                for col in 0..per_row {
                    let index = row * per_row + col;
                    let Some(slot) = state.quick_slots.get(index) else { continue };
                    let icon = slot_texture(ctx, icons, index, slot.icon_png.as_ref());
                    let (_, rect) = ui.allocate_space(Vec2::new(width, TILE_H));
                    // Explicit id: the layout around the grid changes while a press is in progress.
                    let id = ui.make_persistent_id(("ql-tile", index));
                    let resp = ui.interact(rect, id, Sense::click_and_drag());
                    rects.push(rect);
                    textures.push(icon);

                    let filled = slot.action != QuickAction::Empty;
                    let confirming = edit.confirm.is_some_and(|(i, _)| i == index);
                    let source = edit.drag.is_some_and(|(i, _)| i == index);
                    let mut look = TileLook {
                        target: edit.drag.is_some_and(|(s, _)| s != index)
                            && pointer.is_some_and(|p| rect.expand(spacing / 2.0).contains(p)),
                        ..TileLook::default()
                    };

                    if !edit.active {
                        look.hover = resp.hovered();
                        if resp.clicked() {
                            *editor = Some(QuickEditor::from_slot(index, slot));
                        }
                        if filled && resp.is_pointer_button_down_on() {
                            let (held, moved) = ctx.input(|i| {
                                (
                                    i.pointer.press_start_time().map_or(0.0, |start| i.time - start),
                                    i.pointer
                                        .press_origin()
                                        .zip(i.pointer.latest_pos())
                                        .map_or(0.0, |(a, b)| a.distance(b)),
                                )
                            });
                            if moved <= HOLD_SLOP {
                                if held >= HOLD.as_secs_f64() {
                                    edit.active = true;
                                    *editor = None;
                                } else {
                                    ctx.request_repaint_after(Duration::from_secs_f64(HOLD.as_secs_f64() - held));
                                }
                            }
                        }
                    } else {
                        look.edit = true;
                        look.ghost = source;
                        look.confirm = confirming;
                        if filled && !source && !confirming {
                            look.angle = wiggle_angle(time, index);
                        }
                        let mut on_x = false;
                        if filled && !source {
                            let x_rect = Rect::from_center_size(rect.left_top() + vec2(10.0, 10.0), Vec2::splat(22.0));
                            let x = ui.interact(x_rect, ui.make_persistent_id(("ql-x", index)), Sense::click());
                            look.x_hover = x.hovered();
                            if x.clicked() {
                                edit.confirm = Some((index, Instant::now()));
                            }
                            on_x = ctx.input(|i| i.pointer.press_origin()).is_some_and(|p| x_rect.contains(p));
                        }
                        if filled && !confirming && !on_x && resp.drag_started() {
                            let grab = resp.interact_pointer_pos().map_or(Vec2::ZERO, |p| p - rect.center());
                            edit.drag = Some((index, grab));
                            edit.confirm = None;
                        }
                    }

                    draw_tile(ui.painter(), rect, index, slot, icon, &look);

                    if confirming && edit.active {
                        let h = 20.0;
                        let yes = Rect::from_min_size(pos2(rect.left() + 5.0, rect.bottom() - 6.0 - h), vec2((rect.width() - 15.0) / 2.0, h));
                        let no = yes.translate(vec2(yes.width() + 5.0, 0.0));
                        let yes_resp = ui.interact(yes, ui.make_persistent_id(("ql-yes", index)), Sense::click());
                        let no_resp = ui.interact(no, ui.make_persistent_id(("ql-no", index)), Sense::click());
                        let painter = ui.painter();
                        painter.rect_filled(yes, 5, if yes_resp.hovered() { RED } else { RED.gamma_multiply(0.75) });
                        painter.text(yes.center(), Align2::CENTER_CENTER, "Yes", FontId::proportional(10.5), Color32::WHITE);
                        painter.rect_filled(no, 5, if no_resp.hovered() { BORDER } else { CARD });
                        painter.text(no.center(), Align2::CENTER_CENTER, "No", FontId::proportional(10.5), TEXT);
                        if yes_resp.clicked() {
                            commands.push(Command::SetQuickSlot(index, QuickSlot::default()));
                            edit.confirm = None;
                        } else if no_resp.clicked() {
                            edit.confirm = None;
                        }
                    }
                }
            });
            ui.add_space(spacing);
        }

        // Dragging: the button follows the pointer; letting go over another one swaps them.
        if let Some((source, grab)) = edit.drag {
            if let (Some(p), Some(slot)) = (pointer, state.quick_slots.get(source)) {
                let rect = Rect::from_center_size(p - grab, Vec2::new(width, TILE_H) * 1.08);
                let painter = ctx.layer_painter(LayerId::new(Order::Tooltip, Id::unique("ql-drag-tile")));
                let look = TileLook { edit: true, opacity: 0.92, ..TileLook::default() };
                draw_tile(&painter, rect, source, slot, textures.get(source).copied().flatten(), &look);
                ctx.set_cursor_icon(CursorIcon::Grabbing);
            }
            if released || !down {
                if let Some(target) = pointer.filter(|_| released).and_then(|p| tile_at(&rects, p, spacing / 2.0)) {
                    if target != source {
                        commands.push(Command::SwapQuickSlots(source, target));
                    }
                }
                edit.drag = None;
            }
        }

        if !edit.active {
            return;
        }
        ui.add_space(2.0);
        ui.horizontal(|ui| {
            let done_width = 64.0;
            let text_width = (ui.available_width() - done_width - ui.spacing().item_spacing.x).max(60.0);
            ui.allocate_ui(Vec2::new(text_width, 28.0), |ui| {
                ui.add(
                    egui::Label::new(
                        RichText::new("Drag a button onto another to swap them, or press \u{d7} to remove it.")
                            .size(10.5)
                            .color(DIM),
                    )
                    .wrap(),
                );
            });
            let done = ui.add_sized(
                [done_width, 26.0],
                egui::Button::new(RichText::new("Done").strong().color(Color32::WHITE))
                    .fill(ACCENT)
                    .corner_radius(7),
            );
            if done.clicked() {
                edit.stop();
            }
        });

        // Esc steps back (drag, then question, then the mode); a press outside the grid ends it.
        if ctx.input(|i| i.key_pressed(egui::Key::Escape)) {
            if edit.drag.is_some() {
                edit.drag = None;
            } else if edit.confirm.is_some() {
                edit.confirm = None;
            } else {
                edit.stop();
            }
        }
        let grid = rects.first().zip(rects.last()).map(|(a, b)| a.union(*b));
        if ctx.input(|i| i.pointer.primary_pressed()) && pointer.zip(grid).is_some_and(|(p, g)| !g.contains(p)) {
            edit.stop();
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wiggle_stays_within_three_degrees_and_differs_per_button() {
        let limit = 3.0_f32.to_radians();
        let mut seen = [f32::MAX, f32::MIN];
        for step in 0..2000 {
            let t = step as f64 * 0.013;
            for index in 0..QL_SLOTS {
                let a = wiggle_angle(t, index);
                assert!(a.abs() <= limit, "{a}");
                seen = [seen[0].min(a), seen[1].max(a)];
            }
        }
        assert!(seen[0] < -2.0_f32.to_radians() && seen[1] > 2.0_f32.to_radians(), "{seen:?}");
        assert_ne!(wiggle_angle(0.3, 0), wiggle_angle(0.3, 1));
    }

    #[test]
    fn drop_target_is_the_button_under_the_pointer() {
        let rects: Vec<Rect> = (0..3)
            .map(|i| Rect::from_min_size(pos2(i as f32 * 70.0, 0.0), vec2(64.0, 66.0)))
            .collect();
        assert_eq!(tile_at(&rects, pos2(10.0, 10.0), 3.0), Some(0));
        assert_eq!(tile_at(&rects, pos2(100.0, 60.0), 3.0), Some(1));
        assert_eq!(tile_at(&rects, pos2(66.5, 10.0), 3.0), Some(0), "the gap goes to the nearest side");
        assert_eq!(tile_at(&rects, pos2(67.5, 10.0), 3.0), Some(1));
        assert_eq!(tile_at(&rects, pos2(300.0, 10.0), 3.0), None);
    }

    #[test]
    fn outline_stays_inside_the_button() {
        let rect = Rect::from_min_size(pos2(10.0, 20.0), vec2(80.0, 66.0));
        let points = rounded_rect_points(rect, 8.0);
        assert_eq!(points.len(), 24);
        assert!(points.iter().all(|p| rect.expand(0.01).contains(*p)));
        assert!(points.iter().any(|p| (p.x - rect.right()).abs() < 0.01) && points.iter().any(|p| (p.y - rect.top()).abs() < 0.01));
    }
}
