//! Istanza singola e nome del computer.

use std::time::Duration;

use windows::core::{HSTRING, PWSTR};
use windows::Win32::Foundation::{
    CloseHandle, GetLastError, ERROR_ALREADY_EXISTS, HANDLE, WAIT_OBJECT_0,
};
use windows::Win32::System::SystemInformation::{
    GetComputerNameExW, ComputerNameDnsHostname,
};
use windows::Win32::System::Threading::{
    CreateEventW, CreateMutexW, OpenEventW, SetEvent, WaitForSingleObject, EVENT_MODIFY_STATE,
};
use windows::Win32::UI::WindowsAndMessaging::{AllowSetForegroundWindow, ASFW_ANY};

/// Mutex nominato che garantisce una sola istanza dell'app. Si rilascia con `Drop`.
pub struct SingleInstance {
    handle: usize, // HANDLE salvato come intero: l'oggetto resta Send + Sync
}

impl SingleInstance {
    /// `Some` se siamo i primi a prendere il mutex `name`; `None` se esiste gia'
    /// (`ERROR_ALREADY_EXISTS`) o se la creazione fallisce.
    pub fn acquire(name: &str) -> Option<SingleInstance> {
        let wname = HSTRING::from(name);
        // SAFETY: `wname` e' una stringa wide terminata da NUL valida per la chiamata.
        // GetLastError va letto subito dopo CreateMutexW (segnala ERROR_ALREADY_EXISTS anche
        // quando la chiamata riesce e restituisce l'handle del mutex esistente).
        unsafe {
            let h = CreateMutexW(None, false, &wname).ok()?;
            if GetLastError() == ERROR_ALREADY_EXISTS {
                let _ = CloseHandle(h);
                return None;
            }
            Some(SingleInstance { handle: h.0 as usize })
        }
    }
}

impl Drop for SingleInstance {
    fn drop(&mut self) {
        // SAFETY: l'handle e' posseduto da questo oggetto e chiuso una sola volta.
        unsafe {
            let _ = CloseHandle(HANDLE(self.handle as *mut _));
        }
    }
}

/// Evento nominato con cui una seconda copia dell'app chiede alla prima di mostrare la finestra.
pub struct ShowSignal {
    handle: usize, // HANDLE salvato come intero: l'oggetto resta Send + Sync
}

impl ShowSignal {
    /// Crea l'evento `name` (ad azzeramento automatico) nella copia che resta in esecuzione.
    pub fn create(name: &str) -> Option<ShowSignal> {
        let wname = HSTRING::from(name);
        // SAFETY: `wname` e' una stringa wide terminata da NUL valida per la chiamata.
        let h = unsafe { CreateEventW(None, false, false, &wname) }.ok()?;
        Some(ShowSignal { handle: h.0 as usize })
    }

    /// `true` se un segnale e' arrivato entro `timeout` (e lo consuma).
    pub fn wait(&self, timeout: Duration) -> bool {
        let ms = timeout.as_millis().min(u128::from(u32::MAX - 1)) as u32;
        // SAFETY: l'handle e' posseduto da questo oggetto e chiuso solo in `Drop`.
        unsafe { WaitForSingleObject(HANDLE(self.handle as *mut _), ms) == WAIT_OBJECT_0 }
    }

    /// Dalla seconda copia: segnala la prima. `false` se nessuna copia ascolta (versione
    /// vecchia o gia' chiusa): il chiamante ripiega su un avviso.
    pub fn raise(name: &str) -> bool {
        let wname = HSTRING::from(name);
        // SAFETY: `wname` e' valida per la chiamata; l'handle aperto e' chiuso qui sotto.
        // AllowSetForegroundWindow: la copia in esecuzione puo' portare la finestra in primo
        // piano anche se l'utente ha appena lanciato questo processo.
        unsafe {
            let Ok(h) = OpenEventW(EVENT_MODIFY_STATE, false, &wname) else {
                return false;
            };
            let _ = AllowSetForegroundWindow(ASFW_ANY);
            let ok = SetEvent(h).is_ok();
            let _ = CloseHandle(h);
            ok
        }
    }
}

impl Drop for ShowSignal {
    fn drop(&mut self) {
        // SAFETY: l'handle e' posseduto da questo oggetto e chiuso una sola volta.
        unsafe {
            let _ = CloseHandle(HANDLE(self.handle as *mut _));
        }
    }
}

/// Nome host del computer (GetComputerNameExW); ripiega su `COMPUTERNAME`.
pub fn computer_name() -> String {
    // SAFETY: prima chiamata con buffer nullo per ottenere la lunghezza (fallisce con
    // ERROR_MORE_DATA e scrive `size`); la seconda scrive al piu' `size` u16 in `buf`.
    let from_api = unsafe {
        let mut size: u32 = 0;
        let _ = GetComputerNameExW(ComputerNameDnsHostname, None, &mut size);
        if size == 0 {
            None
        } else {
            let mut buf = vec![0u16; size as usize];
            match GetComputerNameExW(ComputerNameDnsHostname, Some(PWSTR(buf.as_mut_ptr())), &mut size)
            {
                Ok(()) => Some(String::from_utf16_lossy(&buf[..size as usize])),
                Err(_) => None,
            }
        }
    };
    from_api
        .filter(|s| !s.is_empty())
        .or_else(|| std::env::var("COMPUTERNAME").ok().filter(|s| !s.is_empty()))
        .unwrap_or_else(|| "PC".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn second_acquire_fails_then_succeeds_after_drop() {
        let name = format!("Local\\VirtuaMouse-test-{}", std::process::id());
        let first = SingleInstance::acquire(&name);
        assert!(first.is_some());
        assert!(SingleInstance::acquire(&name).is_none());
        drop(first);
        assert!(SingleInstance::acquire(&name).is_some());
    }

    #[test]
    fn show_signal_reaches_the_owner_and_is_consumed() {
        let name = format!(r"Local\VirtuaMouse-show-test-{}", std::process::id());
        assert!(!ShowSignal::raise(&name), "no owner yet");
        let owner = ShowSignal::create(&name).expect("event");
        assert!(!owner.wait(Duration::ZERO));
        assert!(ShowSignal::raise(&name));
        assert!(owner.wait(Duration::from_millis(500)));
        assert!(!owner.wait(Duration::ZERO), "one signal wakes one wait");
    }

    #[test]
    fn computer_name_not_empty() {
        let n = computer_name();
        println!("computer_name = {n}");
        assert!(!n.is_empty());
    }
}

/// Porta il thread corrente a `THREAD_PRIORITY_HIGHEST`: il thread di una sessione deve
/// leggere ed eseguire l'input senza farsi superare da lavoro in background.
/// `true` se la priorita' e' stata impostata.
pub fn set_thread_priority_highest() -> bool {
    use windows::Win32::System::Threading::{
        GetCurrentThread, SetThreadPriority, THREAD_PRIORITY_HIGHEST,
    };
    // SAFETY: GetCurrentThread restituisce lo pseudo-handle del thread chiamante (non va chiuso).
    unsafe { SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_HIGHEST).is_ok() }
}

#[cfg(test)]
mod priority_tests {
    #[test]
    fn can_raise_thread_priority() {
        // Su un thread dedicato, per non toccare quello del test runner.
        let ok = std::thread::spawn(super::set_thread_priority_highest).join().unwrap();
        assert!(ok);
    }
}

/// Toglie al processo il throttling energetico di Windows 11 (EcoQoS): senza finestra visibile
/// il sistema declassa i processi in background (core efficienti, frequenza bassa, risoluzione dei
/// timer ignorata) e l'input del telefono arriva a scatti. Va chiamata all'avvio.
/// `true` se la chiamata e' riuscita (su Windows 10 e precedenti fallisce senza danni).
pub fn disable_process_power_throttling() -> bool {
    use std::mem::size_of;
    use windows::Win32::System::Threading::{
        GetCurrentProcess, ProcessPowerThrottling, SetProcessInformation,
        PROCESS_POWER_THROTTLING_CURRENT_VERSION, PROCESS_POWER_THROTTLING_EXECUTION_SPEED,
        PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION, PROCESS_POWER_THROTTLING_STATE,
    };
    let state = PROCESS_POWER_THROTTLING_STATE {
        Version: PROCESS_POWER_THROTTLING_CURRENT_VERSION,
        ControlMask: PROCESS_POWER_THROTTLING_EXECUTION_SPEED
            | PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION,
        // StateMask a 0 con il bit nel ControlMask = "throttling esplicitamente DISATTIVATO".
        StateMask: 0,
    };
    // SAFETY: pseudo-handle del processo corrente (non va chiuso); `state` e' una struttura
    // valida e viva per la durata della chiamata, con la dimensione corretta.
    unsafe {
        SetProcessInformation(
            GetCurrentProcess(),
            ProcessPowerThrottling,
            &state as *const _ as *const core::ffi::c_void,
            size_of::<PROCESS_POWER_THROTTLING_STATE>() as u32,
        )
        .is_ok()
    }
}

/// Come [`disable_process_power_throttling`] ma per il solo thread corrente (i thread delle
/// sessioni): il throttling del thread puo' essere applicato anche se il processo e' libero.
pub fn disable_thread_power_throttling() -> bool {
    use std::mem::size_of;
    use windows::Win32::System::Threading::{
        GetCurrentThread, SetThreadInformation, ThreadPowerThrottling,
        THREAD_POWER_THROTTLING_CURRENT_VERSION, THREAD_POWER_THROTTLING_EXECUTION_SPEED,
        THREAD_POWER_THROTTLING_STATE,
    };
    let state = THREAD_POWER_THROTTLING_STATE {
        Version: THREAD_POWER_THROTTLING_CURRENT_VERSION,
        ControlMask: THREAD_POWER_THROTTLING_EXECUTION_SPEED,
        StateMask: 0,
    };
    // SAFETY: pseudo-handle del thread chiamante (non va chiuso); `state` e' valida e viva
    // per la durata della chiamata, con la dimensione corretta.
    unsafe {
        SetThreadInformation(
            GetCurrentThread(),
            ThreadPowerThrottling,
            &state as *const _ as *const core::ffi::c_void,
            size_of::<THREAD_POWER_THROTTLING_STATE>() as u32,
        )
        .is_ok()
    }
}

/// Priorita' del processo `ABOVE_NORMAL`: l'input non deve farsi superare dal lavoro in background.
pub fn raise_process_priority() -> bool {
    use windows::Win32::System::Threading::{
        GetCurrentProcess, SetPriorityClass, ABOVE_NORMAL_PRIORITY_CLASS,
    };
    // SAFETY: pseudo-handle del processo corrente (non va chiuso).
    unsafe { SetPriorityClass(GetCurrentProcess(), ABOVE_NORMAL_PRIORITY_CLASS).is_ok() }
}

/// Risoluzione del timer di sistema richiesta con `timeBeginPeriod`; si rilascia con `Drop`
/// (`timeEndPeriod`). Il conteggio e' del sistema: piu' richieste uguali si sommano.
pub struct TimerResolution {
    ms: u32,
}

impl TimerResolution {
    /// Chiede una risoluzione di `ms` millisecondi. `None` se il sistema la rifiuta.
    pub fn begin(ms: u32) -> Option<TimerResolution> {
        use windows::Win32::Media::timeBeginPeriod;
        // SAFETY: nessun puntatore; TIMERR_NOERROR (0) = richiesta accettata.
        (unsafe { timeBeginPeriod(ms) } == 0).then_some(TimerResolution { ms })
    }
}

impl Drop for TimerResolution {
    fn drop(&mut self) {
        use windows::Win32::Media::timeEndPeriod;
        // SAFETY: abbina la `timeBeginPeriod` riuscita con lo stesso valore.
        unsafe {
            timeEndPeriod(self.ms);
        }
    }
}

#[cfg(test)]
mod power_tests {
    use super::*;

    #[test]
    fn power_and_timer_calls_do_not_panic() {
        // Su Windows 10 le chiamate di throttling possono fallire: qui basta che non esplodano.
        let _ = std::thread::spawn(|| {
            let _ = disable_thread_power_throttling();
        })
        .join()
        .unwrap();
        let _ = disable_process_power_throttling();
        let t = TimerResolution::begin(1);
        assert!(t.is_some(), "timeBeginPeriod(1) should be accepted");
        drop(t);
    }
}

/// Apre `path` (una cartella) in Esplora risorse con `ShellExecuteW`. `true` se la shell ha
/// accettato la richiesta. Non blocca: la shell apre la finestra per conto suo.
pub fn open_folder(path: &std::path::Path) -> bool {
    use windows::core::{w, HSTRING};
    use windows::Win32::UI::Shell::ShellExecuteW;
    use windows::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
    let target = HSTRING::from(path.as_os_str());
    // SAFETY: `target` e la stringa statica sono stringhe wide terminate da NUL, valide per la
    // chiamata; nessuna finestra proprietaria. Un valore > 32 significa successo (documentazione).
    let result = unsafe { ShellExecuteW(None, w!("open"), &target, None, None, SW_SHOWNORMAL) };
    result.0 as isize > 32
}

/// Minimizza la finestra in primo piano. `false` (e nessun effetto) se non c'e' una finestra
/// vera davanti: il desktop o la shell (barra delle applicazioni) non vanno mai minimizzati,
/// ne' una finestra gia' minimizzata o invisibile.
pub fn minimize_foreground_window() -> bool {
    use windows::Win32::UI::WindowsAndMessaging::{
        GetDesktopWindow, GetForegroundWindow, GetShellWindow, IsIconic, IsWindowVisible,
        ShowWindow, SW_MINIMIZE,
    };
    // SAFETY: gli HWND arrivano dal sistema e tornano solo al sistema; nessun puntatore
    // sopravvive alla chiamata e nessun handle viene posseduto o chiuso qui.
    unsafe {
        let hwnd = GetForegroundWindow();
        if hwnd.0.is_null() || hwnd == GetShellWindow() || hwnd == GetDesktopWindow() {
            return false;
        }
        if !IsWindowVisible(hwnd).as_bool() || IsIconic(hwnd).as_bool() {
            return false;
        }
        ShowWindow(hwnd, SW_MINIMIZE).as_bool()
    }
}
