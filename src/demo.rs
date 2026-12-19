//! In-memory demo backend so the UI can be developed and screenshotted
//! without a Bluetooth radio.

use std::env;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::backend::{
    Backend, Command, LinkStatus, PhoneRow, QuickAction, QuickSlot, UiState,
};

const QR_LIFETIME: u32 = 300;
const BT_ADDRESS: &str = "00:11:22:33:44:55";
const MAX_LOG: usize = 50;

pub struct DemoBackend {
    inner: Arc<Mutex<Demo>>,
}

struct Demo {
    state: UiState,
    token: [u8; 16],
    qr_expires_at: Instant,
    last_activity: Instant,
}

impl DemoBackend {
    pub fn new() -> Self {
        let pc_name = env::var("COMPUTERNAME")
            .ok()
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| "Windows PC".to_owned());
        let device_id = uuid_v4();

        let mut state = UiState {
            status: LinkStatus::Waiting,
            pc_name,
            device_id,
            bt_address: BT_ADDRESS.to_owned(),
            adapter_name: "Bluetooth adapter".to_owned(),
            channel: Some(4),
            qr_lifetime: QR_LIFETIME,
            quick_slots: demo_slots(),
            ..Default::default()
        };

        let token = random_bytes::<16>();
        state.qr_uri = make_uri(&state, &token, unix_now() + QR_LIFETIME as u64);
        state.qr_seconds_left = QR_LIFETIME;

        log(&mut state, "VirtuaMouse started");
        log(&mut state, "Waiting for a phone over Bluetooth");

        Self {
            inner: Arc::new(Mutex::new(Demo {
                state,
                token,
                qr_expires_at: Instant::now() + Duration::from_secs(QR_LIFETIME as u64),
                last_activity: Instant::now(),
            })),
        }
    }
}

impl Default for DemoBackend {
    fn default() -> Self {
        Self::new()
    }
}

impl Backend for DemoBackend {
    fn snapshot(&self) -> UiState {
        let mut demo = self.inner.lock().unwrap();
        let now = Instant::now();

        if now >= demo.qr_expires_at {
            let token = random_bytes::<16>();
            demo.token = token;
            demo.qr_expires_at = now + Duration::from_secs(QR_LIFETIME as u64);
            demo.state.qr_uri = make_uri(
                &demo.state,
                &token,
                unix_now() + QR_LIFETIME as u64,
            );
            log(&mut demo.state, "Pairing code expired - new code generated");
        }

        let remaining = demo.qr_expires_at.saturating_duration_since(now);
        demo.state.qr_seconds_left = remaining.as_secs().min(u32::MAX as u64) as u32;

        if demo.state.connected_phone.is_some() {
            demo.state.last_activity_ms =
                Some(now.duration_since(demo.last_activity).as_millis() as u64);
        } else {
            demo.state.last_activity_ms = None;
        }

        demo.state.clone()
    }

    fn send(&self, cmd: Command) {
        let mut demo = self.inner.lock().unwrap();
        match cmd {
            Command::NewCode => {
                new_code(&mut demo);
                log(&mut demo.state, "New pairing code generated");
            }
            Command::SetPcName(name) => {
                let name = name.trim();
                if !name.is_empty() && name != demo.state.pc_name {
                    demo.state.pc_name = name.to_owned();
                    new_code(&mut demo);
                    log(
                        &mut demo.state,
                        &format!("PC name changed to \"{}\"", name),
                    );
                }
            }
            Command::Disconnect => {
                if demo.state.connected_phone.take().is_some() {
                    demo.state.connected_since = None;
                    demo.state.last_activity_ms = None;
                    demo.state.events_per_sec = 0.0;
                    demo.state.status = LinkStatus::Waiting;
                    log(&mut demo.state, "Phone disconnected by user");
                }
            }
            Command::Revoke(id) => {
                if let Some(pos) = demo.state.phones.iter().position(|p| p.id == id) {
                    let phone = demo.state.phones.remove(pos);
                    if demo.state.connected_phone.as_deref() == Some(phone.id.as_str()) {
                        demo.state.connected_phone = None;
                        demo.state.connected_since = None;
                        demo.state.last_activity_ms = None;
                        demo.state.events_per_sec = 0.0;
                        demo.state.status = LinkStatus::Waiting;
                    }
                    log(&mut demo.state, &format!("Revoked {}", phone.name));
                }
            }
            Command::SetTrayOnConnect(on) => demo.state.tray_on_connect = on,
            Command::Log(text) => log(&mut demo.state, &text),
            Command::OpenLogFolder => log(&mut demo.state, "Demo mode: there is no log file"),
            Command::SetQuickSlot(index, mut slot) => {
                let mut log_line = None;
                if let Some(target) = demo.state.quick_slots.get_mut(index) {
                    if slot.label.trim().is_empty() {
                        slot.label = quick_default_label(&slot.action);
                    }
                    slot.label = cut_label(&slot.label);
                    // The icon belongs to the backend; the editor never sends one.
                    slot.icon_png = None;
                    *target = slot;
                    log_line = Some(format!("Quick launch {} saved", index + 1));
                }
                if let Some(line) = log_line {
                    log(&mut demo.state, &line);
                }
            }
            Command::SwapQuickSlots(a, b) => {
                if a != b && a < demo.state.quick_slots.len() && b < demo.state.quick_slots.len() {
                    demo.state.quick_slots.swap(a, b);
                    log(&mut demo.state, &format!("Quick launch: buttons {} and {} swapped", a + 1, b + 1));
                }
            }
            Command::TestQuickSlot(index) => {
                let text = match demo.state.quick_slots.get(index) {
                    Some(slot) if slot.action != QuickAction::Empty => {
                        format!("Quick launch test: {}", slot.label)
                    }
                    _ => "Quick launch test: empty button".to_owned(),
                };
                log(&mut demo.state, &text);
            }
            Command::AnswerPairing(accept) => {
                if let Some(request) = demo.state.pair_request.take() {
                    if accept {
                        let id = uuid_v4();
                        let now = unix_now();
                        demo.state.phones.push(PhoneRow {
                            short_id: short_id(&id),
                            id: id.clone(),
                            name: request.phone_name.clone(),
                            paired_at: date(now),
                            last_seen: "just now".to_owned(),
                            active: true,
                        });
                        demo.state.connected_phone = Some(request.phone_name.clone());
                        demo.state.connected_since = Some(date(now));
                        demo.state.status = LinkStatus::Connected {
                            phone: request.phone_name.clone(),
                        };
                        demo.state.events_per_sec = 0.0;
                        demo.last_activity = Instant::now();
                        log(
                            &mut demo.state,
                            &format!("Paired with {}", request.phone_name),
                        );
                        log(&mut demo.state, "Phone connected");
                        new_code(&mut demo);
                    } else {
                        log(
                            &mut demo.state,
                            &format!("Pairing request from {} rejected", request.phone_name),
                        );
                        demo.state.status = LinkStatus::Waiting;
                    }
                }
            }
        }
    }
}

/// Three sample buttons so `--demo` shows what the phone drawer will look like.
fn demo_slots() -> Vec<QuickSlot> {
    let mut slots = vec![QuickSlot::default(); 20];
    slots[0] = QuickSlot {
        label: "Notepad".to_owned(),
        action: QuickAction::Program {
            path: r"C:\Windows\System32\notepad.exe".to_owned(),
            args: String::new(),
        },
        icon_png: None,
    };
    slots[1] = QuickSlot {
        label: "Copy".to_owned(),
        action: QuickAction::Keys {
            keys: vec!["Ctrl".to_owned(), "C".to_owned()],
        },
        icon_png: None,
    };
    slots[2] = QuickSlot {
        label: "Play/Pause".to_owned(),
        action: QuickAction::Keys {
            keys: vec!["MediaPlayPause".to_owned()],
        },
        icon_png: None,
    };
    for (at, label, keys) in [
        (3, "Show desktop", &["Win", "D"][..]),
        (4, "File Explorer", &["Win", "E"][..]),
        (6, "Task Manager", &["Ctrl", "Shift", "Esc"][..]),
        (7, "Switch app", &["Alt", "Tab"][..]),
        (8, "Screenshot", &["Win", "Shift", "S"][..]),
    ] {
        slots[at] = QuickSlot {
            label: label.to_owned(),
            action: QuickAction::Keys { keys: keys.iter().map(|k| (*k).to_owned()).collect() },
            icon_png: None,
        };
    }
    slots
}

fn quick_default_label(action: &QuickAction) -> String {
    match action {
        QuickAction::Empty => String::new(),
        QuickAction::Program { path, .. } => std::path::Path::new(path.trim())
            .file_stem()
            .map(|stem| stem.to_string_lossy().into_owned())
            .unwrap_or_default(),
        QuickAction::Keys { keys } => keys.join("+"),
    }
}

fn cut_label(text: &str) -> String {
    let text = text.trim();
    let mut end = text.len().min(24);
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    text[..end].to_owned()
}

fn new_code(demo: &mut Demo) {
    let token = random_bytes::<16>();
    demo.token = token;
    demo.qr_expires_at = Instant::now() + Duration::from_secs(QR_LIFETIME as u64);
    demo.state.qr_uri = make_uri(&demo.state, &token, unix_now() + QR_LIFETIME as u64);
    demo.state.qr_seconds_left = QR_LIFETIME;
}

fn log(state: &mut UiState, text: &str) {
    let log = Arc::make_mut(&mut state.log);
    log.push((hhmmss(unix_now()), text.to_owned()));
    if log.len() > MAX_LOG {
        log.remove(0);
    }
}

fn short_id(id: &str) -> String {
    id.chars().take(8).collect()
}

fn make_uri(state: &UiState, token: &[u8; 16], exp: u64) -> String {
    let pk = base64url(&random_bytes::<65>());
    format!(
        "vmouse://pair?v=1&id={}&name={}&bt={}&pk={}&tk={}&exp={}",
        state.device_id,
        percent_encode(&state.pc_name),
        state.bt_address,
        pk,
        base64url(token),
        exp
    )
}

fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for &byte in input.as_bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            out.push(byte as char);
        } else {
            out.push_str(&format!("%{:02X}", byte));
        }
    }
    out
}

fn base64url(data: &[u8]) -> String {
    const ALPHABET: &[u8; 64] =
        b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity((data.len() * 4).div_ceil(3));
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = chunk.get(1).copied().unwrap_or(0) as u32;
        let b2 = chunk.get(2).copied().unwrap_or(0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(ALPHABET[((n >> 18) & 63) as usize] as char);
        out.push(ALPHABET[((n >> 12) & 63) as usize] as char);
        if chunk.len() > 1 {
            out.push(ALPHABET[((n >> 6) & 63) as usize] as char);
        }
        if chunk.len() > 2 {
            out.push(ALPHABET[(n & 63) as usize] as char);
        }
    }
    out
}

fn random_bytes<const N: usize>() -> [u8; N] {
    let mut bytes = [0u8; N];
    rand::fill(&mut bytes);
    bytes
}

fn uuid_v4() -> String {
    let mut b = random_bytes::<16>();
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11], b[12], b[13],
        b[14], b[15]
    )
}

fn unix_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn hhmmss(secs: u64) -> String {
    let s = secs % 86_400;
    format!("{:02}:{:02}:{:02}", s / 3600, (s % 3600) / 60, s % 60)
}

fn date(secs: u64) -> String {
    let days = (secs / 86_400) as i64;
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!("{:04}-{:02}-{:02}", y, m, d)
}
