# Builds:
#   1. C:\projects\helmlink\HelmLink-Launcher.exe        (One-Point GUI Launcher)
#   2. C:\projects\helmlink\dist\HelmLink-Setup-1.0.0-x64.exe (FitGirl-style UAC GUI Installer)

$ErrorActionPreference = 'Stop'
$root = 'C:\projects\helmlink'
$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$icon = Join-Path $root 'desktop\build\icon.ico'
$manifest = Join-Path $root 'installer\app.manifest'
$distDir = Join-Path $root 'dist'
$stageDir = Join-Path $root 'installer\_stage'
$payloadZip = Join-Path $root 'installer\payload.zip'

if (-not (Test-Path $csc)) { throw "C# compiler not found at $csc" }
New-Item -ItemType Directory -Force -Path $distDir | Out-Null

Write-Host '[1/5] Bundling Web UI & checking Desktop win-unpacked...'
node (Join-Path $root 'desktop\scripts\copy-web.mjs')
$unpacked = Join-Path $root 'desktop\dist\win-unpacked'
if (-not (Test-Path (Join-Path $unpacked 'HelmLink.exe'))) {
    Set-Location (Join-Path $root 'desktop')
    npx electron-builder --win dir --x64 --publish never
}

Write-Host '[2/5] Compiling One-Point GUI Launcher (HelmLink-Launcher.exe)...'
$launcherOut = Join-Path $root 'installer\HelmLink-Launcher.exe'
& $csc /nologo /target:winexe /platform:x64 /optimize+ `
    /win32icon:$icon `
    /out:$launcherOut `
    /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Net.Http.dll `
    (Join-Path $root 'launcher\HelmLinkLauncher.cs')
if ($LASTEXITCODE -ne 0) { throw 'Failed to compile HelmLink-Launcher.exe' }

Write-Host '[3/5] Compiling UAC GUI Uninstaller (Uninstall HelmLink.exe)...'
$uninstOut = Join-Path $root 'installer\Uninstall HelmLink.exe'
& $csc /nologo /target:winexe /platform:x64 /optimize+ `
    /win32icon:$icon `
    /win32manifest:$manifest `
    /out:$uninstOut `
    /r:System.Windows.Forms.dll /r:System.Drawing.dll `
    (Join-Path $root 'installer\HelmLinkUninstall.cs')
if ($LASTEXITCODE -ne 0) { throw 'Failed to compile Uninstall HelmLink.exe' }

Write-Host '[4/5] Staging and compressing self-contained payload.zip...'
if (Test-Path $stageDir) { Remove-Item -Recurse -Force $stageDir }
if (Test-Path $payloadZip) { Remove-Item -Force $payloadZip }
New-Item -ItemType Directory -Force -Path "$stageDir\server", "$stageDir\web", "$stageDir\desktop-app", "$stageDir\runtime" | Out-Null

Copy-Item -Force $launcherOut (Join-Path $stageDir 'HelmLink-Launcher.exe')
Copy-Item -Force $uninstOut (Join-Path $stageDir 'Uninstall HelmLink.exe')
Copy-Item -Force $icon (Join-Path $stageDir 'icon.ico')
Copy-Item -Force (Join-Path $root 'README.md') (Join-Path $stageDir 'README.md')

# Bundle Node.js runtime so installed PC doesn't require Node on PATH
$nodeExe = (Get-Command node).Source
Copy-Item -Force $nodeExe (Join-Path $stageDir 'runtime\node.exe')

# Copy server (src + package.json + node_modules, excluding tests/data)
Copy-Item -Recurse -Force (Join-Path $root 'server\src') (Join-Path $stageDir 'server\src')
Copy-Item -Force (Join-Path $root 'server\package.json') (Join-Path $stageDir 'server\package.json')
Copy-Item -Recurse -Force (Join-Path $root 'server\node_modules') (Join-Path $stageDir 'server\node_modules')

# Copy web UI (excluding test folder)
Get-ChildItem -Path (Join-Path $root 'web') | Where-Object { $_.Name -ne 'test' } | ForEach-Object {
    Copy-Item -Recurse -Force $_.FullName (Join-Path $stageDir "web\$($_.Name)")
}

# Copy standalone Electron Desktop host app
Copy-Item -Recurse -Force "$unpacked\*" (Join-Path $stageDir 'desktop-app')

Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::CreateFromDirectory($stageDir, $payloadZip, [System.IO.Compression.CompressionLevel]::Optimal, $false)
$zipMb = [math]::Round((Get-Item $payloadZip).Length / 1MB, 1)
Write-Host "      Created payload.zip ($zipMb MB)"

Write-Host '[5/5] Compiling FitGirl-style UAC Setup Wizard (HelmLink-Setup-1.0.0-x64.exe)...'
$setupOut = Join-Path $distDir 'HelmLink-Setup-1.0.0-x64.exe'
& $csc /nologo /target:winexe /platform:x64 /optimize+ `
    /win32icon:$icon `
    /win32manifest:$manifest `
    /resource:"$payloadZip,HelmLink.payload.zip" `
    /out:$setupOut `
    /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.IO.Compression.dll /r:System.IO.Compression.FileSystem.dll /r:Microsoft.CSharp.dll `
    (Join-Path $root 'installer\HelmLinkSetup.cs')
if ($LASTEXITCODE -ne 0) { throw 'Failed to compile HelmLink-Setup-1.0.0-x64.exe' }

# Clean temporary stage folder & zip (already embedded in Setup exe)
Remove-Item -Recurse -Force $stageDir
Remove-Item -Force $payloadZip

$setupMb = [math]::Round((Get-Item $setupOut).Length / 1MB, 1)
$launchKb = [math]::Round((Get-Item $launcherOut).Length / 1KB, 1)
Write-Host ""
Write-Host "SUCCESS!"
Write-Host "  One-Point Launcher : $launcherOut ($launchKb KB)"
Write-Host "  Windows Installer  : $setupOut ($setupMb MB)"
