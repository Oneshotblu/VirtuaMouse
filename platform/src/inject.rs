//! Iniezione di mouse con `SendInput`.

use std::mem::size_of;
use std::sync::Mutex;
use std::time::Instant;

use windows::Win32::UI::Input::KeyboardAndMouse::{
    SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT, KEYEVENTF_KEYUP,
    MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN,
    MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP,
    MOUSEEVENTF_WHEEL, MOUSEINPUT, MOUSE_EVENT_FLAGS, VK_CONTROL,
};

#[derive(Default)]
struct Held {
    buttons: [bool; 3], // sinistro, destro, centrale
    ctrl: bool,
}

/// Un evento di input come l'ha eseguito l'iniettore (solo per l'iniettore "registratore" dei test).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InjectedEvent {
    Move { dx: i32, dy: i32 },
    Button { button: u8, down: bool },
    Wheel(i32),
    HWheel(i32),
    Zoom(i32),
    ReleaseAll,
    /// Una combinazione di tasti (Quick launch).
    Keys,
    /// Testo digitato (TEXT).
    Text,
    /// Un tasto con modificatori (KEY).
    Key { mods: u8, vk: u8 },
}

/// Inietta movimenti, pulsanti, rotella e zoom. `Send + Sync`: lo stato dei tasti premuti
/// e' protetto da un `Mutex`, tenuto anche durante la chiamata a `SendInput` per mantenere
/// l'ordine degli eventi.
pub struct Injector {
    held: Mutex<Held>,
    dry_run: bool,
    /// `Some` solo per `new_recording`: ogni evento eseguito con l'istante in cui e' arrivato.
    recorded: Option<Mutex<Vec<(Instant, InjectedEvent)>>>,
}

impl Default for Injector {
    fn default() -> Self {
        Self::new()
    }
}

impl Injector {
    pub fn new() -> Self {
        Injector { held: Mutex::new(Held::default()), dry_run: false, recorded: None }
    }

    /// Variante che aggiorna solo lo stato interno senza chiamare `SendInput` (per i test).
    pub fn new_dry_run() -> Self {
        Injector { held: Mutex::new(Held::default()), dry_run: true, recorded: None }
    }

    /// Come `new_dry_run` (non tocca il mouse reale) ma ricorda ogni evento e il suo istante.
    pub fn new_recording() -> Self {
        Injector {
            held: Mutex::new(Held::default()),
            dry_run: true,
            recorded: Some(Mutex::new(Vec::new())),
        }
    }

    /// Eventi registrati finora, in ordine di arrivo (vuoto se non e' un iniettore registratore).
    pub fn recorded(&self) -> Vec<(Instant, InjectedEvent)> {
        self.recorded
            .as_ref()
            .map(|r| r.lock().unwrap_or_else(|p| p.into_inner()).clone())
            .unwrap_or_default()
    }

    fn record(&self, event: InjectedEvent) {
        if let Some(r) = &self.recorded {
            r.lock().unwrap_or_else(|p| p.into_inner()).push((Instant::now(), event));
        }
    }

    /// Pulsanti attualmente premuti: [sinistro, destro, centrale].
    pub fn held_buttons(&self) -> [bool; 3] {
        self.lock().buttons
    }

    /// `true` se Ctrl e' premuto dall'iniettore.
    pub fn ctrl_held(&self) -> bool {
        self.lock().ctrl
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Held> {
        self.held.lock().unwrap_or_else(|p| p.into_inner())
    }

    fn send(&self, inputs: &[INPUT]) {
        if self.dry_run || inputs.is_empty() {
            return;
        }
        // SAFETY: `inputs` e' una slice di INPUT validi e `size_of::<INPUT>()` e' la dimensione
        // richiesta. L'esito (eventi inseriti) viene ignorato: un fallimento (es. UIPI) non e' fatale.
        unsafe {
            SendInput(inputs, size_of::<INPUT>() as i32);
        }
    }

    fn mouse(flags: MOUSE_EVENT_FLAGS, dx: i32, dy: i32, data: i32) -> INPUT {
        INPUT {
            r#type: INPUT_MOUSE,
            Anonymous: INPUT_0 {
                mi: MOUSEINPUT {
                    dx,
                    dy,
                    mouseData: data as u32,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        }
    }

    fn ctrl_key(up: bool) -> INPUT {
        INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: VK_CONTROL,
                    wScan: 0,
                    dwFlags: if up { KEYEVENTF_KEYUP } else { Default::default() },
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        }
    }

    /// Movimento relativo del cursore.
    pub fn move_rel(&self, dx: i32, dy: i32) {
        if dx == 0 && dy == 0 {
            return;
        }
        let _g = self.lock();
        self.record(InjectedEvent::Move { dx, dy });
        self.send(&[Self::mouse(MOUSEEVENTF_MOVE, dx, dy, 0)]);
    }

    /// 0 = sinistro, 1 = destro, 2 = centrale. Ripetere lo stesso stato non fa nulla;
    /// pulsanti sconosciuti sono ignorati.
    pub fn button(&self, button: u8, down: bool) {
        let idx = button as usize;
        if idx >= 3 {
            return;
        }
        let mut g = self.lock();
        if g.buttons[idx] == down {
            return;
        }
        g.buttons[idx] = down;
        self.record(InjectedEvent::Button { button, down });
        let flags = match (idx, down) {
            (0, true) => MOUSEEVENTF_LEFTDOWN,
            (0, false) => MOUSEEVENTF_LEFTUP,
            (1, true) => MOUSEEVENTF_RIGHTDOWN,
            (1, false) => MOUSEEVENTF_RIGHTUP,
            (_, true) => MOUSEEVENTF_MIDDLEDOWN,
            (_, false) => MOUSEEVENTF_MIDDLEUP,
        };
        self.send(&[Self::mouse(flags, 0, 0, 0)]);
    }

    /// Rotella verticale (+ = su; 120 = uno scatto).
    pub fn wheel(&self, delta: i32) {
        if delta == 0 {
            return;
        }
        let _g = self.lock();
        self.record(InjectedEvent::Wheel(delta));
        self.send(&[Self::mouse(MOUSEEVENTF_WHEEL, 0, 0, delta)]);
    }

    /// Rotella orizzontale (+ = destra).
    pub fn hwheel(&self, delta: i32) {
        if delta == 0 {
            return;
        }
        let _g = self.lock();
        self.record(InjectedEvent::HWheel(delta));
        self.send(&[Self::mouse(MOUSEEVENTF_HWHEEL, 0, 0, delta)]);
    }

    /// Zoom: Ctrl premuto, rotella, Ctrl rilasciato (un solo `SendInput`, ordine garantito).
    pub fn zoom(&self, delta: i32) {
        if delta == 0 {
            return;
        }
        let mut g = self.lock();
        g.ctrl = true;
        self.record(InjectedEvent::Zoom(delta));
        self.send(&[
            Self::ctrl_key(false),
            Self::mouse(MOUSEEVENTF_WHEEL, 0, 0, delta),
            Self::ctrl_key(true),
        ]);
        g.ctrl = false;
    }

    /// Combinazione di tasti (nomi di TASK-21): stesso lock degli eventi del mouse, quindi
    /// nell'ordine d'arrivo. Il nome sbagliato e' un errore, non un'azione a meta'.
    pub fn key_combo(&self, keys: &[&str]) -> Result<(), String> {
        let keys = crate::keys::parse_combo(keys)?;
        let _g = self.lock();
        self.record(InjectedEvent::Keys);
        if self.dry_run {
            return Ok(());
        }
        crate::keys::send_combo(&keys)
    }

    /// Testo UTF-8 dal telefono (TEXT): un solo `SendInput`, stesso lock degli eventi del mouse.
    pub fn text(&self, text: &str) {
        let _g = self.lock();
        self.record(InjectedEvent::Text);
        if self.dry_run {
            return;
        }
        let _ = crate::keys::send_text(text);
    }

    /// Un tasto con modificatori dal telefono (KEY): un solo `SendInput`, stesso lock.
    pub fn key(&self, mods: u8, vk: u8) -> Result<(), String> {
        let keys = crate::keys::vk_combo(mods, vk);
        let _g = self.lock();
        self.record(InjectedEvent::Key { mods, vk });
        if self.dry_run {
            return Ok(());
        }
        crate::keys::send_combo(&keys)
    }

    /// Rilascia tutti i pulsanti tenuti premuti (e Ctrl, se rimasto giu').
    pub fn release_all(&self) {
        let mut g = self.lock();
        let mut ev = Vec::new();
        for (i, flags) in
            [MOUSEEVENTF_LEFTUP, MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_MIDDLEUP].into_iter().enumerate()
        {
            if g.buttons[i] {
                ev.push(Self::mouse(flags, 0, 0, 0));
                g.buttons[i] = false;
            }
        }
        if g.ctrl {
            ev.push(Self::ctrl_key(true));
            g.ctrl = false;
        }
        if !ev.is_empty() {
            self.record(InjectedEvent::ReleaseAll);
        }
        self.send(&ev);
    }
}

impl Drop for Injector {
    fn drop(&mut self) {
        // Non lascia mai tasti incastrati se l'iniettore sparisce.
        self.release_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Gli unit test usano solo `new_dry_run`: non toccano il mouse reale.
    #[test]
    fn button_bookkeeping() {
        let inj = Injector::new_dry_run();
        assert_eq!(inj.held_buttons(), [false; 3]);
        inj.button(0, true);
        inj.button(2, true);
        assert_eq!(inj.held_buttons(), [true, false, true]);
        inj.button(0, false);
        assert_eq!(inj.held_buttons(), [false, false, true]);
        inj.button(9, true); // sconosciuto: ignorato
        assert_eq!(inj.held_buttons(), [false, false, true]);
        inj.release_all();
        assert_eq!(inj.held_buttons(), [false; 3]);
        assert!(!inj.ctrl_held());
    }

    #[test]
    fn zoom_and_motion_leave_no_state() {
        let inj = Injector::new_dry_run();
        inj.zoom(120);
        inj.move_rel(5, -5);
        inj.wheel(-120);
        inj.hwheel(120);
        assert!(!inj.ctrl_held());
        assert_eq!(inj.held_buttons(), [false; 3]);
    }

    #[test]
    fn recording_injector_remembers_events_in_order() {
        let inj = Injector::new_recording();
        inj.move_rel(3, 4);
        inj.move_rel(0, 0); // ignorato
        inj.button(0, true);
        inj.button(0, true); // ripetuto: ignorato
        inj.wheel(120);
        inj.release_all();
        inj.release_all(); // niente da rilasciare: ignorato
        let events: Vec<_> = inj.recorded().into_iter().map(|(_, e)| e).collect();
        assert_eq!(
            events,
            vec![
                InjectedEvent::Move { dx: 3, dy: 4 },
                InjectedEvent::Button { button: 0, down: true },
                InjectedEvent::Wheel(120),
                InjectedEvent::ReleaseAll,
            ]
        );
        assert!(Injector::new_dry_run().recorded().is_empty());

        assert!(inj.key_combo(&["Ctrl", "Nope"]).is_err());
        assert!(inj.key_combo(&["Ctrl", "C"]).is_ok());
        assert_eq!(inj.recorded().last().map(|(_, e)| *e), Some(InjectedEvent::Keys));

        inj.text("ciao");
        assert_eq!(inj.recorded().last().map(|(_, e)| *e), Some(InjectedEvent::Text));
        assert!(inj.key(1, 0x43).is_ok());
        assert_eq!(
            inj.recorded().last().map(|(_, e)| *e),
            Some(InjectedEvent::Key { mods: 1, vk: 0x43 })
        );
    }

    #[test]
    fn is_send_sync() {
        fn ss<T: Send + Sync>() {}
        ss::<Injector>();
    }
}
