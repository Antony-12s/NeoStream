<#
.SYNOPSIS
  One-command NeoStream release build.

.DESCRIPTION
  1. (optional) bumps version.properties  (-BumpPatch / -BumpMinor / -BumpMajor)
  2. gradlew assembleRelease  (signed with keystore\neostream-release.jks via keystore.properties)
  3. copies NeoStream-v<ver>.apk into .\releases\
  4. writes NeoStream-v<ver>.apk.sha256 next to it (sha256sum format)
  5. runs apksigner verify --print-certs

.EXAMPLE
  .\build-release.ps1              # rebuild current version
  .\build-release.ps1 -BumpPatch   # 1.0.0 -> 1.0.1, then build
#>
[CmdletBinding()]
param(
    [switch]$BumpPatch,
    [switch]$BumpMinor,
    [switch]$BumpMajor,
    [switch]$Clean
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
Set-Location $root

$versionFile = Join-Path $root 'version.properties'
$keystoreProps = Join-Path $root 'keystore.properties'
$releasesDir = Join-Path $root 'releases'
$utf8NoBom = New-Object System.Text.UTF8Encoding $false

function Read-VersionProps {
    $map = @{}
    foreach ($line in [IO.File]::ReadAllLines($versionFile)) {
        if ($line -match '^\s*([A-Z_]+)\s*=\s*(\S+)\s*$') { $map[$Matches[1]] = $Matches[2] }
    }
    return $map
}

if (-not (Test-Path $versionFile)) { throw "version.properties not found at $versionFile" }
if (-not (Test-Path $keystoreProps)) { throw "keystore.properties not found: release APK would be unsigned. Restore keystore\ + keystore.properties from backup." }

$originalVersionText = [IO.File]::ReadAllText($versionFile)
$v = Read-VersionProps
[int]$major = $v['VERSION_MAJOR']; [int]$minor = $v['VERSION_MINOR']; [int]$patch = $v['VERSION_PATCH']

$bumped = $false
if ($BumpMajor) { $major++; $minor = 0; $patch = 0; $bumped = $true }
elseif ($BumpMinor) { $minor++; $patch = 0; $bumped = $true }
elseif ($BumpPatch) { $patch++; $bumped = $true }

if ($minor -gt 99 -or $patch -gt 99) { throw "MINOR/PATCH must be <= 99 for VERSION_CODE = MAJOR*10000 + MINOR*100 + PATCH" }
$versionName = "$major.$minor.$patch"
$versionCode = $major * 10000 + $minor * 100 + $patch
if ($v['VERSION_CODE'] -and -not $bumped) { $versionCode = [int]$v['VERSION_CODE'] }

if ($bumped) {
    $newText = $originalVersionText `
        -replace '(?m)^VERSION_MAJOR=.*$', "VERSION_MAJOR=$major" `
        -replace '(?m)^VERSION_MINOR=.*$', "VERSION_MINOR=$minor" `
        -replace '(?m)^VERSION_PATCH=.*$', "VERSION_PATCH=$patch" `
        -replace '(?m)^VERSION_CODE=.*$', "VERSION_CODE=$versionCode"
    [IO.File]::WriteAllText($versionFile, $newText, $utf8NoBom)
    Write-Host "Version bumped -> $versionName (code $versionCode)" -ForegroundColor Cyan
}

Write-Host "Building NeoStream v$versionName (versionCode $versionCode) ..." -ForegroundColor Cyan
$tasks = @()
if ($Clean) { $tasks += 'clean' }
$tasks += ':app:assembleRelease'
& (Join-Path $root 'gradlew.bat') @tasks --no-daemon
if ($LASTEXITCODE -ne 0) {
    if ($bumped) { [IO.File]::WriteAllText($versionFile, $originalVersionText, $utf8NoBom); Write-Host "Build failed: version.properties restored." -ForegroundColor Yellow }
    throw "assembleRelease failed (exit $LASTEXITCODE)"
}

$apkName = "NeoStream-v$versionName.apk"
$built = Join-Path $root "app\build\outputs\apk\release\$apkName"
if (-not (Test-Path $built)) { throw "Expected output not found: $built" }

New-Item -ItemType Directory -Force $releasesDir | Out-Null
$dest = Join-Path $releasesDir $apkName
Copy-Item $built $dest -Force

$hash = (Get-FileHash $dest -Algorithm SHA256).Hash.ToLowerInvariant()
[IO.File]::WriteAllText("$dest.sha256", "$hash  $apkName`n", $utf8NoBom)

# apksigner from the newest installed build-tools
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
$apksigner = $null
if ($sdk -and (Test-Path (Join-Path $sdk 'build-tools'))) {
    $bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object { [version]($_.Name -replace '[^0-9.].*$', '') } -Descending | Select-Object -First 1
    if ($bt) { $apksigner = Join-Path $bt.FullName 'apksigner.bat' }
}
if ($apksigner -and (Test-Path $apksigner)) {
    Write-Host "`napksigner verify --print-certs:" -ForegroundColor Cyan
    & $apksigner verify --verbose --print-certs $dest
    if ($LASTEXITCODE -ne 0) { throw "apksigner verify FAILED" }
} else {
    Write-Host "apksigner not found (set ANDROID_HOME); signature not verified." -ForegroundColor Yellow
}

$sizeMb = [math]::Round((Get-Item $dest).Length / 1MB, 1)
Write-Host ""
Write-Host "OK  $dest  ($sizeMb MB)" -ForegroundColor Green
Write-Host "OK  $dest.sha256  ($hash)" -ForegroundColor Green
Write-Host "Next: create GitHub release tag v$versionName on iearthmaster98/NeoStream-Releases and upload both files."
