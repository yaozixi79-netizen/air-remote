$ErrorActionPreference = "Stop"
$WinRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectRoot = Split-Path -Parent $WinRoot
$Python = Join-Path $WinRoot ".venv\Scripts\python.exe"
$DistDir = Join-Path $ProjectRoot "dist"
$BuildDir = Join-Path $WinRoot "build"
$AssetsDir = Join-Path $WinRoot "assets"
$IconPath = Join-Path $AssetsDir "airremote.ico"

New-Item -ItemType Directory -Force -Path $DistDir, $AssetsDir | Out-Null

# Generate crisp multi-resolution ICO from tray icon renderer
& $Python -c "import sys; sys.path.insert(0, r'$WinRoot'); from air_remote.tray import make_icon_image; img = make_icon_image('waiting', 256); img.save(r'$IconPath', format='ICO', sizes=[(256,256),(128,128),(64,64),(48,48),(32,32),(16,16)])"

# Build single-file windowed EXE (no black console window)
& $Python -m PyInstaller `
    --noconfirm `
    --clean `
    --onefile `
    --windowed `
    --name "AirRemote" `
    --icon "$IconPath" `
    --distpath "$DistDir" `
    --workpath "$BuildDir" `
    --specpath "$BuildDir" `
    --exclude-module "pytest" `
    --exclude-module "_pytest" `
    --collect-submodules "cryptography" `
    --hidden-import "pystray._win32" `
    --hidden-import "PIL._tkinter_finder" `
    (Join-Path $WinRoot "main.py")

Write-Host "Built EXE: $(Join-Path $DistDir 'AirRemote.exe')"
