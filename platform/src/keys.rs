//! Tasti da tastiera con `SendInput` (TASK-21): nomi → tasti virtuali, premuti nell'ordine dato
//! e rilasciati in ordine inverso.

use std::mem::size_of;

use windows::Win32::UI::Input::KeyboardAndMouse::{
    SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYBD_EVENT_FLAGS,
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, VIRTUAL_KEY,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Key {
    pub vk: u16,
    /// Frecce, Insert, Delete, Home, End, PageUp, PageDown: servono il flag "extended".
    pub ext: bool,
    pub modifier: bool,
}

/// Nome (senza distinguere maiuscole) → tasto. `None` se il nome non e' nell'elenco di TASK-21.
pub(crate) fn parse_key(name: &str) -> Option<Key> {
    let n = name.trim().to_ascii_lowercase();
    let key = |vk: u16, ext: bool, modifier: bool| Some(Key { vk, ext, modifier });
    let plain = |vk: u16| Some(Key { vk, ext: false, modifier: false });
    let b = n.as_bytes();
    if b.len() == 1 && (b[0].is_ascii_lowercase() || b[0].is_ascii_digit()) {
        return plain(u16::from(b[0].to_ascii_uppercase())); // VK 'A'..'Z' e '0'..'9' = ASCII
    }
    if let Some(num) = n.strip_prefix('f').and_then(|d| d.parse::<u16>().ok()) {
        return if (1..=24).contains(&num) { plain(0x6F + num) } else { None };
    }
    match n.as_str() {
        "ctrl" => key(0x11, false, true),
        "shift" => key(0x10, false, true),
        "alt" => key(0x12, false, true),
        "win" => key(0x5B, false, true),
        "enter" => plain(0x0D),
        "esc" => plain(0x1B),
        "tab" => plain(0x09),
        "space" => plain(0x20),
        "backspace" => plain(0x08),
        "delete" => key(0x2E, true, false),
        "insert" => key(0x2D, true, false),
        "home" => key(0x24, true, false),
        "end" => key(0x23, true, false),
        "pageup" => key(0x21, true, false),
        "pagedown" => key(0x22, true, false),
        "up" => key(0x26, true, false),
        "down" => key(0x28, true, false),
        "left" => key(0x25, true, false),
        "right" => key(0x27, true, false),
        "printscreen" => plain(0x2C),
        "capslock" => plain(0x14),
        "volumeup" => plain(0xAF),
        "volumedown" => plain(0xAE),
        "volumemute" => plain(0xAD),
        "mediaplaypause" => plain(0xB3),
        "medianext" => plain(0xB0),
        "mediaprev" => plain(0xB1),
        "mediastop" => plain(0xB2),
        "browserback" => plain(0xA6),
        "browserforward" => plain(0xA7),
        _ => None,
    }
}

/// Controlla una combinazione: solo nomi noti, modificatori prima, al massimo un tasto principale.
pub(crate) fn parse_combo(keys: &[&str]) -> Result<Vec<Key>, String> {
    if keys.is_empty() {
        return Err("No keys configured".into());
    }
    let mut out: Vec<Key> = Vec::with_capacity(keys.len());
    for name in keys {
        let k = parse_key(name).ok_or_else(|| format!("Unknown key \"{name}\""))?;
        if out.last().is_some_and(|l| !l.modifier) {
            return Err("Use modifiers first, then one main key".into());
        }
        out.push(k);
    }
    Ok(out)
}

fn key_input(k: Key, up: bool) -> INPUT {
    let mut flags = KEYBD_EVENT_FLAGS(0);
    if k.ext {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    if up {
        flags |= KEYEVENTF_KEYUP;
    }
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT { wVk: VIRTUAL_KEY(k.vk), wScan: 0, dwFlags: flags, time: 0, dwExtraInfo: 0 },
        },
    }
}

/// Giu' nell'ordine dato, su in ordine inverso.
pub(crate) fn combo_inputs(keys: &[Key]) -> Vec<INPUT> {
    keys.iter()
        .map(|&k| key_input(k, false))
        .chain(keys.iter().rev().map(|&k| key_input(k, true)))
        .collect()
}

/// Un solo `SendInput` per tutta la combinazione: nessun altro input si infila in mezzo.
pub(crate) fn send_combo(keys: &[Key]) -> Result<(), String> {
    let inputs = combo_inputs(keys);
    // SAFETY: `inputs` e' una slice di INPUT validi e `size_of::<INPUT>()` e' la dimensione richiesta.
    let sent = unsafe { SendInput(&inputs, size_of::<INPUT>() as i32) };
    if sent as usize == inputs.len() {
        Ok(())
    } else {
        Err("Windows blocked the keys (is a window running as administrator in front?)".into())
    }
}

/// Controlla solo i nomi (nessun tasto viene premuto): serve a rifiutare una configurazione sbagliata.
pub fn check_key_combo(keys: &[&str]) -> Result<(), String> {
    parse_combo(keys).map(|_| ())
}

/// Preme la combinazione data dai nomi di TASK-21 (modificatori, poi un tasto principale).
pub fn key_combo(keys: &[&str]) -> Result<(), String> {
    send_combo(&parse_combo(keys)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_name_of_the_task_maps() {
        let mut names: Vec<String> = ["Ctrl", "Shift", "Alt", "Win"].map(String::from).to_vec();
        names.extend(('A'..='Z').chain('0'..='9').map(String::from));
        names.extend((1..=24).map(|n| format!("F{n}")));
        names.extend(
            "Enter Esc Tab Space Backspace Delete Insert Home End PageUp PageDown Up Down Left Right \
             PrintScreen CapsLock VolumeUp VolumeDown VolumeMute MediaPlayPause MediaNext MediaPrev \
             MediaStop BrowserBack BrowserForward"
                .split(' ')
                .map(String::from),
        );
        for n in &names {
            assert!(parse_key(n).is_some(), "{n}");
        }
        assert_eq!(names.len(), 4 + 36 + 24 + 26);
        assert!(parse_key("F25").is_none() && parse_key("F0").is_none() && parse_key("").is_none());
        assert!(parse_key("Hyper").is_none() && parse_key("AB").is_none());
        assert_eq!(parse_key("c").unwrap().vk, 0x43);
        assert_eq!(parse_key("F1").unwrap().vk, 0x70);
        assert_eq!(parse_key("F24").unwrap().vk, 0x87);
        assert!(parse_key("Left").unwrap().ext && !parse_key("A").unwrap().ext);
    }

    #[test]
    fn combo_is_validated_and_released_in_reverse() {
        let keys = parse_combo(&["Ctrl", "Shift", "Esc"]).unwrap();
        let inputs = combo_inputs(&keys);
        assert_eq!(inputs.len(), 6);
        let seq: Vec<(u16, bool)> = inputs
            .iter()
            // SAFETY: tutti gli INPUT qui sopra sono di tipo tastiera.
            .map(|i| unsafe { (i.Anonymous.ki.wVk.0, i.Anonymous.ki.dwFlags.0 & KEYEVENTF_KEYUP.0 != 0) })
            .collect();
        assert_eq!(
            seq,
            [(0x11, false), (0x10, false), (0x1B, false), (0x1B, true), (0x10, true), (0x11, true)]
        );
        assert!(parse_combo(&["Win"]).is_ok() && parse_combo(&["A"]).is_ok());
        assert!(parse_combo(&[]).is_err());
        assert!(parse_combo(&["Ctrl", "Nope"]).unwrap_err().contains("Nope"));
        assert!(parse_combo(&["A", "Ctrl"]).is_err() && parse_combo(&["A", "B"]).is_err());
    }
}
