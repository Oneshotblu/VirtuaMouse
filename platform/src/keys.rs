//! Tasti da tastiera con `SendInput` (TASK-21): nomi → tasti virtuali, premuti nell'ordine dato
//! e rilasciati in ordine inverso.

use std::mem::size_of;

use windows::Win32::UI::Input::KeyboardAndMouse::{
    SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYBD_EVENT_FLAGS,
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, VIRTUAL_KEY,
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

/// Tasti virtuali di un KEY: modificatori (bit 1 Ctrl, 2 Shift, 4 Alt, 8 Win) e il tasto
/// principale `vk`, con il flag "extended" per frecce, Home/End, PagSu/PagGiu', Ins/Canc.
pub(crate) fn vk_combo(mods: u8, vk: u8) -> Vec<Key> {
    let mut keys = Vec::with_capacity(5);
    for (bit, mod_vk) in [(1u8, 0x11u16), (2, 0x10), (4, 0x12), (8, 0x5B)] {
        if mods & bit != 0 {
            keys.push(Key { vk: mod_vk, ext: false, modifier: true });
        }
    }
    let ext = matches!(vk, 0x21..=0x28 | 0x2D | 0x2E);
    keys.push(Key { vk: u16::from(vk), ext, modifier: false });
    keys
}

fn unicode_input(unit: u16, up: bool) -> INPUT {
    let mut flags = KEYEVENTF_UNICODE;
    if up {
        flags |= KEYEVENTF_KEYUP;
    }
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: VIRTUAL_KEY(0),
                wScan: unit,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

fn key_pair(k: Key) -> [INPUT; 2] {
    [key_input(k, false), key_input(k, true)]
}

fn unicode_pair(unit: u16) -> [INPUT; 2] {
    [unicode_input(unit, false), unicode_input(unit, true)]
}

/// Un INPUT giu' e uno su per ogni unita' UTF-16 di `text`. `\r\n` e `\n`/`\r` = Enter,
/// `\t` = Tab, gli altri caratteri di controllo si saltano.
pub(crate) fn text_inputs(text: &str) -> Vec<INPUT> {
    let mut out = Vec::with_capacity(text.len() * 2);
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        let vk = match c {
            '\r' => {
                if chars.peek() == Some(&'\n') {
                    chars.next();
                }
                Some(0x0D)
            }
            '\n' => Some(0x0D),
            '\t' => Some(0x09),
            c if (c as u32) < 0x20 || c == '\u{7f}' => None,
            c => {
                let mut buf = [0u16; 2];
                for &unit in c.encode_utf16(&mut buf).iter() {
                    out.extend(unicode_pair(unit));
                }
                continue;
            }
        };
        if let Some(vk) = vk {
            out.extend(key_pair(Key { vk, ext: false, modifier: false }));
        }
    }
    out
}

fn send_all(inputs: &[INPUT]) -> Result<(), String> {
    if inputs.is_empty() {
        return Ok(());
    }
    // SAFETY: `inputs` e' una slice di INPUT validi e `size_of::<INPUT>()` e' la dimensione richiesta.
    let sent = unsafe { SendInput(inputs, size_of::<INPUT>() as i32) };
    if sent as usize == inputs.len() {
        Ok(())
    } else {
        Err("Windows blocked the keys (is a window running as administrator in front?)".into())
    }
}

/// Tutto il testo in un solo `SendInput`: nessun altro input si infila in mezzo.
pub(crate) fn send_text(text: &str) -> Result<(), String> {
    send_all(&text_inputs(text))
}

/// Un solo `SendInput` per tutta la combinazione: nessun altro input si infila in mezzo.
pub(crate) fn send_combo(keys: &[Key]) -> Result<(), String> {
    send_all(&combo_inputs(keys))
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

    fn triples(inputs: &[INPUT]) -> Vec<(u16, u16, u32)> {
        inputs
            .iter()
            // SAFETY: tutti gli INPUT qui sono di tipo tastiera.
            .map(|i| unsafe {
                let ki = i.Anonymous.ki;
                (ki.wVk.0, ki.wScan, ki.dwFlags.0)
            })
            .collect()
    }

    #[test]
    fn text_becomes_unicode_pairs_with_enter_and_tab() {
        let t = triples(&text_inputs("a\r\nb\n\t\u{1}\u{7f}"));
        let uni = KEYEVENTF_UNICODE.0;
        let up = KEYEVENTF_KEYUP.0;
        assert_eq!(
            t,
            [
                (0, 0x61, uni), (0, 0x61, uni | up),          // a
                (0x0D, 0, 0), (0x0D, 0, up),                  // \r\n = un solo Enter
                (0, 0x62, uni), (0, 0x62, uni | up),          // b
                (0x0D, 0, 0), (0x0D, 0, up),                  // \n
                (0x09, 0, 0), (0x09, 0, up),                  // \t
            ]
        );
        // Una coppia surrogata: due unita' UTF-16, ognuna giu' e su.
        let t = triples(&text_inputs("\u{1F600}"));
        assert_eq!(
            t,
            [(0, 0xD83D, uni), (0, 0xD83D, uni | up), (0, 0xDE00, uni), (0, 0xDE00, uni | up)]
        );
    }

    #[test]
    fn vk_combo_holds_modifiers_and_marks_extended_keys() {
        let keys = vk_combo(1 | 2, 0x25);
        let seq: Vec<(u16, bool, bool)> = keys
            .iter()
            .map(|k| (k.vk, k.ext, k.modifier))
            .collect();
        assert_eq!(seq, [(0x11, false, true), (0x10, false, true), (0x25, true, false)]);
        let inputs = combo_inputs(&keys);
        assert_eq!(
            triples(&inputs),
            [
                (0x11, 0, 0), (0x10, 0, 0), (0x25, 0, 0x01), // freccia sinistra: extended
                (0x25, 0, 0x03), (0x10, 0, 0x02), (0x11, 0, 0x02),
            ]
        );
        assert!(!vk_combo(0, 0x41)[0].ext);
        assert_eq!(vk_combo(8, 0x41)[0].vk, 0x5B);
        assert!(vk_combo(0, 0x2E)[0].ext); // Canc
        assert!(vk_combo(0, 0x24)[0].ext); // Home
        assert!(!vk_combo(0, 0x0D)[0].ext); // Enter
    }
}
