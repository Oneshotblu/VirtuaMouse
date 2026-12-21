# Memoria dell'app PC: finestra aperta e poi minimizzata (va nel tray). Uso: measure-mem.ps1 [-Exe path]
param([string]$Exe = "$PSScriptRoot\..\target\release\virtuamouse.exe", [int]$Wait = 10)
Add-Type -Namespace W -Name N -MemberDefinition '[DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);'
$p = Start-Process -FilePath $Exe -PassThru
try {
    function Show($label) {
        $x = Get-Process -Id $p.Id
        "{0,-10} WorkingSet={1,6:N1} MB  Private={2,6:N1} MB" -f $label, ($x.WorkingSet64 / 1MB), ($x.PrivateMemorySize64 / 1MB)
    }
    Start-Sleep -Seconds $Wait
    Show "open"
    # Il watcher del tray vede la finestra minimizzata e la nasconde.
    [void][W.N]::ShowWindow((Get-Process -Id $p.Id).MainWindowHandle, 6)
    Start-Sleep -Seconds $Wait
    Show "tray"
} finally {
    Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
}
