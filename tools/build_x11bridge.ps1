# Cross-compiles native/bridge/neostream_x11bridge.c -> app/src/main/jniLibs/arm64-v8a/libneostream_x11bridge.so
# (aarch64 glibc ELF, PIE) on Windows using the Android NDK clang + a Debian bookworm arm64 sysroot.
# With -WithShim it also builds native/shim/neostream_shim.c -> libneostream_shim.so (LD_PRELOAD, glibc).
#   .\tools\build_x11bridge.ps1 -Sysroot <dir with extracted Debian arm64 debs>
#   .\tools\build_x11bridge.ps1 -Sysroot build\sysroot_dev -X11Include build\x11_inc -X11Lib build\x11_libs -WithShim
# -X11Include / -X11Lib: optional separate X11 headers / libs (default: inside the sysroot).
param(
    [Parameter(Mandatory = $true)][string]$Sysroot,
    [string]$Ndk = "$env:ANDROID_HOME\ndk\28.2.13676358",
    [string]$X11Include = "",
    [string]$X11Lib = "",
    [switch]$WithShim
)
$ErrorActionPreference = "Stop"
$bin = "$Ndk\toolchains\llvm\prebuilt\windows-x86_64\bin"
$root = Split-Path -Parent $PSScriptRoot
$Sysroot = (Resolve-Path $Sysroot).Path
$src = "$root\native\bridge\neostream_x11bridge.c"
$outDir = "$root\app\src\main\jniLibs\arm64-v8a"
$out = "$outDir\libneostream_x11bridge.so"
$lib = "$Sysroot\usr\lib\aarch64-linux-gnu"
# merged-/usr sysroots keep libc.so.6 / ld.so in usr/lib, classic ones in /lib
$libcDir = if (Test-Path "$Sysroot\lib\aarch64-linux-gnu\libc.so.6") { "$Sysroot\lib\aarch64-linux-gnu" } else { $lib }
$x11l = if ($X11Lib) { (Resolve-Path $X11Lib).Path } else { $lib }
$incArgs = @()
if ($X11Include) { $incArgs += @("-isystem", (Resolve-Path $X11Include).Path) }
$incArgs += @("-isystem", "$Sysroot\usr\include\aarch64-linux-gnu", "-isystem", "$Sysroot\usr\include")
$obj = "$env:TEMP\neostream_x11bridge.o"

& "$bin\clang.exe" --target=aarch64-linux-gnu --sysroot="$Sysroot" -std=gnu11 -D_GNU_SOURCE -O2 -Wall -Wextra -fPIE -c `
    @incArgs -o $obj $src
if ($LASTEXITCODE -ne 0) { throw "compile failed" }

& "$bin\ld.lld.exe" -pie --eh-frame-hdr -z relro -z now --hash-style=gnu `
    --dynamic-linker=/lib/ld-linux-aarch64.so.1 -o $out `
    "$lib\Scrt1.o" "$lib\crti.o" $obj `
    "$x11l\libX11.so.6" "$x11l\libXtst.so.6" "$x11l\libXdamage.so.1" "$x11l\libXfixes.so.3" "$x11l\libXext.so.6" `
    "$libcDir\libc.so.6" "$lib\libc_nonshared.a" "$libcDir\ld-linux-aarch64.so.1" `
    "$lib\crtn.o" `
    -rpath-link $libcDir -rpath-link $lib -rpath-link $x11l --allow-shlib-undefined
if ($LASTEXITCODE -ne 0) { throw "link failed" }
& "$bin\llvm-strip.exe" --strip-unneeded $out
Write-Host "Built $out"

if ($WithShim) {
    $sobj = "$env:TEMP\neostream_shim.o"
    $sout = "$outDir\libneostream_shim.so"
    & "$bin\clang.exe" --target=aarch64-linux-gnu --sysroot="$Sysroot" -std=gnu11 -D_GNU_SOURCE -O2 -Wall -Wextra -fPIC -c `
        -isystem "$Sysroot\usr\include\aarch64-linux-gnu" -isystem "$Sysroot\usr\include" `
        -o $sobj "$root\native\shim\neostream_shim.c"
    if ($LASTEXITCODE -ne 0) { throw "shim compile failed" }
    & "$bin\ld.lld.exe" -shared --eh-frame-hdr --hash-style=gnu -soname libneostream_shim.so -o $sout `
        "$lib\crti.o" $sobj "$libcDir\libc.so.6" "$lib\libc_nonshared.a" "$libcDir\ld-linux-aarch64.so.1" "$lib\crtn.o" `
        -rpath-link $libcDir -rpath-link $lib --allow-shlib-undefined
    if ($LASTEXITCODE -ne 0) { throw "shim link failed" }
    & "$bin\llvm-strip.exe" --strip-unneeded $sout
    Write-Host "Built $sout"
}
