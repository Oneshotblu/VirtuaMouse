//! What an install and an uninstall actually do on disk.
//!
//! The window calls `run` on a worker thread and forwards the progress lines;
//! `dry_run` is the console-only path used by the tests.

use std::fs;
use std::path::{Path, PathBuf};
use std::time::Duration;

use crate::sys;

pub struct Options {
    pub desktop_shortcut: bool,
    pub start_with_windows: bool,
    pub launch: bool,
}

type Progress<'a> = &'a mut dyn FnMut(&str, f32);

/// Install into `%LOCALAPPDATA%\Programs\VirtuaMouse`, replacing an older copy.
pub fn run(version: &str, opts: &Options, progress: Progress) -> Result<PathBuf, String> {
    if !sys::has_payload() {
        return Err(
            "This installer was built without a payload (No payload).\n\
             Rebuild it with VM_PAYLOAD set to the built VirtuaMouse.exe."
                .to_string(),
        );
    }

    let dir = sys::install_dir();
    progress("Preparing…", 0.03);
    sys::close_running(Duration::from_secs(5), progress)?;

    progress(&format!("Creating {}", dir.display()), 0.18);
    fs::create_dir_all(&dir).map_err(|e| format!("Could not create {}: {e}", dir.display()))?;

    progress("Writing VirtuaMouse.exe…", 0.32);
    let app_exe = dir.join(sys::EXE_NAME);
    fs::write(&app_exe, sys::payload()).map_err(|e| format!("Could not write {}: {e}", app_exe.display()))?;

    if sys::has_apk() {
        progress("Writing VirtuaMouse.apk…", 0.4);
        let apk = dir.join(sys::APK_NAME);
        fs::write(&apk, sys::apk_payload()).map_err(|e| format!("Could not write {}: {e}", apk.display()))?;
    }

    // Only with administrator rights; otherwise Windows asks the person when the app first listens.
    if sys::is_elevated() {
        progress("Allowing the Android app download on the local network…", 0.43);
        if let Err(e) = sys::add_firewall_rule(&app_exe) {
            progress(&format!("Firewall rule skipped: {e}"), 0.43);
        }
    }

    progress("Writing uninstall.exe…", 0.46);
    let uninstall_exe = dir.join(sys::UNINSTALL_EXE);
    let current = std::env::current_exe().map_err(|e| format!("Could not locate this installer: {e}"))?;
    if current != uninstall_exe {
        fs::copy(&current, &uninstall_exe)
            .map_err(|e| format!("Could not write {}: {e}", uninstall_exe.display()))?;
    }

    progress("Creating the Start menu shortcut…", 0.58);
    sys::create_shortcut(&sys::start_menu_lnk(), &app_exe, &dir, sys::APP_NAME)?;

    if opts.desktop_shortcut {
        progress("Creating the desktop shortcut…", 0.68);
        sys::create_shortcut(&sys::desktop_lnk(), &app_exe, &dir, sys::APP_NAME)?;
    } else {
        // A previous install may have left one behind.
        let _ = fs::remove_file(sys::desktop_lnk());
    }

    progress("Setting up startup and Apps & features…", 0.8);
    if opts.start_with_windows {
        sys::set_run_entry(&format!("\"{}\"", app_exe.display()))?;
    } else {
        sys::remove_run_entry();
    }
    sys::register_uninstall(version, &dir, &app_exe, &uninstall_exe)?;

    if opts.launch {
        progress("Starting VirtuaMouse…", 0.92);
        std::process::Command::new(&app_exe).spawn()
            .map_err(|e| format!("Could not start VirtuaMouse: {e}"))?;
    }

    progress("Done.", 1.0);
    Ok(dir)
}

/// Undo `run`: shortcuts, startup entry, Apps & features entry, then the files.
pub fn uninstall(remove_data: bool, progress: Progress) -> Result<PathBuf, String> {
    let dir = sys::install_dir();
    let exe = std::env::current_exe().map_err(|e| format!("Could not locate this uninstaller: {e}"))?;

    progress("Preparing…", 0.05);
    sys::close_running(Duration::from_secs(5), progress)?;

    progress("Removing shortcuts…", 0.25);
    let _ = fs::remove_file(sys::start_menu_lnk());
    let _ = fs::remove_file(sys::desktop_lnk());

    progress("Removing startup and Apps & features entries…", 0.4);
    sys::remove_run_entry();
    sys::remove_uninstall_entry();

    // The files below include VirtuaMouse.apk. The firewall rule needs administrator rights to go.
    sys::remove_firewall_rule();

    progress("Removing files…", 0.6);
    if dir.exists() {
        for entry in fs::read_dir(&dir).map_err(|e| format!("Could not read {}: {e}", dir.display()))? {
            let Ok(entry) = entry else { continue };
            let path = entry.path();
            if path == exe {
                continue; // removed by the cleanup script after this process exits
            }
            if path.is_dir() {
                let _ = fs::remove_dir_all(&path);
            } else {
                let _ = fs::remove_file(&path);
            }
        }
    }

    if remove_data {
        progress("Removing pairings and settings…", 0.75);
        let settings = sys::settings_dir();
        if settings.exists() {
            fs::remove_dir_all(&settings)
                .map_err(|e| format!("Could not remove {}: {e}", settings.display()))?;
        }
    }

    progress("Finishing…", 0.95);
    sys::schedule_self_delete(&exe, &dir);
    progress("Done.", 1.0);
    Ok(dir)
}

/// `--dry-run <dir>`: copy the payload into `<dir>` and say what a real install
/// would do. No registry, no shortcuts, no running app is touched.
pub fn dry_run(target: &Path, opts: &Options) -> Result<(), String> {
    println!("VirtuaMouse {} - installer dry run", sys::version());
    println!("  payload: {} bytes{}", sys::payload().len(),
        if sys::has_payload() { "" } else { " (\"No payload\" stub)" });
    println!("  real install folder would be: {}", sys::install_dir().display());
    println!("  files go to: {}", target.display());

    fs::create_dir_all(target).map_err(|e| format!("Could not create {}: {e}", target.display()))?;

    let app_exe = target.join(sys::EXE_NAME);
    println!("  copy payload -> {}", app_exe.display());
    fs::write(&app_exe, sys::payload()).map_err(|e| format!("Could not write {}: {e}", app_exe.display()))?;

    if sys::has_apk() {
        let apk = target.join(sys::APK_NAME);
        println!("  copy Android app ({} bytes) -> {}", sys::apk_payload().len(), apk.display());
        fs::write(&apk, sys::apk_payload()).map_err(|e| format!("Could not write {}: {e}", apk.display()))?;
    } else {
        println!("  no Android APK embedded (VM_APK_PAYLOAD not set)");
    }
    println!(
        "  firewall rule (inbound TCP, local subnet): {}",
        if sys::is_elevated() { "would be added (running as administrator)" } else { "skipped (not administrator)" }
    );

    let current = std::env::current_exe().map_err(|e| format!("Could not locate this installer: {e}"))?;
    let uninstall_exe = target.join(sys::UNINSTALL_EXE);
    if current != uninstall_exe {
        println!("  copy this installer -> {}", uninstall_exe.display());
        fs::copy(&current, &uninstall_exe).map_err(|e| format!("Could not write {}: {e}", uninstall_exe.display()))?;
    }

    println!("  would create shortcut: {}", sys::start_menu_lnk().display());
    println!(
        "  desktop shortcut: {}",
        if opts.desktop_shortcut { sys::desktop_lnk().display().to_string() } else { "skipped".to_string() }
    );
    println!(
        "  HKCU\\{} : {}",
        sys::RUN_KEY,
        if opts.start_with_windows { format!("{}=...", sys::RUN_VALUE) } else { "no entry".to_string() }
    );
    println!("  HKCU\\{} : DisplayName, DisplayVersion {}, UninstallString", sys::UNINSTALL_KEY, sys::version());
    println!("  launch after install: {}", if opts.launch { "yes" } else { "no" });
    println!("Dry run complete: no registry changes, no shortcuts, VirtuaMouse untouched.");
    Ok(())
}

/// Version recorded by a previous install, for the "will be updated" hint.
pub fn installed_version() -> Option<String> {
    sys::read_string(sys::UNINSTALL_KEY, "DisplayVersion")
}
