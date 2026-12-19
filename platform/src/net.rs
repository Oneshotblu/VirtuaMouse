//! Rete locale: indirizzi IPv4 del PC e rete Wi-Fi temporanea (Wi-Fi Direct "legacy") per
//! scaricare l'APK dal telefono senza internet.

use std::collections::HashSet;
use std::net::Ipv4Addr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use windows::core::{Ref, HSTRING};
use windows::Devices::WiFiDirect::{
    WiFiDirectAdvertisementListenStateDiscoverability, WiFiDirectAdvertisementPublisher,
    WiFiDirectAdvertisementPublisherStatus, WiFiDirectAdvertisementPublisherStatusChangedEventArgs,
    WiFiDirectError,
};
use windows::Foundation::TypedEventHandler;
use windows::Security::Credentials::PasswordCredential;
use windows::Win32::NetworkManagement::IpHelper::{
    GetAdaptersAddresses, GAA_FLAG_SKIP_ANYCAST, GAA_FLAG_SKIP_DNS_SERVER, GAA_FLAG_SKIP_MULTICAST,
    IF_TYPE_ETHERNET_CSMACD, IF_TYPE_IEEE80211, IF_TYPE_SOFTWARE_LOOPBACK, IP_ADAPTER_ADDRESSES_LH,
};
use windows::Win32::NetworkManagement::Ndis::IfOperStatusUp;
use windows::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};

/// Indirizzo che Windows da' di solito al PC sulla rete Wi-Fi Direct creata da [`PcHotspot`].
const DEFAULT_HOTSPOT_IP: Ipv4Addr = Ipv4Addr::new(192, 168, 137, 1);
/// Alfabeto di nome e password: 32 simboli (nessun bias nel sorteggio) senza caratteri ambigui.
const ALPHABET: &[u8; 32] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

// ---------------------------------------------------------------------------
// Indirizzi locali
// ---------------------------------------------------------------------------

/// Schede di rete attive con un IPv4 utilizzabile: `(nome della scheda, indirizzo)`. Esclusi
/// loopback, 169.254.x.x (nessun DHCP) e schede scollegate. Prima Wi-Fi/Ethernet reali con un
/// indirizzo privato, poi le altre private (VPN, macchine virtuali), poi il resto.
pub fn local_ipv4s() -> Vec<(String, Ipv4Addr)> {
    // Vec<u64>: il buffer deve essere allineato come IP_ADAPTER_ADDRESSES_LH.
    let mut size: u32 = 16 * 1024;
    let mut buf: Vec<u64> = Vec::new();
    for _ in 0..4 {
        buf.resize((size as usize).div_ceil(8), 0);
        // SAFETY: `buf` ha almeno `size` byte e resta vivo per tutta la chiamata; `size` e'
        // aggiornato da Windows con la dimensione necessaria se il buffer e' troppo piccolo.
        let rc = unsafe {
            GetAdaptersAddresses(
                u32::from(AF_INET.0),
                GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
                None,
                Some(buf.as_mut_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>()),
                &mut size,
            )
        };
        match rc {
            0 => return read_adapters(buf.as_ptr().cast()),
            111 => continue, // ERROR_BUFFER_OVERFLOW: riprova con la dimensione richiesta
            _ => return Vec::new(),
        }
    }
    Vec::new()
}

/// Percorre la lista che `GetAdaptersAddresses` ha scritto in un buffer ancora vivo.
fn read_adapters(first: *const IP_ADAPTER_ADDRESSES_LH) -> Vec<(String, Ipv4Addr)> {
    // (rango, tipo, nome, indirizzo)
    let mut found: Vec<(u8, u8, String, Ipv4Addr)> = Vec::new();
    let mut adapter = first;
    // SAFETY: la lista e' una catena di strutture valide dentro il buffer del chiamante (puntatori
    // `Next`, `FirstUnicastAddress`, `Address.lpSockaddr` scritti da Windows); si legge soltanto e
    // ogni puntatore nullo ferma il ciclo corrispondente.
    unsafe {
        while let Some(a) = adapter.as_ref() {
            adapter = a.Next;
            if a.OperStatus != IfOperStatusUp || a.IfType == IF_TYPE_SOFTWARE_LOOPBACK {
                continue;
            }
            let name = a.FriendlyName.to_string().unwrap_or_default();
            let description = a.Description.to_string().unwrap_or_default();
            let kind = match a.IfType {
                IF_TYPE_IEEE80211 => 0u8,
                IF_TYPE_ETHERNET_CSMACD => 1,
                _ => 2,
            };
            let virtual_nic = ["virtual", "vmware", "vethernet", "hyper-v", "wsl", "tap", "vpn"]
                .iter()
                .any(|w| description.to_lowercase().contains(w));
            let mut unicast = a.FirstUnicastAddress;
            while let Some(u) = unicast.as_ref() {
                unicast = u.Next;
                let sa = u.Address.lpSockaddr;
                if sa.is_null() || (*sa).sa_family != AF_INET {
                    continue;
                }
                let raw = (*sa.cast::<SOCKADDR_IN>()).sin_addr.S_un.S_addr;
                let ip = Ipv4Addr::from(u32::from_be(raw));
                if ip.is_loopback() || ip.is_link_local() || ip.is_unspecified() {
                    continue;
                }
                let rank = match (kind < 2 && !virtual_nic, ip.is_private()) {
                    (true, true) => 0,
                    (_, true) => 1,
                    _ => 2,
                };
                found.push((rank, kind, name.clone(), ip));
            }
        }
    }
    found.sort_by_key(|(rank, kind, _, _)| (*rank, *kind)); // stabile: l'ordine di Windows resta
    found.into_iter().map(|(_, _, name, ip)| (name, ip)).collect()
}

// ---------------------------------------------------------------------------
// QR di collegamento Wi-Fi
// ---------------------------------------------------------------------------

/// Testo del QR che fa collegare il telefono a una rete WPA: `WIFI:T:WPA;S:<ssid>;P:<pass>;;`.
pub fn wifi_qr(ssid: &str, pass: &str) -> String {
    fn esc(s: &str) -> String {
        let mut out = String::with_capacity(s.len());
        for c in s.chars() {
            if matches!(c, '\\' | ';' | ',' | ':' | '"') {
                out.push('\\');
            }
            out.push(c);
        }
        out
    }
    format!("WIFI:T:WPA;S:{};P:{};;", esc(ssid), esc(pass))
}

// ---------------------------------------------------------------------------
// Rete Wi-Fi temporanea del PC
// ---------------------------------------------------------------------------

/// Rete Wi-Fi creata dal PC (Wi-Fi Direct in modalita' "legacy": per il telefono e' un normale
/// router WPA2) finche' l'oggetto vive. Nome e password sono casuali e cambiano a ogni avvio.
pub struct PcHotspot {
    ssid: String,
    passphrase: String,
    ipv4: Option<Ipv4Addr>,
    note: Option<String>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl PcHotspot {
    /// Avvia la rete. Blocca fino a ~25 s (avvio del publisher + ricerca dell'IP): chiamala da un
    /// thread, non dalla UI. Errore chiaro se la scheda Wi-Fi manca, e' spenta o non supporta
    /// Wi-Fi Direct.
    pub fn start() -> Result<PcHotspot, String> {
        let ssid = format!("VirtuaMouse-{}", random_chars(4));
        let passphrase = random_chars(12);
        let before: HashSet<Ipv4Addr> = local_ipv4s().into_iter().map(|(_, ip)| ip).collect();

        let stop = Arc::new(AtomicBool::new(false));
        let (tx, rx) = mpsc::channel();
        let thread = {
            let (ssid, pass, stop) = (ssid.clone(), passphrase.clone(), stop.clone());
            thread::spawn(move || run_publisher(&ssid, &pass, &stop, &tx))
        };
        let mut hotspot =
            PcHotspot { ssid, passphrase, ipv4: None, note: None, stop, thread: Some(thread) };
        match rx.recv_timeout(Duration::from_secs(15)) {
            Ok(Ok(())) => {}
            Ok(Err(e)) => return Err(e), // `hotspot` si ferma con Drop
            Err(_) => return Err("The Wi-Fi network did not start in time".to_owned()),
        }

        // Windows assegna l'indirizzo alla scheda virtuale qualche secondo dopo l'avvio.
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            let fresh: Vec<Ipv4Addr> = local_ipv4s()
                .into_iter()
                .map(|(_, ip)| ip)
                .filter(|ip| !before.contains(ip))
                .collect();
            if let Some(ip) = fresh.iter().copied().find(|ip| ip.octets()[..3] == [192, 168, 137]).or(fresh.first().copied()) {
                hotspot.ipv4 = Some(ip);
                break;
            }
            if Instant::now() >= deadline {
                let note = format!("No new address found on the Wi-Fi network, using {DEFAULT_HOTSPOT_IP}");
                eprintln!("{note}");
                hotspot.note = Some(note);
                hotspot.ipv4 = Some(DEFAULT_HOTSPOT_IP);
                break;
            }
            thread::sleep(Duration::from_millis(300));
        }
        Ok(hotspot)
    }

    pub fn ssid(&self) -> &str {
        &self.ssid
    }

    pub fn passphrase(&self) -> &str {
        &self.passphrase
    }

    /// Indirizzo del PC sulla rete creata (`None` solo se la rete e' stata fermata).
    pub fn ipv4(&self) -> Option<Ipv4Addr> {
        self.ipv4
    }

    /// Avviso per il registro, se l'indirizzo non si e' potuto leggere e si e' ripiegato su quello usuale.
    pub fn note(&self) -> Option<&str> {
        self.note.as_deref()
    }

    /// Ferma la rete (anche con `Drop`). Dopo `stop` l'indirizzo non e' piu' valido.
    pub fn stop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
        self.ipv4 = None;
    }
}

impl Drop for PcHotspot {
    fn drop(&mut self) {
        self.stop();
    }
}

fn random_chars(n: usize) -> String {
    use rand::RngExt;
    let mut rng = rand::rng();
    (0..n).map(|_| char::from(ALPHABET[(rng.random::<u8>() & 31) as usize])).collect()
}

/// WinRT vuole un apartment sul thread: MTA, chiuso all'uscita.
struct MtaGuard(bool);

impl MtaGuard {
    fn new() -> Self {
        // SAFETY: nessun puntatore; il risultato (anche S_FALSE) va bilanciato da CoUninitialize,
        // un errore (apartment diverso gia' scelto dal thread) no.
        MtaGuard(unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) }.is_ok())
    }
}

impl Drop for MtaGuard {
    fn drop(&mut self) {
        if self.0 {
            // SAFETY: bilancia la CoInitializeEx riuscita in `new`.
            unsafe { CoUninitialize() };
        }
    }
}

/// Thread del publisher: lo crea, aspetta che parta (o fallisca), poi lo tiene vivo finche'
/// `stop` e' vero. Comunica l'esito dell'avvio con `tx`.
fn run_publisher(ssid: &str, pass: &str, stop: &AtomicBool, tx: &mpsc::Sender<Result<(), String>>) {
    let _mta = MtaGuard::new();
    let failure: Arc<Mutex<Option<WiFiDirectError>>> = Arc::default();
    let publisher = match build_publisher(ssid, pass, &failure) {
        Ok(p) => p,
        Err(e) => {
            let _ = tx.send(Err(format!("Could not set up the Wi-Fi network: {}", e.message())));
            return;
        }
    };
    if let Err(e) = publisher.Start() {
        let _ = tx.send(Err(format!("Could not start the Wi-Fi network: {}", e.message())));
        return;
    }
    let deadline = Instant::now() + Duration::from_secs(12);
    let started = loop {
        match publisher.Status() {
            Ok(WiFiDirectAdvertisementPublisherStatus::Started) => break Ok(()),
            Ok(WiFiDirectAdvertisementPublisherStatus::Aborted) => {
                let code = failure.lock().map(|g| *g).unwrap_or(None);
                break Err(match code {
                    Some(WiFiDirectError::RadioNotAvailable) => {
                        "Wi-Fi is turned off or this PC has no Wi-Fi adapter that supports Wi-Fi Direct".to_owned()
                    }
                    Some(WiFiDirectError::ResourceInUse) => {
                        "The Wi-Fi adapter is busy (Mobile hotspot or another Wi-Fi Direct app is using it)".to_owned()
                    }
                    _ => "Windows refused to create the Wi-Fi network (the adapter may not support Wi-Fi Direct)".to_owned(),
                });
            }
            _ if Instant::now() >= deadline => break Err("The Wi-Fi network did not start in time".to_owned()),
            _ => thread::sleep(Duration::from_millis(100)),
        }
    };
    let ok = started.is_ok();
    let _ = tx.send(started);
    if !ok {
        return;
    }
    while !stop.load(Ordering::SeqCst) {
        thread::sleep(Duration::from_millis(100));
    }
    let _ = publisher.Stop();
}

fn build_publisher(
    ssid: &str,
    pass: &str,
    failure: &Arc<Mutex<Option<WiFiDirectError>>>,
) -> windows::core::Result<WiFiDirectAdvertisementPublisher> {
    let publisher = WiFiDirectAdvertisementPublisher::new()?;
    let advert = publisher.Advertisement()?;
    advert.SetIsAutonomousGroupOwnerEnabled(true)?;
    advert.SetListenStateDiscoverability(WiFiDirectAdvertisementListenStateDiscoverability::Normal)?;
    let legacy = advert.LegacySettings()?;
    legacy.SetIsEnabled(true)?;
    legacy.SetSsid(&HSTRING::from(ssid))?;
    let credential = PasswordCredential::new()?;
    credential.SetPassword(&HSTRING::from(pass))?;
    legacy.SetPassphrase(&credential)?;
    let failure = failure.clone();
    publisher.StatusChanged(&TypedEventHandler::new(
        move |_: Ref<WiFiDirectAdvertisementPublisher>,
              args: Ref<WiFiDirectAdvertisementPublisherStatusChangedEventArgs>| {
            if let Some(args) = args.as_ref() {
                if let (Ok(error), Ok(mut slot)) = (args.Error(), failure.lock()) {
                    *slot = Some(error);
                }
            }
            Ok(())
        },
    ))?;
    Ok(publisher)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wifi_qr_escapes_special_characters() {
        assert_eq!(wifi_qr("VirtuaMouse-AB12", "Abc234xyz789"), "WIFI:T:WPA;S:VirtuaMouse-AB12;P:Abc234xyz789;;");
        assert_eq!(wifi_qr("a;b,c:d\"e\\f", "p;w"), "WIFI:T:WPA;S:a\\;b\\,c\\:d\\\"e\\\\f;P:p\\;w;;");
    }

    #[test]
    fn random_chars_use_the_alphabet() {
        let s = random_chars(12);
        assert_eq!(s.len(), 12);
        assert!(s.bytes().all(|b| ALPHABET.contains(&b)));
        assert_ne!(s, random_chars(12));
    }

    #[test]
    fn local_addresses_are_usable() {
        let all = local_ipv4s();
        println!("{all:?}");
        for (_, ip) in all {
            assert!(!ip.is_loopback() && !ip.is_link_local() && !ip.is_unspecified(), "{ip}");
        }
    }
}
