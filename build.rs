//! Embeds the application icon (and version metadata) in the Windows executable.

fn main() {
    println!("cargo:rerun-if-changed=assets/icon.ico");

    #[cfg(target_os = "windows")]
    {
        let mut res = winresource::WindowsResource::new();
        res.set_icon("assets/icon.ico");
        res.set("FileDescription", "VirtuaMouse");
        res.set("ProductName", "VirtuaMouse");
        if let Err(err) = res.compile() {
            println!("cargo:warning=could not embed the exe icon: {err}");
        }
    }
}
