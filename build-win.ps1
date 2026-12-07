param(
    [switch]$Installer
)

$ErrorActionPreference = "Stop"
Set-Location -Path $PSScriptRoot

$Version = "5.3.0"

Write-Host "[1/5] Compiling Java 21 shaded JAR & test classes..."
& mvn -DskipTests clean test-compile package
if ($LASTEXITCODE -ne 0) { throw "Maven build failed with exit code $LASTEXITCODE" }

Write-Host "[2/5] Running unit tests..."
& java "-Djava.awt.headless=true" -cp "target/test-classes;target/alpha-bsc-monitor-$Version.jar" AlphaDeskTest
if ($LASTEXITCODE -ne 0) { throw "Unit tests failed with exit code $LASTEXITCODE" }

Write-Host "[3/5] Generating Windows .ico application icon..."
New-Item -ItemType Directory -Force -Path "target/app-input", "target/dist", "target/icons" | Out-Null
& java "-Djava.awt.headless=true" -cp "target/alpha-bsc-monitor-$Version.jar" AlphaMonitor --export-icons "target/icons"
if ($LASTEXITCODE -ne 0) { throw "Icon export failed" }

Copy-Item -Force "target/alpha-bsc-monitor-$Version.jar" "target/app-input/"

Write-Host "[4/5] Building Windows x64 Portable App-Image (with embedded Java 21 runtime)..."
$AppImageDir = "target/dist/AlphaDesk"
if (Test-Path $AppImageDir) { Remove-Item -Recurse -Force $AppImageDir }

& jpackage `
    --type app-image `
    --name "AlphaDesk" `
    --app-version $Version `
    --vendor "AlphaDesk" `
    --description "AlphaDesk - All-Chain Perpetual Futures & BSC On-Chain Terminal" `
    --icon "target/icons/AlphaDesk.ico" `
    --input "target/app-input" `
    --main-jar "alpha-bsc-monitor-$Version.jar" `
    --main-class AlphaMonitor `
    --java-options "-Dfile.encoding=UTF-8" `
    --dest "target/dist"
if ($LASTEXITCODE -ne 0) { throw "jpackage app-image failed" }

$PortableZip = "target/dist/AlphaDesk-v$Version-Windows-x64-Portable.zip"
if (Test-Path $PortableZip) { Remove-Item -Force $PortableZip }
Compress-Archive -Path "target/dist/AlphaDesk" -DestinationPath $PortableZip -Force
Write-Host "Created Portable ZIP: $PortableZip"

$HasWix = (Get-Command "candle.exe" -ErrorAction SilentlyContinue) -or (Get-Command "wix.exe" -ErrorAction SilentlyContinue)
if ($Installer -or $HasWix) {
    Write-Host "[5/5] Building Windows x64 Setup.exe Installer..."
    New-Item -ItemType Directory -Force -Path "target/installer" | Out-Null
    & jpackage `
        --type exe `
        --name "AlphaDesk" `
        --app-version $Version `
        --vendor "AlphaDesk" `
        --description "AlphaDesk - All-Chain Perpetual Futures & BSC On-Chain Terminal" `
        --icon "target/icons/AlphaDesk.ico" `
        --app-image "target/dist/AlphaDesk" `
        --win-shortcut `
        --win-menu `
        --win-dir-chooser `
        --dest "target/installer"
    if ($LASTEXITCODE -ne 0) { throw "jpackage exe installer failed" }

    $BuiltExe = Get-ChildItem -Path "target/installer/*.exe" | Select-Object -First 1
    if ($BuiltExe) {
        $SetupTarget = "target/dist/AlphaDesk-v$Version-Windows-x64-Setup.exe"
        Move-Item -Force $BuiltExe.FullName $SetupTarget
        Write-Host "Created Windows Setup Installer: $SetupTarget"
    }
} else {
    Write-Host "[5/5] WiX Toolset not detected; skipped .exe installer (Portable ZIP is ready to run!)."
}

Write-Host "Done!"
