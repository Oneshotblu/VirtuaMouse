//! Interface between the UI and the Bluetooth backend.
//!
//! The real RFCOMM backend is [`crate::service::BluetoothBackend`];
//! [`crate::demo::DemoBackend`] stays available with `--demo`.

use std::sync::Arc;

#[derive(Clone, Debug, PartialEq, Default)]
pub enum LinkStatus {
    #[default]
    Waiting,
    PairingRequest,
    Connected { phone: String },
    BluetoothOff,
    Error(String),
}

#[derive(Clone, Debug)]
pub struct PhoneRow {
    pub id: String,
    pub short_id: String,
    pub name: String,
    pub paired_at: String,
    pub last_seen: String,
    pub active: bool,
}

#[derive(Clone, Debug)]
pub struct PairRequest {
    pub phone_name: String,
    pub code: String,
    pub seconds_left: u32,
}

#[derive(Clone, Debug, Default)]
pub struct UiState {
    pub status: LinkStatus,
    pub pc_name: String,
    pub device_id: String,
    pub bt_address: String,
    pub adapter_name: String,
    pub channel: Option<u8>,
    pub qr_uri: String,
    pub qr_seconds_left: u32,
    pub qr_lifetime: u32,
    /// The pairing code is only replaced by the "New code" button: when it expires or is used the
    /// QR is not drawn any more.
    pub qr_status: QrStatus,
    pub connected_phone: Option<String>,
    pub connected_since: Option<String>,
    pub last_activity_ms: Option<u64>,
    pub events_per_sec: f32,
    pub phones: Vec<PhoneRow>,
    pub pair_request: Option<PairRequest>,
    /// (HH:MM:SS, text), newest last. Shared: a snapshot only bumps the refcount.
    pub log: Arc<Vec<(String, String)>>,
    /// Hide the window to the tray after a successful connection.
    pub tray_on_connect: bool,
    /// Folder of the persistent diagnostic log (`virtuamouse.log`).
    pub log_dir: String,
    /// The 20 Quick launch slots shown in the phone's Touchpad drawer (configured here on the PC).
    pub quick_slots: Vec<QuickSlot>,
}

/// What a Quick launch slot does on this PC. The phone only ever sends the slot number.
#[derive(Clone, Debug, Default, PartialEq)]
pub enum QuickAction {
    #[default]
    Empty,
    /// Opened with ShellExecute (exe, .lnk, document or folder) with optional arguments.
    Program { path: String, args: String },
    /// Key names pressed together, modifiers first, e.g. ["Ctrl", "Shift", "Esc"] (names in TASK-21).
    Keys { keys: Vec<String> },
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct QuickSlot {
    pub label: String,
    pub action: QuickAction,
    /// 64×64 PNG of the program icon (filled by the backend; ignored in `SetQuickSlot`).
    pub icon_png: Option<Arc<[u8]>>,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum QrStatus {
    /// `qr_uri` is a valid code.
    #[default]
    Active,
    Expired,
    /// A pairing used it up.
    Used,
}

#[derive(Clone, Debug)]
pub enum Command {
    NewCode,
    SetPcName(String),
    Disconnect,
    Revoke(String),
    AnswerPairing(bool),
    SetTrayOnConnect(bool),
    /// Open the folder of the persistent log in Explorer.
    OpenLogFolder,
    /// Add a line to the Activity log (and the log file).
    Log(String),
    /// Save slot `0..20` (persisted on the PC, then sent to the connected phone).
    SetQuickSlot(usize, QuickSlot),
    /// Swap buttons `a` and `b` (a move when one is empty); persisted, then sent to the phone.
    SwapQuickSlots(usize, usize),
    /// Run slot `0..20` on this PC now (the editor's Test button).
    TestQuickSlot(usize),
}

pub trait Backend: Send + Sync {
    fn snapshot(&self) -> UiState;
    fn send(&self, cmd: Command);
    /// Give the backend a way to wake the window when what it shows changed (no egui here).
    fn watch(&self, _wake: Arc<dyn Fn() + Send + Sync>) {}
    /// Called when the app closes: tell the phone, free the radio, release buttons.
    fn shutdown(&self) {}
}
