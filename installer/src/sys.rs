//! Small Win32 helpers: per-user paths, process control, shortcuts, registry
//! and self-cleanup. Everything is per-user (`HKCU`, `%LOCALAPPDATA%`,
//! `%APPDATA%`), so the installer never needs administrator rights.

use std::ffi::OsStr;
use std::os::windows::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use std::thread::sleep;
use std::time::{Duration, Instant};

use windows::core::{BOOL, GUID, Interface, PCWSTR};
use windows::Win32::Foundation::{CloseHandle, HWND, LPARAM, WPARAM};
use windows::Win32::System::Com::{CoCreateInstance, CoTaskMemFree, IPersistFile, CLSCTX_INPROC_SERVER};
use windows::Win32::System::Diagnostics::ToolHelp::{
    CreateToolhelp32Snapshot, Process32FirstW, Process32NextW, PROCESSENTRY32W, TH32CS_SNAPPROCESS,
};
use windows::Win32::System::Registry::{
    RegCloseKey, RegCreateKeyExW, RegDeleteTreeW, RegDeleteValueW, RegOpenKeyExW, RegQueryValueExW,
    RegSetValueExW, HKEY, HKEY_CURRENT_USER, KEY_READ, KEY_WRITE, REG_OPTION_NON_VOLATILE, REG_SZ,
    REG_VALUE_TYPE,
};
use windows::Win32::Security::{GetTokenInformation, TokenElevation, TOKEN_ELEVATION, TOKEN_QUERY};
use windows::Win32::System::Threading::{
    GetCurrentProcess, OpenProcess, OpenProcessToken, TerminateProcess, PROCESS_TERMINATE,
};
use windows::Win32::UI::Shell::{IShellLinkW, SHGetKnownFolderPath, FOLDERID_Desktop, KF_FLAG_DEFAULT};
use windows::Win32::UI::WindowsAndMessaging::{
    EnumWindows, GetWindowThreadProcessId, PostMessageW, WM_CLOSE,
};

pub const APP_NAME: &str = "VirtuaMouse";
pub const EXE_NAME: &str = "VirtuaMouse.exe";
pub const UNINSTALL_EXE: &str = "uninstall.exe";
/// The Android app, installed next to the exe: the PC serves it to the phone (QR, no internet).
pub const APK_NAME: &str = "VirtuaMouse.apk";
/// Inbound firewall rule for the app's download page (only added when the installer is elevated).
const FIREWALL_RULE: &str = "VirtuaMouse Android app download";
pub const UNINSTALL_KEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Uninstall\VirtuaMouse";
pub const RUN_KEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
pub const RUN_VALUE: &str = APP_NAME;

/// `00021401-0000-0000-C000-000000000046`, the ShellLink coclass.
const CLSID_SHELL_LINK: GUID = GUID::from_u128(0x0002_1401_0000_0000_C000_0000_0000_0046);

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// The embedded app executable (`include_bytes!` of the build-script output).
pub fn payload() -> &'static [u8] {
    include_bytes!(concat!(env!("OUT_DIR"), "/payload.bin"))
}

/// False when the installer was built without `VM_PAYLOAD`.
pub fn has_payload() -> bool {
    env!("VM_HAS_PAYLOAD") == "1"
}

/// The embedded Android APK (empty when the installer was built without `VM_APK_PAYLOAD`).
pub fn apk_payload() -> &'static [u8] {
    include_bytes!(concat!(env!("OUT_DIR"), "/apk.bin"))
}

pub fn has_apk() -> bool {
    env!("VM_HAS_APK") == "1"
}

pub fn version() -> &'static str {
    env!("VM_VERSION")
}

fn wide(value: impl AsRef<OsStr>) -> Vec<u16> {
    value.as_ref().encode_wide().chain(std::iter::once(0)).collect()
}

// ---------------------------------------------------------------------------
// Per-user locations
// ---------------------------------------------------------------------------

fn env_path(name: &str) -> PathBuf {
    std::env::var_os(name).map(PathBuf::from).unwrap_or_default()
}

pub fn local_appdata() -> PathBuf {
    env_path("LOCALAPPDATA")
}

pub fn roaming_appdata() -> PathBuf {
    env_path("APPDATA")
}

/// `%LOCALAPPDATA%\Programs\VirtuaMouse` — per-user, no admin rights.
pub fn install_dir() -> PathBuf {
    local_appdata().join("Programs").join(APP_NAME)
}

/// `%APPDATA%\VirtuaMouse` — pairings, settings and logs.
pub fn settings_dir() -> PathBuf {
    roaming_appdata().join(APP_NAME)
}

pub fn start_menu_lnk() -> PathBuf {
    roaming_appdata()
        .join(r"Microsoft\Windows\Start Menu\Programs")
        .join(format!("{APP_NAME}.lnk"))
}

pub fn desktop_lnk() -> PathBuf {
    desktop_dir().join(format!("{APP_NAME}.lnk"))
}

fn desktop_dir() -> PathBuf {
    let fallback = roaming_appdata().join("Desktop");
    // SAFETY: the GUID is a valid KNOWNFOLDERID and the returned string is freed below.
    unsafe {
        match SHGetKnownFolderPath(&FOLDERID_Desktop, KF_FLAG_DEFAULT, None) {
            Ok(p) => {
                let text = p.to_string().ok();
                CoTaskMemFree(Some(p.0 as *const _));
                text.filter(|s| !s.is_empty())
                    .map(PathBuf::from)
                    .unwrap_or(fallback)
            }
            Err(_) => fallback,
        }
    }
}

// ---------------------------------------------------------------------------
// Process control (the app must not run while its files are replaced)
// ---------------------------------------------------------------------------

fn exe_name_of(entry: &PROCESSENTRY32W) -> String {
    let end = entry
        .szExeFile
        .iter()
        .position(|&c| c == 0)
        .unwrap_or(entry.szExeFile.len());
    String::from_utf16_lossy(&entry.szExeFile[..end])
}

/// PIDs of a running `VirtuaMouse.exe`, excluding this process.
pub fn running_pids() -> Vec<u32> {
    let mut pids = Vec::new();
    let me = std::process::id();
    // SAFETY: a ToolHelp snapshot is a plain handle and every entry is zeroed first.
    unsafe {
        let Ok(snapshot) = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) else {
            return pids;
        };
        let mut entry = PROCESSENTRY32W {
            dwSize: std::mem::size_of::<PROCESSENTRY32W>() as u32,
            ..Default::default()
        };
        if Process32FirstW(snapshot, &mut entry).is_ok() {
            loop {
                if entry.th32ProcessID != me && exe_name_of(&entry).eq_ignore_ascii_case(EXE_NAME) {
                    pids.push(entry.th32ProcessID);
                }
                if Process32NextW(snapshot, &mut entry).is_err() {
                    break;
                }
            }
        }
        let _ = CloseHandle(snapshot);
    }
    pids
}

unsafe extern "system" fn close_windows_of(hwnd: HWND, lparam: LPARAM) -> BOOL {
    // SAFETY: `lparam` is the `Vec<u32>` kept alive by the caller of EnumWindows.
    let targets = unsafe { &*(lparam.0 as *const Vec<u32>) };
    let mut pid = 0u32;
    let _ = unsafe { GetWindowThreadProcessId(hwnd, Some(&mut pid)) };
    if targets.contains(&pid) {
        // A polite WM_CLOSE lets the app save state and release the radio.
        let _ = unsafe { PostMessageW(Some(hwnd), WM_CLOSE, WPARAM(0), LPARAM(0)) };
    }
    BOOL(1)
}

/// Ask any running instance to quit, then force it after `grace`.
pub fn close_running(
    grace: Duration,
    progress: &mut dyn FnMut(&str, f32),
) -> Result<(), String> {
    let mut pids = running_pids();
    if pids.is_empty() {
        return Ok(());
    }

    progress("Asking VirtuaMouse to close…", 0.06);
    // SAFETY: `pids` outlives the synchronous EnumWindows call.
    unsafe {
        let _ = EnumWindows(Some(close_windows_of), LPARAM(&pids as *const Vec<u32> as isize));
    }

    let deadline = Instant::now() + grace;
    while Instant::now() < deadline {
        if running_pids().is_empty() {
            return Ok(());
        }
        sleep(Duration::from_millis(120));
    }

    progress("VirtuaMouse did not close, stopping it…", 0.12);
    pids = running_pids();
    for pid in &pids {
        // SAFETY: the handle is closed right after the call.
        unsafe {
            if let Ok(handle) = OpenProcess(PROCESS_TERMINATE, false, *pid) {
                let _ = TerminateProcess(handle, 1);
                let _ = CloseHandle(handle);
            }
        }
    }

    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline {
        if running_pids().is_empty() {
            return Ok(());
        }
        sleep(Duration::from_millis(100));
    }

    Err("VirtuaMouse is still running. Close it and try again.".to_string())
}

// ---------------------------------------------------------------------------
// Registry
// ---------------------------------------------------------------------------

fn open_key(root: HKEY, path: &str, access: windows::Win32::System::Registry::REG_SAM_FLAGS) -> Option<HKEY> {
    let path_w = wide(path);
    let mut key = HKEY::default();
    // SAFETY: both pointers are valid for the duration of the call.
    let code = unsafe { RegOpenKeyExW(root, PCWSTR(path_w.as_ptr()), None, access, &mut key) };
    code.is_ok().then_some(key)
}

fn create_key(root: HKEY, path: &str) -> Result<HKEY, String> {
    let path_w = wide(path);
    let mut key = HKEY::default();
    // SAFETY: as above; no class string and no security attributes.
    let code = unsafe {
        RegCreateKeyExW(
            root,
            PCWSTR(path_w.as_ptr()),
            None,
            PCWSTR::null(),
            REG_OPTION_NON_VOLATILE,
            KEY_WRITE,
            None,
            &mut key,
            None,
        )
    };
    if code.is_ok() {
        Ok(key)
    } else {
        Err(format!("Could not open HKCU\\{path} (Windows error {code:?})."))
    }
}

fn set_string(key: HKEY, name: &str, value: &str) -> Result<(), String> {
    let name_w = wide(name);
    let value_w = wide(value);
    let bytes = unsafe {
        std::slice::from_raw_parts(value_w.as_ptr() as *const u8, value_w.len() * 2)
    };
    // SAFETY: the buffer holds a NUL-terminated UTF-16 string, as REG_SZ requires.
    let code = unsafe { RegSetValueExW(key, PCWSTR(name_w.as_ptr()), None, REG_SZ, Some(bytes)) };
    if code.is_ok() {
        Ok(())
    } else {
        Err(format!("Could not write the registry value {name} (Windows error {code:?})."))
    }
}

fn set_dword(key: HKEY, name: &str, value: u32) -> Result<(), String> {
    let name_w = wide(name);
    let bytes = value.to_le_bytes();
    // SAFETY: four bytes, REG_DWORD.
    let code = unsafe {
        RegSetValueExW(
            key,
            PCWSTR(name_w.as_ptr()),
            None,
            windows::Win32::System::Registry::REG_DWORD,
            Some(&bytes),
        )
    };
    if code.is_ok() {
        Ok(())
    } else {
        Err(format!("Could not write the registry value {name} (Windows error {code:?})."))
    }
}

/// Read a REG_SZ value; `None` when the key or the value is missing.
pub fn read_string(path: &str, name: &str) -> Option<String> {
    let key = open_key(HKEY_CURRENT_USER, path, KEY_READ)?;
    let name_w = wide(name);
    let mut kind: REG_VALUE_TYPE = REG_SZ;
    let mut len = 0u32;
    // SAFETY: a size query with no data pointer.
    let code = unsafe {
        RegQueryValueExW(key, PCWSTR(name_w.as_ptr()), None, Some(&mut kind), None, Some(&mut len))
    };
    if code.is_err() || len < 2 {
        let _ = unsafe { RegCloseKey(key) };
        return None;
    }
    let mut buffer = vec![0u8; len as usize];
    // SAFETY: the buffer is at least `len` bytes, as requested above.
    let code = unsafe {
        RegQueryValueExW(
            key,
            PCWSTR(name_w.as_ptr()),
            None,
            Some(&mut kind),
            Some(buffer.as_mut_ptr()),
            Some(&mut len),
        )
    };
    let _ = unsafe { RegCloseKey(key) };
    if code.is_err() {
        return None;
    }
    let words: Vec<u16> = buffer
        .chunks_exact(2)
        .map(|pair| u16::from_le_bytes([pair[0], pair[1]]))
        .collect();
    let end = words.iter().position(|&c| c == 0).unwrap_or(words.len());
    String::from_utf16(&words[..end]).ok()
}

pub fn set_run_entry(command: &str) -> Result<(), String> {
    let key = create_key(HKEY_CURRENT_USER, RUN_KEY)?;
    let result = set_string(key, RUN_VALUE, command);
    let _ = unsafe { RegCloseKey(key) };
    result
}

pub fn remove_run_entry() {
    if let Some(key) = open_key(HKEY_CURRENT_USER, RUN_KEY, KEY_WRITE) {
        let name_w = wide(RUN_VALUE);
        // SAFETY: valid key and name.
        let _ = unsafe { RegDeleteValueW(key, PCWSTR(name_w.as_ptr())) };
        let _ = unsafe { RegCloseKey(key) };
    }
}

/// Write the HKCU Apps & features entry.
pub fn register_uninstall(version: &str, dir: &Path, app_exe: &Path, uninstall_exe: &Path) -> Result<(), String> {
    let key = create_key(HKEY_CURRENT_USER, UNINSTALL_KEY)?;
    let size_kb = ((payload().len() + apk_payload().len() + std::fs::metadata(uninstall_exe).map(|m| m.len() as usize).unwrap_or(0))
        / 1024) as u32;
    let result = (|| {
        set_string(key, "DisplayName", APP_NAME)?;
        set_string(key, "DisplayVersion", version)?;
        set_string(key, "Publisher", APP_NAME)?;
        set_string(key, "DisplayIcon", &format!("\"{}\",0", app_exe.display()))?;
        set_string(key, "InstallLocation", &format!("{}\\", dir.display()))?;
        set_string(key, "UninstallString", &format!("\"{}\" --uninstall", uninstall_exe.display()))?;
        set_dword(key, "EstimatedSize", size_kb.max(1))?;
        set_dword(key, "NoModify", 1)?;
        set_dword(key, "NoRepair", 1)?;
        Ok(())
    })();
    let _ = unsafe { RegCloseKey(key) };
    result
}

pub fn remove_uninstall_entry() {
    let path_w = wide(UNINSTALL_KEY);
    // SAFETY: deleting a key tree that may not exist is harmless.
    let _ = unsafe { RegDeleteTreeW(HKEY_CURRENT_USER, PCWSTR(path_w.as_ptr())) };
}

// ---------------------------------------------------------------------------
// Shortcuts (IShellLinkW via COM)
// ---------------------------------------------------------------------------

pub fn init_com() {
    // SAFETY: called once on the main thread; a different apartment model
    // (RPC_E_CHANGED_MODE) is fine for the shell link calls used here.
    let _ = unsafe {
        windows::Win32::System::Com::CoInitializeEx(None, windows::Win32::System::Com::COINIT_APARTMENTTHREADED)
    };
}

/// Create or replace a `.lnk` that starts `target` in `working_dir`.
pub fn create_shortcut(lnk: &Path, target: &Path, working_dir: &Path, description: &str) -> Result<(), String> {
    if let Some(parent) = lnk.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("Could not create {}: {e}", parent.display()))?;
    }

    let target_w = wide(target);
    let work_w = wide(working_dir);
    let icon_w = wide(target);
    let desc_w = wide(description);
    let lnk_w = wide(lnk);

    // SAFETY: standard shell COM objects; every wide buffer outlives its call.
    unsafe {
        let link: IShellLinkW = CoCreateInstance(&CLSID_SHELL_LINK, None::<&windows::core::IUnknown>, CLSCTX_INPROC_SERVER)
            .map_err(|e| format!("Could not create the shortcut object: {e}"))?;

        link.SetPath(PCWSTR(target_w.as_ptr()))
            .map_err(|e| format!("Could not set the shortcut target: {e}"))?;
        let _ = link.SetWorkingDirectory(PCWSTR(work_w.as_ptr()));
        let _ = link.SetDescription(PCWSTR(desc_w.as_ptr()));
        let _ = link.SetIconLocation(PCWSTR(icon_w.as_ptr()), 0);

        let file: IPersistFile = link
            .cast()
            .map_err(|e| format!("Could not save the shortcut: {e}"))?;
        file.Save(PCWSTR(lnk_w.as_ptr()), true)
            .map_err(|e| format!("Could not write {}: {e}", lnk.display()))?;
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Self-cleanup
// ---------------------------------------------------------------------------

/// Delete this executable and `dir` after the process exits: a small cmd script
/// retries until Windows releases the running image, then removes everything.
pub fn schedule_self_delete(exe: &Path, dir: &Path) {
    let script = std::env::temp_dir().join("virtuamouse-uninstall.cmd");
    let body = format!(
        "@echo off\r\n\
         set /a tries=0\r\n\
         ping -n 3 127.0.0.1 >nul\r\n\
         :retry\r\n\
         del /f /q \"{exe}\" >nul 2>&1\r\n\
         if not exist \"{exe}\" goto removed\r\n\
         set /a tries+=1\r\n\
         if %tries% geq 30 goto removed\r\n\
         ping -n 2 127.0.0.1 >nul\r\n\
         goto retry\r\n\
         :removed\r\n\
         rmdir /s /q \"{dir}\" >nul 2>&1\r\n\
         del /f /q \"%~f0\" >nul 2>&1\r\n",
        exe = exe.display(),
        dir = dir.display()
    );
    if std::fs::write(&script, body).is_err() {
        return;
    }

    use std::os::windows::process::CommandExt;
    let _ = std::process::Command::new("cmd.exe")
        .arg("/c")
        .arg(&script)
        .creation_flags(CREATE_NO_WINDOW)
        .spawn();
}

// ---------------------------------------------------------------------------
// Firewall (administrator only)
// ---------------------------------------------------------------------------

/// True when this process runs with administrator rights (elevated token).
pub fn is_elevated() -> bool {
    // SAFETY: the token handle is opened for this process, read once into a correctly sized
    // TOKEN_ELEVATION and closed before returning.
    unsafe {
        let mut token = Default::default();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token).is_err() {
            return false;
        }
        let mut elevation = TOKEN_ELEVATION::default();
        let mut returned = 0u32;
        let ok = GetTokenInformation(
            token,
            TokenElevation,
            Some(std::ptr::addr_of_mut!(elevation).cast()),
            std::mem::size_of::<TOKEN_ELEVATION>() as u32,
            &mut returned,
        )
        .is_ok();
        let _ = CloseHandle(token);
        ok && elevation.TokenIsElevated != 0
    }
}

/// `netsh advfirewall firewall <args>`, hidden. `args` is written exactly as in a console, so
/// names and paths with spaces are quoted by the caller.
fn netsh_firewall(args: &str) -> Result<(), String> {
    use std::os::windows::process::CommandExt;
    let netsh = env_path("SystemRoot").join("System32").join("netsh.exe");
    let out = std::process::Command::new(netsh)
        .raw_arg(format!("advfirewall firewall {args}"))
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .map_err(|e| format!("could not run netsh: {e}"))?;
    if out.status.success() {
        Ok(())
    } else {
        Err(String::from_utf8_lossy(&out.stdout).trim().to_string())
    }
}

/// Allow inbound TCP to `exe` from the local subnet only (the phone fetching the APK).
pub fn add_firewall_rule(exe: &Path) -> Result<(), String> {
    remove_firewall_rule(); // a reinstall must not pile up duplicates
    netsh_firewall(&format!(
        "add rule name=\"{FIREWALL_RULE}\" dir=in action=allow program=\"{}\" protocol=TCP remoteip=LocalSubnet enable=yes",
        exe.display()
    ))
}

/// Remove the rule (a no-op when it does not exist or the process is not elevated).
pub fn remove_firewall_rule() {
    let _ = netsh_firewall(&format!("delete rule name=\"{FIREWALL_RULE}\""));
}

/// A message box for the few failures that happen before the window exists.
pub fn message_box(text: &str) {
    let text_w = wide(text);
    let title_w = wide(format!("{APP_NAME} Setup"));
    // SAFETY: both buffers are NUL-terminated UTF-16 strings.
    unsafe {
        windows::Win32::UI::WindowsAndMessaging::MessageBoxW(
            None,
            PCWSTR(text_w.as_ptr()),
            PCWSTR(title_w.as_ptr()),
            windows::Win32::UI::WindowsAndMessaging::MB_OK
                | windows::Win32::UI::WindowsAndMessaging::MB_ICONERROR,
        );
    }
}

/// Window icon for the setup window, decoded from the app artwork.
pub fn icon_rgba() -> (usize, usize, Vec<u8>) {
    let bytes = include_bytes!("../../assets/icon-256.png");
    let image = image::load_from_memory(bytes)
        .expect("assets/icon-256.png must be a valid PNG")
        .into_rgba8();
    (image.width() as usize, image.height() as usize, image.into_raw())
}
