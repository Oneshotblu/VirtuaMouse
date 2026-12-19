//! vm-platform: strato di piattaforma Windows per VirtuaMouse.
//!
//! - Bluetooth classico: server RFCOMM con registrazione SDP ([`RfcommListener`], [`BtStream`])
//! - Iniezione input con `SendInput` ([`Injector`])
//! - Tasti con combinazioni ([`key_combo`]), avvio programmi e icone ([`shell_open`], [`program_icon_png`])
//! - Rete: indirizzi IPv4 locali, QR Wi-Fi e rete Wi-Fi temporanea ([`local_ipv4s`], [`wifi_qr`], [`PcHotspot`])
//! - DPAPI ([`dpapi_protect`], [`dpapi_unprotect`])
//! - Istanza singola ([`SingleInstance`], [`ShowSignal`]) e nome del computer ([`computer_name`])
//!
//! Solo Windows (x64). Ogni blocco `unsafe` ha un commento sul perche' e' sicuro.

mod bluetooth;
mod dpapi;
mod inject;
mod keys;
mod net;
mod shell;
mod sys;

pub use bluetooth::{radio_info, radio_probe, BtStream, RadioInfo, RfcommListener};
pub use dpapi::{dpapi_protect, dpapi_unprotect};
pub use inject::{InjectedEvent, Injector};
pub use keys::{check_key_combo, key_combo};
pub use net::{local_ipv4s, wifi_qr, PcHotspot};
pub use shell::{program_icon_png, shell_open, ICON_SIZE};
pub use sys::{
    computer_name, disable_process_power_throttling, disable_thread_power_throttling,
    minimize_foreground_window, open_folder, raise_process_priority, set_thread_priority_highest,
    ShowSignal, SingleInstance, TimerResolution,
};
