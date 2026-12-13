//! DPAPI: cifratura legata all'utente Windows corrente.

use std::io;

use windows::core::{w, PWSTR};
use windows::Win32::Foundation::{LocalFree, HLOCAL};
use windows::Win32::Security::Cryptography::{
    CryptProtectData, CryptUnprotectData, CRYPT_INTEGER_BLOB,
};

/// `CRYPTPROTECT_UI_FORBIDDEN`: nessuna finestra di dialogo.
const UI_FORBIDDEN: u32 = 0x1;

fn io_err(e: windows::core::Error) -> io::Error {
    let code = e.code().0 as u32;
    if code & 0xFFFF_0000 == 0x8007_0000 {
        io::Error::from_raw_os_error((code & 0xFFFF) as i32)
    } else {
        io::Error::other(e)
    }
}

fn blob_in(data: &[u8]) -> CRYPT_INTEGER_BLOB {
    CRYPT_INTEGER_BLOB { cbData: data.len() as u32, pbData: data.as_ptr() as *mut u8 }
}

/// Copia il blob di uscita in un `Vec` e libera l'originale con `LocalFree`.
///
/// # Safety
/// `out` deve essere stato riempito da CryptProtectData/CryptUnprotectData.
unsafe fn take_blob(out: CRYPT_INTEGER_BLOB) -> Vec<u8> {
    let v = if out.pbData.is_null() {
        Vec::new()
    } else {
        std::slice::from_raw_parts(out.pbData, out.cbData as usize).to_vec()
    };
    if !out.pbData.is_null() {
        let _ = LocalFree(Some(HLOCAL(out.pbData as *mut _)));
    }
    v
}

/// Cifra `data` per l'utente corrente (CryptProtectData).
pub fn dpapi_protect(data: &[u8]) -> io::Result<Vec<u8>> {
    if data.len() > u32::MAX as usize {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "dati troppo grandi"));
    }
    let input = blob_in(data);
    let mut out = CRYPT_INTEGER_BLOB::default();
    // SAFETY: `input` punta a `data` (letto soltanto) e `out` e' scrivibile; il blob di uscita
    // allocato dal sistema viene copiato e liberato in `take_blob`.
    unsafe {
        CryptProtectData(&input, w!("VirtuaMouse"), None, None, None, UI_FORBIDDEN, &mut out)
            .map_err(io_err)?;
        Ok(take_blob(out))
    }
}

/// Decifra un blob prodotto da [`dpapi_protect`] (stesso utente Windows).
pub fn dpapi_unprotect(data: &[u8]) -> io::Result<Vec<u8>> {
    if data.len() > u32::MAX as usize {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "dati troppo grandi"));
    }
    let input = blob_in(data);
    let mut out = CRYPT_INTEGER_BLOB::default();
    let mut descr = PWSTR::null();
    // SAFETY: come sopra; la descrizione allocata dal sistema viene liberata con LocalFree.
    unsafe {
        CryptUnprotectData(&input, Some(&mut descr), None, None, None, UI_FORBIDDEN, &mut out)
            .map_err(io_err)?;
        if !descr.is_null() {
            let _ = LocalFree(Some(HLOCAL(descr.0 as *mut _)));
        }
        Ok(take_blob(out))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let secret = b"chiave-segreta-di-prova \x00\x01\xff".to_vec();
        let blob = dpapi_protect(&secret).expect("protect");
        assert_ne!(blob, secret);
        assert_eq!(dpapi_unprotect(&blob).expect("unprotect"), secret);
    }

    #[test]
    fn round_trip_empty() {
        let blob = dpapi_protect(&[]).expect("protect");
        assert!(dpapi_unprotect(&blob).expect("unprotect").is_empty());
    }

    #[test]
    fn garbage_is_rejected() {
        assert!(dpapi_unprotect(b"non e' un blob dpapi").is_err());
    }
}
