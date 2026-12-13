//! Bluetooth classico su Windows: info radio, server RFCOMM con record SDP, stream di connessione.

use std::io::{self, Read, Write};
use std::mem::size_of;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use windows::core::{GUID, PWSTR};
use windows::Win32::Devices::Bluetooth::{
    BluetoothFindFirstRadio, BluetoothFindRadioClose, BluetoothGetRadioInfo, AF_BTH,
    BLUETOOTH_FIND_RADIO_PARAMS, BLUETOOTH_RADIO_INFO, BTHPROTO_RFCOMM, NS_BTH, SOCKADDR_BTH,
};
use windows::Win32::Foundation::{CloseHandle, HANDLE};
use windows::Win32::Networking::WinSock::{
    accept, bind, closesocket, getpeername, getsockname, listen, recv, select, send, shutdown,
    socket, WSAGetLastError, WSASetServiceW, WSAStartup, CSADDR_INFO, INVALID_SOCKET,
    FD_SET, RNRSERVICE_DELETE, RNRSERVICE_REGISTER, SD_BOTH, SEND_RECV_FLAGS, SOCKADDR, SOCKET,
    SOCKET_ADDRESS, SOCKET_ERROR, SOCK_STREAM, TIMEVAL, WSADATA, WSAESETSERVICEOP, WSAQUERYSETW,
};

/// Valore `BT_PORT_ANY` (= -1 come ULONG): il sistema sceglie il canale RFCOMM libero.
const BT_PORT_ANY: u32 = u32::MAX;

/// Informazioni sulla radio Bluetooth locale.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RadioInfo {
    /// "AA:BB:CC:DD:EE:FF", byte piu' significativo per primo.
    pub address: String,
    pub name: String,
}

/// Converte un errore `windows::core::Error` in `io::Error`, mantenendo il codice Win32/Winsock.
pub(crate) fn to_io(e: windows::core::Error) -> io::Error {
    let code = e.code().0 as u32;
    // HRESULT_FROM_WIN32: 0x8007xxxx -> codice Win32 originale.
    if code & 0xFFFF_0000 == 0x8007_0000 {
        io::Error::from_raw_os_error((code & 0xFFFF) as i32)
    } else {
        io::Error::other(e)
    }
}

/// Ultimo errore Winsock come `io::Error`.
pub(crate) fn last_wsa() -> io::Error {
    // SAFETY: WSAGetLastError legge solo lo stato del thread corrente.
    io::Error::from_raw_os_error(unsafe { WSAGetLastError() }.0)
}

/// Formatta un `BTH_ADDR` (48 bit) come "AA:BB:CC:DD:EE:FF".
fn format_bt_addr(addr: u64) -> String {
    let b = addr.to_be_bytes(); // [0,0,b0..b5]
    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        b[2], b[3], b[4], b[5], b[6], b[7]
    )
}

/// Avvia Winsock una sola volta per processo (WSACleanup non serve: lo fa il sistema all'uscita).
pub(crate) fn ensure_wsa() -> io::Result<()> {
    static WSA: OnceLock<i32> = OnceLock::new();
    let r = *WSA.get_or_init(|| {
        let mut data = WSADATA::default();
        // SAFETY: `data` e' un WSADATA valido e scrivibile; 0x0202 = Winsock 2.2.
        unsafe { WSAStartup(0x0202, &mut data) }
    });
    if r == 0 {
        Ok(())
    } else {
        Err(io::Error::from_raw_os_error(r))
    }
}

/// Attende che `sock` sia leggibile senza bloccare (dati, EOF, connessione in arrivo su un
/// listener o errore in sospeso). `select` su un solo socket: sveglia subito all'arrivo dei
/// dati, senza polling. `Ok(false)` allo scadere di `timeout`.
pub(crate) fn wait_socket_readable(sock: SOCKET, timeout: Duration) -> io::Result<bool> {
    let mut read = FD_SET { fd_count: 1, ..Default::default() };
    read.fd_array[0] = sock;
    let mut except = FD_SET { fd_count: 1, ..Default::default() };
    except.fd_array[0] = sock;
    let tv = TIMEVAL {
        tv_sec: timeout.as_secs().min(i32::MAX as u64) as i32,
        tv_usec: timeout.subsec_micros() as i32,
    };
    // SAFETY: `read`, `except` e `tv` sono variabili locali valide e scrivibili per tutta la
    // chiamata; il primo argomento (nfds) e' ignorato da Winsock.
    let n = unsafe { select(0, Some(&mut read), None, Some(&mut except), Some(&tv)) };
    if n == SOCKET_ERROR {
        Err(last_wsa())
    } else {
        // Un errore in sospeso (except) rende la `recv` successiva immediata: la si lascia riportare.
        Ok(n > 0)
    }
}

/// Parsa un UUID testuale ("xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx", con o senza graffe).
fn parse_uuid(s: &str) -> io::Result<GUID> {
    let hex: String = s
        .trim()
        .trim_start_matches('{')
        .trim_end_matches('}')
        .chars()
        .filter(|c| *c != '-')
        .collect();
    if hex.len() != 32 || !hex.chars().all(|c| c.is_ascii_hexdigit()) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("UUID non valido: {s}"),
        ));
    }
    let v = u128::from_str_radix(&hex, 16)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, e))?;
    Ok(GUID::from_u128(v))
}

/// Indirizzo e nome della prima radio Bluetooth; `None` se spenta o assente.
pub fn radio_info() -> Option<RadioInfo> {
    radio_probe().ok()
}

/// Come [`radio_info`], ma con il motivo esatto del fallimento (per il log diagnostico).
pub fn radio_probe() -> Result<RadioInfo, String> {
    let params = BLUETOOTH_FIND_RADIO_PARAMS {
        dwSize: size_of::<BLUETOOTH_FIND_RADIO_PARAMS>() as u32,
    };
    let mut radio = HANDLE::default();
    // SAFETY: `params` e `radio` sono validi per tutta la chiamata; gli handle ottenuti
    // vengono chiusi qui sotto con CloseHandle / BluetoothFindRadioClose.
    unsafe {
        let find = BluetoothFindFirstRadio(&params, &mut radio)
            .map_err(|e| format!("BluetoothFindFirstRadio failed: {e}"))?;
        let mut info = BLUETOOTH_RADIO_INFO {
            dwSize: size_of::<BLUETOOTH_RADIO_INFO>() as u32,
            ..Default::default()
        };
        let rc = BluetoothGetRadioInfo(radio, &mut info);
        let _ = CloseHandle(radio);
        let _ = BluetoothFindRadioClose(find);
        if rc != 0 {
            return Err(format!("BluetoothGetRadioInfo failed with error {rc}"));
        }
        let addr = info.address.Anonymous.ullLong & 0xFFFF_FFFF_FFFF;
        let end = info.szName.iter().position(|&c| c == 0).unwrap_or(info.szName.len());
        Ok(RadioInfo {
            address: format_bt_addr(addr),
            name: String::from_utf16_lossy(&info.szName[..end]),
        })
    }
}

/// Server RFCOMM con record SDP registrato. `Send + Sync`: `accept` e `close` possono stare
/// su thread diversi (la chiusura sblocca un `accept` in corso).
pub struct RfcommListener {
    sock: AtomicUsize,
    channel: u8,
    registered: AtomicBool,
    guid: GUID,
    name_w: Vec<u16>, // terminato da NUL
    local: SOCKADDR_BTH,
}

impl RfcommListener {
    /// Crea il socket RFCOMM, lo lega a un canale libero, ascolta e registra il record SDP
    /// (`service_uuid`, `name`) cosi' i client possono trovare il canale per UUID.
    pub fn bind_and_register(service_uuid: &str, name: &str) -> io::Result<RfcommListener> {
        let guid = parse_uuid(service_uuid)?;
        ensure_wsa()?;

        // SAFETY: tutte le chiamate Winsock ricevono puntatori a variabili locali valide per
        // la durata della chiamata; il socket viene chiuso su ogni percorso di errore.
        let (s, local) = unsafe {
            let s = socket(AF_BTH as i32, SOCK_STREAM, BTHPROTO_RFCOMM as i32).map_err(to_io)?;
            let fail = |e: io::Error| {
                let _ = closesocket(s);
                e
            };

            let addr = SOCKADDR_BTH {
                addressFamily: AF_BTH,
                port: BT_PORT_ANY,
                ..Default::default()
            };
            let len = size_of::<SOCKADDR_BTH>() as i32;
            if bind(s, &addr as *const SOCKADDR_BTH as *const SOCKADDR, len) == SOCKET_ERROR {
                return Err(fail(last_wsa()));
            }
            if listen(s, 4) == SOCKET_ERROR {
                return Err(fail(last_wsa()));
            }
            let mut bound = SOCKADDR_BTH::default();
            let mut blen = len;
            if getsockname(s, &mut bound as *mut SOCKADDR_BTH as *mut SOCKADDR, &mut blen)
                == SOCKET_ERROR
            {
                return Err(fail(last_wsa()));
            }
            (s, bound)
        };

        let port = local.port;
        let mut name_w: Vec<u16> = name.encode_utf16().collect();
        name_w.push(0);

        let l = RfcommListener {
            sock: AtomicUsize::new(s.0),
            channel: port as u8,
            registered: AtomicBool::new(false),
            guid,
            name_w,
            local,
        };
        // Se la registrazione fallisce, Drop chiude il socket.
        l.set_service(RNRSERVICE_REGISTER)?;
        l.registered.store(true, Ordering::SeqCst);
        Ok(l)
    }

    /// Registra/cancella il record SDP con `WSASetService`.
    fn set_service(&self, op: WSAESETSERVICEOP) -> io::Result<()> {
        let mut guid = self.guid;
        let mut name_w = self.name_w.clone();
        let mut local = self.local;
        let mut csa = CSADDR_INFO {
            LocalAddr: SOCKET_ADDRESS {
                lpSockaddr: &mut local as *mut SOCKADDR_BTH as *mut SOCKADDR,
                iSockaddrLength: size_of::<SOCKADDR_BTH>() as i32,
            },
            RemoteAddr: SOCKET_ADDRESS::default(),
            iSocketType: SOCK_STREAM.0,
            iProtocol: BTHPROTO_RFCOMM as i32,
        };
        let qs = WSAQUERYSETW {
            dwSize: size_of::<WSAQUERYSETW>() as u32,
            lpszServiceInstanceName: PWSTR(name_w.as_mut_ptr()),
            lpServiceClassId: &mut guid,
            dwNameSpace: NS_BTH,
            dwNumberOfCsAddrs: 1,
            lpcsaBuffer: &mut csa,
            ..Default::default()
        };
        // SAFETY: `qs` e i buffer a cui punta (guid, nome, csa, sockaddr) vivono fino al ritorno
        // di WSASetService, che non li modifica ne' li conserva.
        let rc = unsafe { WSASetServiceW(&qs, op, 0) };
        if rc == SOCKET_ERROR {
            Err(last_wsa())
        } else {
            Ok(())
        }
    }

    /// Canale RFCOMM assegnato.
    pub fn channel(&self) -> u8 {
        self.channel
    }

    /// `true` dopo `close()`: distingue un `accept` fallito perche' il listener e' stato chiuso
    /// di proposito da un errore passeggero del socket (che non deve fermare il ciclo di accept).
    pub fn is_closed(&self) -> bool {
        self.sock.load(Ordering::SeqCst) == INVALID_SOCKET.0
    }

    /// Attende una connessione (bloccante). Dopo `close()` restituisce `ConnectionAborted`.
    pub fn accept(&self) -> io::Result<BtStream> {
        let s = self.sock.load(Ordering::SeqCst);
        if s == INVALID_SOCKET.0 {
            return Err(io::Error::new(io::ErrorKind::ConnectionAborted, "listener chiuso"));
        }
        // SAFETY: socket valido in ascolto; non servono indirizzi del peer (si usa getpeername).
        let r = unsafe { accept(SOCKET(s), None, None) };
        match r {
            Ok(c) => Ok(BtStream::from_socket(c)),
            Err(e) => {
                if self.sock.load(Ordering::SeqCst) == INVALID_SOCKET.0 {
                    Err(io::Error::new(io::ErrorKind::ConnectionAborted, "listener chiuso"))
                } else {
                    Err(to_io(e))
                }
            }
        }
    }

    /// Cancella il record SDP e chiude il socket (sblocca `accept`). Idempotente.
    pub fn close(&self) {
        if self.registered.swap(false, Ordering::SeqCst) {
            let _ = self.set_service(RNRSERVICE_DELETE);
        }
        let s = self.sock.swap(INVALID_SOCKET.0, Ordering::SeqCst);
        if s != INVALID_SOCKET.0 {
            // SAFETY: lo swap garantisce che il socket venga chiuso una sola volta.
            unsafe {
                closesocket(SOCKET(s));
            }
        }
    }
}

impl Drop for RfcommListener {
    fn drop(&mut self) {
        self.close();
    }
}

struct SockInner(SOCKET);

impl Drop for SockInner {
    fn drop(&mut self) {
        // SAFETY: il socket e' posseduto da questo oggetto e chiuso una sola volta.
        unsafe {
            closesocket(self.0);
        }
    }
}

/// Connessione RFCOMM accettata. Si puo' usare da due thread (lettura/scrittura) con
/// `try_clone`, oppure tramite `&BtStream` che implementa `Read`/`Write`.
pub struct BtStream {
    inner: Arc<SockInner>,
}

impl BtStream {
    fn from_socket(s: SOCKET) -> BtStream {
        BtStream { inner: Arc::new(SockInner(s)) }
    }

    fn raw(&self) -> SOCKET {
        self.inner.0
    }

    /// Altro handle sulla stessa connessione (il socket si chiude quando cadono tutti).
    pub fn try_clone(&self) -> io::Result<BtStream> {
        Ok(BtStream { inner: Arc::clone(&self.inner) })
    }

    /// Attende fino a `timeout` che una `read` non blocchi (dati, EOF o errore in arrivo).
    /// Usa `select`, NON `SO_RCVTIMEO`: dopo un timeout di ricezione lo stato di un socket
    /// Bluetooth e' indeterminato (Microsoft). `Ok(true)` = pronto, `Ok(false)` = scaduto.
    pub fn wait_readable(&self, timeout: Duration) -> io::Result<bool> {
        wait_socket_readable(self.raw(), timeout)
    }

    /// Indirizzo Bluetooth del peer ("AA:BB:..."), stringa vuota se non disponibile.
    pub fn peer_address(&self) -> String {
        let mut addr = SOCKADDR_BTH::default();
        let mut len = size_of::<SOCKADDR_BTH>() as i32;
        // SAFETY: `addr`/`len` validi e scrivibili per la durata della chiamata.
        let rc = unsafe {
            getpeername(self.raw(), &mut addr as *mut SOCKADDR_BTH as *mut SOCKADDR, &mut len)
        };
        if rc == SOCKET_ERROR {
            return String::new();
        }
        let bt = addr.btAddr;
        format_bt_addr(bt)
    }

    /// Chiude lettura e scrittura (sblocca eventuali `read` in corso).
    pub fn shutdown(&self) {
        // SAFETY: socket valido finche' vive `inner`.
        unsafe {
            shutdown(self.raw(), SD_BOTH);
        }
    }

    fn read_impl(&self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let cap = buf.len().min(i32::MAX as usize);
        // SAFETY: `buf[..cap]` e' una regione scrivibile valida.
        let n = unsafe { recv(self.raw(), &mut buf[..cap], SEND_RECV_FLAGS(0)) };
        if n == SOCKET_ERROR {
            Err(last_wsa())
        } else {
            Ok(n as usize) // 0 = connessione chiusa dal peer
        }
    }

    fn write_impl(&self, buf: &[u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let cap = buf.len().min(i32::MAX as usize);
        // SAFETY: `buf[..cap]` e' una regione leggibile valida.
        let n = unsafe { send(self.raw(), &buf[..cap], SEND_RECV_FLAGS(0)) };
        if n == SOCKET_ERROR {
            Err(last_wsa())
        } else {
            Ok(n as usize)
        }
    }
}

impl Read for BtStream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.read_impl(buf)
    }
}

impl Write for BtStream {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.write_impl(buf)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Read for &BtStream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.read_impl(buf)
    }
}

impl Write for &BtStream {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.write_impl(buf)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn address_format() {
        assert_eq!(format_bt_addr(0x0000_AABB_CCDD_EEFF), "AA:BB:CC:DD:EE:FF");
        assert_eq!(format_bt_addr(0x0000_0102_0304_0506), "01:02:03:04:05:06");
    }

    #[test]
    fn uuid_parsing() {
        let g = parse_uuid("e0cbf06c-cd8b-4647-bb8a-263b43f0f974").unwrap();
        assert_eq!(g.to_u128(), 0xe0cbf06c_cd8b_4647_bb8a_263b43f0f974);
        assert!(parse_uuid("{E0CBF06C-CD8B-4647-BB8A-263B43F0F974}").is_ok());
        assert!(parse_uuid("non-un-uuid").is_err());
    }

    #[test]
    fn radio_info_prints() {
        // Non si assume la presenza della radio: si stampa soltanto.
        println!("radio_info = {:?}", radio_info());
    }

    #[test]
    fn types_are_send_sync() {
        fn ss<T: Send + Sync>() {}
        fn s<T: Send>() {}
        ss::<RfcommListener>();
        s::<BtStream>();
    }
}
