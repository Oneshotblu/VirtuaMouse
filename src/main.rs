#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod backend;
mod demo;
mod filelog;
mod quick;
mod service;
mod ui;
mod updates;

use std::path::PathBuf;
use std::sync::Arc;

use backend::Backend;
use demo::DemoBackend;
use service::BluetoothBackend;
use ui::VirtuaUi;

/// Named event a second launch raises to bring the running window back from the tray.
const SHOW_EVENT: &str = "Local\\VirtuaMouse.Show";

fn make_backend(screenshot: bool, demo: bool) -> Arc<dyn Backend> {
    if demo {
        Arc::new(DemoBackend::new())
    } else {
        Arc::new(BluetoothBackend::new(screenshot))
    }
}

fn screenshot_arg() -> Option<PathBuf> {
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        if arg == "--screenshot" {
            if let Some(path) = args.next() {
                return Some(PathBuf::from(path));
            }
            return Some(PathBuf::from("screenshot.png"));
        }
        if let Some(path) = arg.strip_prefix("--screenshot=") {
            return Some(PathBuf::from(path));
        }
    }
    None
}

fn demo_arg() -> bool {
    std::env::args().skip(1).any(|arg| arg == "--demo")
}

/// The person's artwork, shared by the window, the tray and the header.
pub(crate) fn icon_rgba() -> (usize, usize, Vec<u8>) {
    let bytes = include_bytes!("../assets/icon-256.png");
    let image = image::load_from_memory(bytes)
        .expect("assets/icon-256.png must be a valid PNG")
        .into_rgba8();
    (image.width() as usize, image.height() as usize, image.into_raw())
}

fn window_icon() -> eframe::egui::IconData {
    let (width, height, rgba) = icon_rgba();
    eframe::egui::IconData {
        width: width as u32,
        height: height as u32,
        rgba,
    }
}

/// Native "already running" notice (the app has no console window to print to).
fn already_running_box() {
    use windows::core::w;
    use windows::Win32::UI::WindowsAndMessaging::{
        MessageBoxW, MB_ICONINFORMATION, MB_OK, MB_SETFOREGROUND,
    };
    // SAFETY: both strings are static NUL-terminated wide strings; no owner window.
    unsafe {
        MessageBoxW(
            None,
            w!("VirtuaMouse is already running."),
            w!("VirtuaMouse"),
            MB_OK | MB_ICONINFORMATION | MB_SETFOREGROUND,
        );
    }
}

fn main() -> eframe::Result<()> {
    // Before any window or thread exists. Windows 11 throttles (EcoQoS, coarse timers) a process
    // whose windows are hidden or minimized, and the phone's input then arrives in bursts.
    vm_platform::disable_process_power_throttling();
    vm_platform::raise_process_priority();

    let screenshot = screenshot_arg();
    let demo = demo_arg();

    // Normal mode only: screenshots and --demo may run next to a real instance.
    let mut show_signal = None;
    let _single = if screenshot.is_none() && !demo {
        match vm_platform::SingleInstance::acquire("Local\\VirtuaMouse.Instance") {
            Some(guard) => {
                show_signal = vm_platform::ShowSignal::create(SHOW_EVENT).map(Arc::new);
                Some(guard)
            }
            None => {
                // The running copy may sit in the tray: ask it to show its window.
                if !vm_platform::ShowSignal::raise(SHOW_EVENT) {
                    already_running_box();
                }
                return Ok(());
            }
        }
    } else {
        None
    };

    let mut viewport = eframe::egui::ViewportBuilder::default()
        .with_title("VirtuaMouse")
        .with_inner_size([1000.0, 700.0])
        .with_min_inner_size([860.0, 600.0])
        .with_icon(window_icon());

    if screenshot.is_some() {
        viewport = viewport.with_active(false);
        #[cfg(target_os = "windows")]
        {
            viewport = viewport.with_window_level(eframe::egui::WindowLevel::AlwaysOnBottom);
        }
    }

    let native_options = eframe::NativeOptions {
        viewport,
        renderer: eframe::Renderer::Glow,
        ..Default::default()
    };

    let with_tray = screenshot.is_none();
    eframe::run_native(
        "VirtuaMouse",
        native_options,
        Box::new(move |cc| {
            let backend = make_backend(screenshot.is_some(), demo);
            Ok(Box::new(VirtuaUi::new(
                cc,
                backend,
                screenshot.clone(),
                with_tray,
                show_signal.clone(),
                demo,
            )))
        }),
    )
}
