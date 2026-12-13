//! Avvio di programmi e icona dei programmi (Quick launch, TASK-21).

use std::ffi::c_void;
use std::io::Cursor;
use std::mem::size_of;
use std::path::Path;

use image::{imageops, ImageFormat, RgbaImage};
use windows::core::{HSTRING, PCWSTR};
use windows::Win32::Foundation::HWND;
use windows::Win32::Graphics::Gdi::{
    DeleteObject, GetDC, GetDIBits, GetObjectW, ReleaseDC, BITMAP, BITMAPINFO, BITMAPINFOHEADER,
    BI_RGB, DIB_RGB_COLORS, HBITMAP,
};
use windows::Win32::Storage::FileSystem::FILE_ATTRIBUTE_NORMAL;
use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_APARTMENTTHREADED};
use windows::Win32::UI::Shell::{
    SHGetFileInfoW, ShellExecuteExW, SEE_MASK_FLAG_NO_UI, SEE_MASK_NOASYNC, SHELLEXECUTEINFOW,
    SHFILEINFOW, SHGFI_ICON, SHGFI_LARGEICON,
};
use windows::Win32::UI::WindowsAndMessaging::{DestroyIcon, GetIconInfo, HICON, ICONINFO, SW_SHOWNORMAL};

/// Lato dell'icona restituita da [`program_icon_png`].
pub const ICON_SIZE: u32 = 64;

/// Inizializza COM per il thread corrente (la shell lo richiede) e lo chiude all'uscita.
struct ComGuard(bool);

impl ComGuard {
    fn new() -> Self {
        // SAFETY: nessun puntatore; S_OK / S_FALSE vanno bilanciati con CoUninitialize, un errore
        // (es. modello diverso gia' scelto dal thread) no.
        ComGuard(unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED) }.is_ok())
    }
}

impl Drop for ComGuard {
    fn drop(&mut self) {
        if self.0 {
            // SAFETY: bilancia la CoInitializeEx riuscita in `new`.
            unsafe { CoUninitialize() };
        }
    }
}

/// Apre `path` ("open": exe, .lnk, documento o cartella) con gli argomenti `args`. Senza finestre
/// di errore di Windows: l'esito torna al chiamante. La cartella di lavoro e' quella del file.
pub fn shell_open(path: &str, args: &str) -> Result<(), String> {
    let path = path.trim();
    if path.is_empty() {
        return Err("No program set".into());
    }
    let _com = ComGuard::new();
    let wpath = HSTRING::from(path);
    let wargs = HSTRING::from(args.trim());
    let dir = Path::new(path)
        .parent()
        .filter(|d| !d.as_os_str().is_empty() && Path::new(path).is_file())
        .map(|d| HSTRING::from(d.as_os_str()));
    let mut info = SHELLEXECUTEINFOW {
        cbSize: size_of::<SHELLEXECUTEINFOW>() as u32,
        fMask: SEE_MASK_FLAG_NO_UI | SEE_MASK_NOASYNC,
        hwnd: HWND::default(),
        lpVerb: windows::core::w!("open"),
        lpFile: PCWSTR(wpath.as_ptr()),
        lpParameters: if args.trim().is_empty() { PCWSTR::null() } else { PCWSTR(wargs.as_ptr()) },
        lpDirectory: dir.as_ref().map_or(PCWSTR::null(), |d| PCWSTR(d.as_ptr())),
        nShow: SW_SHOWNORMAL.0,
        ..Default::default()
    };
    // SAFETY: `info` e' completa e le stringhe puntate (wpath, wargs, dir) vivono fino al ritorno.
    unsafe { ShellExecuteExW(&mut info) }.map_err(|e| e.message().trim().to_string())
}

/// Icona grande del file/programma, ridotta a 64x64 e codificata PNG. `None` se la shell non ne da'.
pub fn program_icon_png(path: &str) -> Option<Vec<u8>> {
    if path.trim().is_empty() {
        return None;
    }
    let _com = ComGuard::new();
    let wpath = HSTRING::from(path.trim());
    let mut sfi = SHFILEINFOW::default();
    // SAFETY: `sfi` e' valida per `size_of::<SHFILEINFOW>()` byte, `wpath` termina con NUL.
    let found = unsafe {
        SHGetFileInfoW(
            &wpath,
            FILE_ATTRIBUTE_NORMAL,
            Some(&mut sfi),
            size_of::<SHFILEINFOW>() as u32,
            SHGFI_ICON | SHGFI_LARGEICON,
        )
    };
    if found == 0 || sfi.hIcon.is_invalid() {
        return None;
    }
    let rgba = icon_rgba(sfi.hIcon);
    // SAFETY: l'icona e' nostra (restituita da SHGetFileInfoW con SHGFI_ICON) e viene distrutta una volta.
    unsafe {
        let _ = DestroyIcon(sfi.hIcon);
    }
    let mut img = rgba?;
    if img.dimensions() != (ICON_SIZE, ICON_SIZE) {
        img = imageops::resize(&img, ICON_SIZE, ICON_SIZE, imageops::FilterType::Lanczos3);
    }
    let mut png = Vec::new();
    img.write_to(&mut Cursor::new(&mut png), ImageFormat::Png).ok()?;
    Some(png)
}

/// Pixel BGRA (dall'alto in basso) di una bitmap `w`x`h`.
fn bitmap_bgra(hbm: HBITMAP, w: i32, h: i32) -> Option<Vec<u8>> {
    let mut bmi = BITMAPINFO {
        bmiHeader: BITMAPINFOHEADER {
            biSize: size_of::<BITMAPINFOHEADER>() as u32,
            biWidth: w,
            biHeight: -h, // negativo = dall'alto in basso
            biPlanes: 1,
            biBitCount: 32,
            biCompression: BI_RGB.0,
            ..Default::default()
        },
        ..Default::default()
    };
    let mut buf = vec![0u8; (w as usize) * (h as usize) * 4];
    // SAFETY: `buf` ha esattamente w*h*4 byte, `bmi` descrive lo stesso formato; la bitmap
    // non e' selezionata in nessun DC (e' di un'icona). Il DC dello schermo e' rilasciato subito.
    let lines = unsafe {
        let hdc = GetDC(None);
        let n = GetDIBits(hdc, hbm, 0, h as u32, Some(buf.as_mut_ptr().cast::<c_void>()), &mut bmi, DIB_RGB_COLORS);
        ReleaseDC(None, hdc);
        n
    };
    (lines == h).then_some(buf)
}

fn icon_rgba(icon: HICON) -> Option<RgbaImage> {
    let mut ii = ICONINFO::default();
    // SAFETY: `ii` e' valida; le due bitmap restituite sono nostre e si cancellano sotto.
    unsafe { GetIconInfo(icon, &mut ii) }.ok()?;
    let image = (|| {
        if ii.hbmColor.is_invalid() {
            return None; // icona monocromatica: non la gestiamo
        }
        let mut bm = BITMAP::default();
        // SAFETY: `bm` e' valida per `size_of::<BITMAP>()` byte.
        let got = unsafe {
            GetObjectW(ii.hbmColor.into(), size_of::<BITMAP>() as i32, Some((&mut bm as *mut BITMAP).cast::<c_void>()))
        };
        let (w, h) = (bm.bmWidth, bm.bmHeight);
        if got == 0 || w <= 0 || h <= 0 || w > 1024 || h > 1024 {
            return None;
        }
        let mut px = bitmap_bgra(ii.hbmColor, w, h)?;
        // Le icone vecchie non hanno alfa: allora la trasparenza sta nella maschera (bianco = trasparente).
        if px.as_chunks::<4>().0.iter().all(|p| p[3] == 0) {
            let mask = if ii.hbmMask.is_invalid() { None } else { bitmap_bgra(ii.hbmMask, w, h) };
            for (i, p) in px.as_chunks_mut::<4>().0.iter_mut().enumerate() {
                let transparent = mask.as_ref().is_some_and(|m| m[i * 4] != 0);
                p[3] = if transparent { 0 } else { 255 };
            }
        }
        for p in px.as_chunks_mut::<4>().0.iter_mut() {
            p.swap(0, 2); // BGRA -> RGBA
        }
        RgbaImage::from_raw(w as u32, h as u32, px)
    })();
    // SAFETY: bitmap create da GetIconInfo, cancellate una sola volta (le null si saltano).
    unsafe {
        if !ii.hbmColor.is_invalid() {
            let _ = DeleteObject(ii.hbmColor.into());
        }
        if !ii.hbmMask.is_invalid() {
            let _ = DeleteObject(ii.hbmMask.into());
        }
    }
    image
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shell_open_reports_errors_without_a_dialog() {
        assert!(shell_open("", "").is_err());
        let err = shell_open(r"C:\definitely\not\here\nothing.exe", "").unwrap_err();
        assert!(!err.is_empty());
    }

    #[test]
    fn icon_of_a_system_program_is_a_64px_png() {
        let root = std::env::var("SystemRoot").unwrap_or_else(|_| r"C:\Windows".into());
        let png = program_icon_png(&format!(r"{root}\System32\notepad.exe")).expect("icon");
        assert_eq!(&png[..8], b"\x89PNG\r\n\x1a\n");
        let img = image::load_from_memory_with_format(&png, ImageFormat::Png).unwrap();
        assert_eq!((img.width(), img.height()), (ICON_SIZE, ICON_SIZE));
        assert!(img.to_rgba8().pixels().any(|p| p.0[3] > 0), "not fully transparent");
        assert!(program_icon_png("").is_none());
    }
}
