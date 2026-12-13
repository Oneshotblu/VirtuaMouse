//! Prova a mano del server RFCOMM: registra il servizio, accetta una connessione e stampa i byte.
//!
//! Uso: `cargo run --example listen [secondi]` — con `secondi` un thread chiude il listener
//! dopo quel tempo (sblocca `accept`), cosi' l'esempio non resta appeso per sempre.

use std::io::Read;
use std::sync::Arc;
use std::time::Duration;

use vm_platform::{radio_info, RfcommListener};

const SERVICE_UUID: &str = "e0cbf06c-cd8b-4647-bb8a-263b43f0f974";

fn main() {
    match radio_info() {
        Some(r) => println!("radio: {} ({})", r.address, r.name),
        None => println!("radio: nessuna (Bluetooth spento o assente)"),
    }

    let listener = match RfcommListener::bind_and_register(SERVICE_UUID, "VirtuaMouse listen") {
        Ok(l) => Arc::new(l),
        Err(e) => {
            eprintln!("bind_and_register fallito: {e}");
            std::process::exit(1);
        }
    };
    println!("in ascolto sul canale RFCOMM {}", listener.channel());

    if let Some(secs) = std::env::args().nth(1).and_then(|s| s.parse::<u64>().ok()) {
        let l = Arc::clone(&listener);
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_secs(secs));
            println!("timeout di {secs} s: chiudo il listener");
            l.close();
        });
    }

    match listener.accept() {
        Ok(mut stream) => {
            println!("connesso: {}", stream.peer_address());
            let mut buf = [0u8; 256];
            // Attesa con select (niente SO_RCVTIMEO), poi la lettura non blocca.
            match stream.wait_readable(Duration::from_secs(10)) {
                Ok(false) => println!("nessun dato entro 10 s"),
                Ok(true) => match stream.read(&mut buf) {
                    Ok(0) => println!("il peer ha chiuso la connessione"),
                    Ok(n) => println!("ricevuti {n} byte: {:02X?}", &buf[..n]),
                    Err(e) => println!("lettura fallita: {e} ({:?})", e.kind()),
                },
                Err(e) => println!("attesa fallita: {e} ({:?})", e.kind()),
            }
            stream.shutdown();
        }
        Err(e) => println!("accept terminato: {e} ({:?})", e.kind()),
    }

    listener.close();
    println!("chiuso");
}
