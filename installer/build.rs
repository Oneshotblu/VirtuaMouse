//! Embeds the app payload and the version string into the setup executable.
//!
//! `VM_PAYLOAD` points at the built `virtuamouse.exe`; `VM_APK_PAYLOAD` (optional) at the signed
//! Android APK that is installed next to it as `VirtuaMouse.apk`; `VM_VERSION` is the
//! `major.minor.build` string from `version.json`. Without them the installer
//! still builds and can run `--dry-run`, but it embeds a "No payload" stub and
//! refuses a real install.

use std::env;
use std::fs;
use std::path::PathBuf;

fn main() {
    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR is always set by cargo"));
    let payload_path = out_dir.join("payload.bin");

    println!("cargo:rerun-if-env-changed=VM_PAYLOAD");
    println!("cargo:rerun-if-env-changed=VM_VERSION");
    println!("cargo:rerun-if-env-changed=VM_APK_PAYLOAD");

    let payload = env::var("VM_PAYLOAD")
        .ok()
        .map(|p| p.trim().to_string())
        .filter(|p| !p.is_empty());

    let mut has_payload = false;
    if let Some(src) = payload {
        println!("cargo:rerun-if-changed={src}");
        match fs::read(&src) {
            Ok(bytes) if bytes.len() > 4096 => {
                fs::write(&payload_path, &bytes).expect("could not write the embedded payload");
                has_payload = true;
                println!("cargo:warning=virtuamouse-setup payload: {src} ({} bytes)", bytes.len());
            }
            Ok(bytes) => println!(
                "cargo:warning=VM_PAYLOAD {src} is only {} bytes; embedding the \"No payload\" stub",
                bytes.len()
            ),
            Err(err) => println!(
                "cargo:warning=could not read VM_PAYLOAD {src}: {err}; embedding the \"No payload\" stub"
            ),
        }
    }
    if !has_payload {
        fs::write(&payload_path, b"No payload").expect("could not write the payload stub");
    }

    // The APK is optional: without it the installer simply does not write VirtuaMouse.apk.
    let mut has_apk = false;
    let apk_path = out_dir.join("apk.bin");
    if let Some(src) = env::var("VM_APK_PAYLOAD").ok().map(|p| p.trim().to_string()).filter(|p| !p.is_empty()) {
        println!("cargo:rerun-if-changed={src}");
        match fs::read(&src) {
            Ok(bytes) if bytes.len() > 4096 => {
                fs::write(&apk_path, &bytes).expect("could not write the embedded APK");
                has_apk = true;
                println!("cargo:warning=virtuamouse-setup APK: {src} ({} bytes)", bytes.len());
            }
            Ok(bytes) => println!("cargo:warning=VM_APK_PAYLOAD {src} is only {} bytes; no APK embedded", bytes.len()),
            Err(err) => println!("cargo:warning=could not read VM_APK_PAYLOAD {src}: {err}; no APK embedded"),
        }
    }
    if !has_apk {
        fs::write(&apk_path, b"").expect("could not write the empty APK payload");
    }

    let version = env::var("VM_VERSION")
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| "0.0.0".to_string());

    println!("cargo:rustc-env=VM_VERSION={version}");
    println!("cargo:rustc-env=VM_HAS_PAYLOAD={}", u8::from(has_payload));
    println!("cargo:rustc-env=VM_HAS_APK={}", u8::from(has_apk));

    #[cfg(target_os = "windows")]
    {
        let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").expect("CARGO_MANIFEST_DIR"));
        let icon = manifest_dir.join("..").join("assets").join("icon.ico");
        let mut res = winresource::WindowsResource::new();
        res.set_icon(&icon.to_string_lossy());
        res.set("FileDescription", "VirtuaMouse Setup");
        res.set("ProductName", "VirtuaMouse");
        res.set("CompanyName", "VirtuaMouse");
        res.set("FileVersion", &version);
        res.set("ProductVersion", &version);
        if let Err(err) = res.compile() {
            println!("cargo:warning=could not embed the exe icon: {err}");
        }
    }
}
