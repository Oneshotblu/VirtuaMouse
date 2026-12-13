//! VirtuaMouse setup — per-user installer and uninstaller.
//!
//! No administrator rights are needed: files live in
//! `%LOCALAPPDATA%\Programs\VirtuaMouse` and every registry write goes to HKCU.

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod app;
mod install;
mod sys;
mod theme;

use std::path::PathBuf;

use app::{Mode, SetupApp};

fn window_icon() -> eframe::egui::IconData {
    let (width, height, rgba) = sys::icon_rgba();
    eframe::egui::IconData {
        width: width as u32,
        height: height as u32,
        rgba,
    }
}

/// `--dry-run <dir>`: the test path, no window, no registry, no shortcuts.
fn dry_run(args: &[String]) -> ! {
    let index = args.iter().position(|a| a == "--dry-run").unwrap_or(0);
    let target = args
        .get(index + 1)
        .filter(|a| !a.starts_with("--"))
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("dry-run"));

    let opts = install::Options {
        desktop_shortcut: true,
        start_with_windows: false,
        launch: false,
    };

    match install::dry_run(&target, &opts) {
        Ok(()) => std::process::exit(0),
        Err(error) => {
            eprintln!("error: {error}");
            std::process::exit(1);
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();

    if args.iter().any(|a| a == "--dry-run") {
        dry_run(&args);
    }

    let mode = if args.iter().any(|a| a == "--uninstall" || a == "/uninstall") {
        Mode::Uninstall
    } else {
        Mode::Install
    };

    sys::init_com();

    let title = match mode {
        Mode::Install => "VirtuaMouse Setup",
        Mode::Uninstall => "VirtuaMouse Uninstall",
    };

    let options = eframe::NativeOptions {
        viewport: eframe::egui::ViewportBuilder::default()
            .with_title(title)
            .with_inner_size([600.0, 540.0])
            .with_min_inner_size([520.0, 470.0])
            .with_icon(window_icon()),
        renderer: eframe::Renderer::Glow,
        ..Default::default()
    };

    if let Err(error) = eframe::run_native(
        title,
        options,
        Box::new(move |cc| Ok(Box::new(SetupApp::new(cc, mode)))),
    ) {
        sys::message_box(&format!("VirtuaMouse Setup could not open its window:\n{error}"));
        std::process::exit(1);
    }
}
