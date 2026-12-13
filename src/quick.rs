//! Quick launch (TASK-21): the 20 buttons configured on this PC and shown in the phone's Touchpad
//! drawer. The phone only ever sends a slot number; what runs is decided here.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::{fs, io};

use serde_json::{json, Value};
use vm_core::protocol::{
    crc32, now_unix, Msg, QlSlot, QL_ICON_CHUNK, QL_KIND_EMPTY, QL_KIND_KEYS, QL_KIND_PROGRAM,
    QL_LABEL_MAX, QL_SLOTS,
};

use crate::backend::{QuickAction, QuickSlot};

pub const SLOTS: usize = QL_SLOTS;

/// What a launch needs from the system. Replaced by fakes in tests so they never start programs.
#[derive(Clone)]
pub struct QuickEnv {
    /// Open a program / file / folder with arguments.
    pub open: Arc<OpenFn>,
    /// 64x64 PNG icon of a program.
    pub icon: Arc<IconFn>,
}

/// Open a program / file / folder with arguments.
pub type OpenFn = dyn Fn(&str, &str) -> Result<(), String> + Send + Sync;
/// 64x64 PNG icon of a program.
pub type IconFn = dyn Fn(&str) -> Option<Vec<u8>> + Send + Sync;

impl QuickEnv {
    pub fn system() -> Self {
        QuickEnv {
            open: Arc::new(vm_platform::shell_open),
            icon: Arc::new(vm_platform::program_icon_png),
        }
    }
}

/// `%APPDATA%\VirtuaMouse\quicklaunch.json` (the temp folder if there is no APPDATA).
pub fn default_path() -> PathBuf {
    std::env::var_os("APPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir)
        .join("VirtuaMouse")
        .join("quicklaunch.json")
}

/// The 20 slots, their revision counter and the icons (kept in memory only).
pub struct QuickStore {
    /// `None` = memory only.
    path: Option<PathBuf>,
    revision: u32,
    /// Always `SLOTS` long.
    slots: Vec<QuickSlot>,
    /// CRC-32 of each slot's icon PNG, 0 = none.
    crcs: Vec<u32>,
    /// Program path an icon extraction was already started for (so it is tried once).
    icon_tried: Vec<Option<String>>,
}

fn cut_label(s: &str) -> String {
    let s = s.trim();
    let mut end = s.len().min(QL_LABEL_MAX);
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    s[..end].to_owned()
}

fn default_label(action: &QuickAction) -> String {
    match action {
        QuickAction::Empty => String::new(),
        QuickAction::Program { path, .. } => Path::new(path.trim())
            .file_stem()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_default(),
        QuickAction::Keys { keys } => keys.join("+"),
    }
}

fn kind_of(action: &QuickAction) -> u8 {
    match action {
        QuickAction::Empty => QL_KIND_EMPTY,
        QuickAction::Program { .. } => QL_KIND_PROGRAM,
        QuickAction::Keys { .. } => QL_KIND_KEYS,
    }
}

impl QuickStore {
    pub fn in_memory() -> Self {
        QuickStore {
            path: None,
            // Starts at the clock so a deleted file never gives a revision below one a phone cached.
            revision: (now_unix() as u32).max(1),
            slots: vec![QuickSlot::default(); SLOTS],
            crcs: vec![0; SLOTS],
            icon_tried: vec![None; SLOTS],
        }
    }

    /// Load `path`. An unreadable file is kept as `.bad` and replaced by empty slots; the note says so.
    pub fn open(path: PathBuf) -> (Self, Option<String>) {
        let mut s = Self::in_memory();
        s.path = Some(path.clone());
        let mut note = None;
        match fs::read(&path) {
            Ok(data) => match parse(&data) {
                Ok((revision, slots)) => {
                    s.revision = revision;
                    s.slots = slots;
                }
                Err(e) => {
                    let mut bad = path.clone().into_os_string();
                    bad.push(".bad");
                    let _ = fs::rename(&path, PathBuf::from(&bad));
                    note = Some(format!(
                        "Quick launch settings were unreadable ({e}) — saved as quicklaunch.json.bad, buttons are empty"
                    ));
                }
            },
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => note = Some(format!("Could not read the quick launch settings: {e}")),
        }
        (s, note)
    }

    pub fn revision(&self) -> u32 {
        self.revision
    }

    pub fn slot(&self, i: usize) -> Option<&QuickSlot> {
        self.slots.get(i)
    }

    /// The slots for the UI (icons included).
    pub fn ui_slots(&self) -> Vec<QuickSlot> {
        self.slots.clone()
    }

    /// Replace slot `idx`: validate, bump the revision, save. `Ok(Some(text))` = saved in memory but
    /// the file could not be written. A slot identical to the current one changes nothing.
    pub fn set(&mut self, idx: usize, mut slot: QuickSlot) -> Result<Option<String>, String> {
        if idx >= SLOTS {
            return Err(format!("No such button: {}", idx + 1));
        }
        match &mut slot.action {
            QuickAction::Empty => {}
            QuickAction::Program { path, args } => {
                *path = path.trim().to_owned();
                *args = args.trim().to_owned();
                if path.is_empty() {
                    return Err("The program path is empty".into());
                }
            }
            QuickAction::Keys { keys } => {
                for k in keys.iter_mut() {
                    *k = k.trim().to_owned();
                }
                let refs: Vec<&str> = keys.iter().map(String::as_str).collect();
                vm_platform::check_key_combo(&refs)?;
            }
        }
        slot.label = if slot.action == QuickAction::Empty {
            String::new()
        } else {
            let label = cut_label(&slot.label);
            if label.is_empty() { cut_label(&default_label(&slot.action)) } else { label }
        };
        let old = &self.slots[idx];
        if old.action == slot.action && old.label == slot.label {
            return Ok(None);
        }
        if old.action == slot.action {
            slot.icon_png = old.icon_png.clone(); // only the label changed: the icon stays
        } else {
            slot.icon_png = None;
            self.crcs[idx] = 0;
            self.icon_tried[idx] = None;
        }
        self.slots[idx] = slot;
        self.revision = self.revision.wrapping_add(1).max(1);
        Ok(self.save().err().map(|e| format!("Could not save the quick launch settings: {e}")))
    }

    /// Swap buttons `a` and `b` with their icons (moving to an empty button is a swap with it): one
    /// revision step, one save. Equal buttons or `a == b` change nothing; the `Ok` text is as in `set`.
    pub fn swap(&mut self, a: usize, b: usize) -> Result<Option<String>, String> {
        if a >= SLOTS || b >= SLOTS {
            return Err(format!("No such button: {}", a.max(b) + 1));
        }
        let (x, y) = (&self.slots[a], &self.slots[b]);
        if a == b || (x.action == y.action && x.label == y.label) {
            return Ok(None);
        }
        self.slots.swap(a, b);
        self.crcs.swap(a, b);
        self.icon_tried.swap(a, b);
        self.revision = self.revision.wrapping_add(1).max(1);
        Ok(self.save().err().map(|e| format!("Could not save the quick launch settings: {e}")))
    }

    /// Program slots that have no icon yet, each handed out once: `(slot, path)`.
    pub fn take_pending_icons(&mut self) -> Vec<(usize, String)> {
        let mut out = Vec::new();
        for (i, s) in self.slots.iter().enumerate() {
            if let QuickAction::Program { path, .. } = &s.action {
                if s.icon_png.is_none() && self.icon_tried[i].as_deref() != Some(path) {
                    self.icon_tried[i] = Some(path.clone());
                    out.push((i, path.clone()));
                }
            }
        }
        out
    }

    /// Store an extracted icon, unless the slot was changed meanwhile. `true` = stored.
    pub fn set_icon(&mut self, idx: usize, path: &str, png: Option<Vec<u8>>) -> bool {
        let same = matches!(self.slots.get(idx).map(|s| &s.action),
            Some(QuickAction::Program { path: p, .. }) if p == path);
        match png {
            Some(png) if same => {
                self.crcs[idx] = crc32(&png);
                self.slots[idx].icon_png = Some(Arc::from(png));
                true
            }
            _ => false,
        }
    }

    /// QL_CONFIG for the current slots.
    pub fn config_msg(&self) -> Msg {
        Msg::QlConfig {
            revision: self.revision,
            slots: self
                .slots
                .iter()
                .zip(&self.crcs)
                .map(|(s, &crc)| QlSlot {
                    kind: kind_of(&s.action),
                    label: s.label.clone(),
                    icon_crc: if s.icon_png.is_some() { crc } else { 0 },
                })
                .collect(),
        }
    }

    /// QL_ICON chunks of slot `slot` (none if it has no icon).
    pub fn icon_msgs(&self, slot: u8) -> Vec<Msg> {
        let i = usize::from(slot);
        let Some(png) = self.slots.get(i).and_then(|s| s.icon_png.as_ref()) else {
            return Vec::new();
        };
        let chunks: Vec<&[u8]> = png.chunks(QL_ICON_CHUNK).collect();
        if chunks.is_empty() || chunks.len() > usize::from(u8::MAX) {
            return Vec::new();
        }
        let total = chunks.len() as u8;
        chunks
            .into_iter()
            .enumerate()
            .map(|(n, data)| Msg::QlIcon {
                slot,
                icon_crc: self.crcs[i],
                chunk: n as u8,
                chunks: total,
                data: data.to_vec(),
            })
            .collect()
    }

    /// Atomic write (temp file, then rename). Memory-only stores succeed without writing.
    fn save(&self) -> io::Result<()> {
        let Some(path) = &self.path else { return Ok(()) };
        let slots: Vec<Value> = self
            .slots
            .iter()
            .map(|s| match &s.action {
                QuickAction::Empty => json!({ "kind": "empty" }),
                QuickAction::Program { path, args } => {
                    json!({ "kind": "program", "label": s.label, "path": path, "args": args })
                }
                QuickAction::Keys { keys } => json!({ "kind": "keys", "label": s.label, "keys": keys }),
            })
            .collect();
        let doc = json!({ "revision": self.revision, "slots": slots });
        let text = serde_json::to_string_pretty(&doc).map_err(io::Error::other)?;
        if let Some(dir) = path.parent() {
            fs::create_dir_all(dir)?;
        }
        let mut tmp = path.clone().into_os_string();
        tmp.push(".tmp");
        let tmp = PathBuf::from(tmp);
        fs::write(&tmp, text)?;
        fs::rename(&tmp, path).inspect_err(|_| {
            let _ = fs::remove_file(&tmp);
        })
    }
}

fn parse(data: &[u8]) -> Result<(u32, Vec<QuickSlot>), String> {
    let v: Value = serde_json::from_slice(data).map_err(|e| e.to_string())?;
    let revision = v["revision"].as_u64().map_or(1, |r| (r as u32).max(1));
    let text = |s: &Value, key: &str| s[key].as_str().unwrap_or_default().to_owned();
    let mut slots: Vec<QuickSlot> = v["slots"]
        .as_array()
        .ok_or("no slot list")?
        .iter()
        .take(SLOTS)
        .map(|s| {
            let action = match s["kind"].as_str() {
                Some("program") if !text(s, "path").is_empty() => {
                    QuickAction::Program { path: text(s, "path"), args: text(s, "args") }
                }
                Some("keys") => {
                    let keys: Vec<String> = s["keys"]
                        .as_array()
                        .map(|a| a.iter().filter_map(|k| k.as_str().map(str::to_owned)).collect())
                        .unwrap_or_default();
                    let refs: Vec<&str> = keys.iter().map(String::as_str).collect();
                    if vm_platform::check_key_combo(&refs).is_ok() {
                        QuickAction::Keys { keys }
                    } else {
                        QuickAction::Empty
                    }
                }
                _ => QuickAction::Empty,
            };
            let label = if action == QuickAction::Empty { String::new() } else { cut_label(&text(s, "label")) };
            QuickSlot { label, action, icon_png: None }
        })
        .collect();
    slots.resize(SLOTS, QuickSlot::default());
    Ok((revision, slots))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("vm-quick-test-{}-{tag}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        dir.join("quicklaunch.json")
    }

    fn program(path: &str, label: &str) -> QuickSlot {
        QuickSlot {
            label: label.into(),
            action: QuickAction::Program { path: path.into(), args: " -x ".into() },
            icon_png: None,
        }
    }

    fn keys(k: &[&str], label: &str) -> QuickSlot {
        QuickSlot {
            label: label.into(),
            action: QuickAction::Keys { keys: k.iter().map(|s| s.to_string()).collect() },
            icon_png: None,
        }
    }

    #[test]
    fn slots_and_revision_survive_a_restart() {
        let path = temp("roundtrip");
        let (mut s, note) = QuickStore::open(path.clone());
        assert!(note.is_none());
        let r0 = s.revision();
        assert_eq!(s.ui_slots().len(), SLOTS);
        assert_eq!(s.set(0, program(r"C:\Tools\notepad.exe", "Notepad")).unwrap(), None);
        assert_eq!(s.set(7, keys(&["Ctrl", "Shift", "Esc"], "")).unwrap(), None);
        assert_eq!(s.revision(), r0 + 2);
        assert!(!path.with_extension("json.tmp").exists(), "temp file renamed away");

        let (back, note) = QuickStore::open(path.clone());
        assert!(note.is_none());
        assert_eq!(back.revision(), r0 + 2);
        assert_eq!(
            back.slot(0).unwrap().action,
            QuickAction::Program { path: r"C:\Tools\notepad.exe".into(), args: "-x".into() }
        );
        assert_eq!(back.slot(7).unwrap().label, "Ctrl+Shift+Esc", "default label for keys");
        assert_eq!(back.slot(1).unwrap().action, QuickAction::Empty);
        let _ = fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn set_validates_and_normalises() {
        let mut s = QuickStore::in_memory();
        let r0 = s.revision();
        assert!(s.set(20, keys(&["A"], "x")).is_err());
        assert!(s.set(0, program("  ", "x")).is_err());
        assert!(s.set(0, keys(&["Ctrl", "Nope"], "x")).unwrap_err().contains("Nope"));
        assert!(s.set(0, keys(&["A", "B"], "x")).is_err());
        assert_eq!(s.revision(), r0, "rejected changes do not count");

        // Label cut to 24 bytes on a character boundary; program default label = file name.
        s.set(0, keys(&["Win", "D"], &"é".repeat(20))).unwrap();
        assert_eq!(s.slot(0).unwrap().label, "é".repeat(12));
        s.set(1, program(r"C:\Apps\My Tool.exe", "")).unwrap();
        assert_eq!(s.slot(1).unwrap().label, "My Tool");
        // Same slot again: nothing changes, no new revision.
        let r = s.revision();
        s.set(1, program(r"C:\Apps\My Tool.exe", "My Tool")).unwrap();
        assert_eq!(s.revision(), r);
        // Clearing empties the label.
        s.set(1, QuickSlot { label: "left over".into(), ..Default::default() }).unwrap();
        assert_eq!(s.slot(1).unwrap(), &QuickSlot::default());
        assert_eq!(s.revision(), r + 1);
    }

    #[test]
    fn swap_moves_buttons_with_their_icons() {
        let path = temp("swap");
        let (mut s, _) = QuickStore::open(path.clone());
        s.set(2, program(r"C:\a\app.exe", "App")).unwrap();
        s.set(3, keys(&["Ctrl", "C"], "Copy")).unwrap();
        let png: Vec<u8> = (0..300u32).map(|i| (i % 7) as u8).collect();
        s.take_pending_icons();
        assert!(s.set_icon(2, r"C:\a\app.exe", Some(png.clone())));
        let r = s.revision();

        // Two full buttons trade places; the icon follows the program and one revision step is used.
        assert_eq!(s.swap(2, 3).unwrap(), None);
        assert_eq!(s.revision(), r + 1);
        assert_eq!(s.slot(3).unwrap().label, "App");
        assert_eq!(s.slot(2).unwrap().label, "Copy");
        assert!(s.slot(2).unwrap().icon_png.is_none() && s.slot(3).unwrap().icon_png.is_some());
        let Msg::QlConfig { slots, .. } = s.config_msg() else { panic!() };
        assert_eq!((slots[2].kind, slots[2].icon_crc), (QL_KIND_KEYS, 0));
        assert_eq!((slots[3].kind, slots[3].icon_crc), (QL_KIND_PROGRAM, crc32(&png)));
        assert!(s.icon_msgs(2).is_empty() && !s.icon_msgs(3).is_empty());
        assert!(s.take_pending_icons().is_empty(), "the icon is not extracted again after a move");

        // Moving to an empty button leaves the old one empty.
        s.swap(3, 10).unwrap();
        assert_eq!(s.slot(3).unwrap(), &QuickSlot::default());
        assert_eq!(s.slot(10).unwrap().label, "App");
        assert_eq!(s.revision(), r + 2);

        // Nothing to do: same button, two empty buttons, out of range.
        assert_eq!(s.swap(10, 10).unwrap(), None);
        assert_eq!(s.swap(0, 1).unwrap(), None);
        assert!(s.swap(0, SLOTS).is_err() && s.swap(SLOTS + 1, 0).is_err());
        assert_eq!(s.revision(), r + 2);

        let (back, _) = QuickStore::open(path.clone());
        assert_eq!(back.revision(), r + 2);
        assert_eq!(back.slot(10).unwrap().label, "App");
        assert_eq!(back.slot(2).unwrap().label, "Copy");
        let _ = fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn removing_a_button_drops_its_icon_and_counts_as_a_change() {
        let mut s = QuickStore::in_memory();
        s.set(5, program(r"C:\a\app.exe", "App")).unwrap();
        s.take_pending_icons();
        assert!(s.set_icon(5, r"C:\a\app.exe", Some(vec![9; 100])));
        let r = s.revision();

        // This is what the edit mode's × sends (SetQuickSlot with an empty button).
        s.set(5, QuickSlot::default()).unwrap();
        assert_eq!(s.slot(5).unwrap(), &QuickSlot::default());
        assert_eq!(s.revision(), r + 1);
        let Msg::QlConfig { slots, .. } = s.config_msg() else { panic!() };
        assert_eq!((slots[5].kind, slots[5].icon_crc, slots[5].label.as_str()), (QL_KIND_EMPTY, 0, ""));
        assert!(s.icon_msgs(5).is_empty());
        // An already empty button: no new revision.
        s.set(5, QuickSlot::default()).unwrap();
        assert_eq!(s.revision(), r + 1);
    }

    #[test]
    fn unreadable_file_is_kept_as_bad() {
        let path = temp("bad");
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(&path, b"{ not json").unwrap();
        let (s, note) = QuickStore::open(path.clone());
        assert!(note.unwrap().contains("unreadable"));
        assert!(path.with_file_name("quicklaunch.json.bad").exists());
        assert!(s.ui_slots().iter().all(|x| x.action == QuickAction::Empty));
        let _ = fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn config_message_and_icon_chunks() {
        let mut s = QuickStore::in_memory();
        s.set(2, program(r"C:\a\app.exe", "App")).unwrap();
        s.set(3, keys(&["Ctrl", "C"], "Copy")).unwrap();
        // Icon extraction is handed out once, and an icon for a stale path is dropped.
        assert_eq!(s.take_pending_icons(), vec![(2, r"C:\a\app.exe".to_string())]);
        assert!(s.take_pending_icons().is_empty());
        let png: Vec<u8> = (0..2000u32).map(|i| (i % 251) as u8).collect();
        assert!(!s.set_icon(2, r"C:\other.exe", Some(png.clone())));
        assert!(!s.set_icon(2, r"C:\a\app.exe", None));
        assert!(s.set_icon(2, r"C:\a\app.exe", Some(png.clone())));

        let Msg::QlConfig { revision, slots } = s.config_msg() else { panic!() };
        assert_eq!(revision, s.revision());
        assert_eq!(slots.len(), SLOTS);
        assert_eq!((slots[2].kind, slots[2].label.as_str(), slots[2].icon_crc), (1, "App", crc32(&png)));
        assert_eq!((slots[3].kind, slots[3].icon_crc), (2, 0));
        assert_eq!((slots[0].kind, slots[0].label.as_str()), (0, ""));

        let chunks = s.icon_msgs(2);
        assert_eq!(chunks.len(), 3, "2000 bytes = 900 + 900 + 200");
        let mut joined = Vec::new();
        for (n, m) in chunks.iter().enumerate() {
            let Msg::QlIcon { slot, icon_crc, chunk, chunks, data } = m else { panic!() };
            assert_eq!((*slot, *icon_crc, usize::from(*chunk), *chunks), (2, crc32(&png), n, 3));
            joined.extend_from_slice(data);
        }
        assert_eq!(joined, png);
        assert!(s.icon_msgs(3).is_empty() && s.icon_msgs(99).is_empty());

        // Changing the action drops the icon; changing only the label keeps it.
        s.set(2, program(r"C:\a\app.exe", "Renamed")).unwrap();
        assert!(s.slot(2).unwrap().icon_png.is_some());
        s.set(2, program(r"C:\b\other.exe", "Renamed")).unwrap();
        assert!(s.slot(2).unwrap().icon_png.is_none());
        assert_eq!(s.take_pending_icons(), vec![(2, r"C:\b\other.exe".to_string())]);
    }
}
