param(
    [string]$SdkDir = "C:\Android\Sdk",
    [string]$NdkVersion = ""
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$srcFile = Join-Path $repoRoot "app\src\main\cpp\hy2_guard.c"
$outFile = Join-Path $repoRoot "app\src\main\jniLibs\arm64-v8a\libhy2guard.so"

if (-not (Test-Path $srcFile)) {
    throw "Source file not found: $srcFile"
}

$ndkRoot = Join-Path $SdkDir "ndk"
if (-not (Test-Path $ndkRoot)) {
    throw "Android NDK directory not found: $ndkRoot"
}

if ([string]::IsNullOrWhiteSpace($NdkVersion)) {
    $selected = Get-ChildItem -Path $ndkRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if ($null -eq $selected) {
        throw "No NDK versions installed under $ndkRoot"
    }
    $ndkDir = $selected.FullName
} else {
    $ndkDir = Join-Path $ndkRoot $NdkVersion
    if (-not (Test-Path $ndkDir)) {
        throw "Requested NDK version not found: $ndkDir"
    }
}

$toolchainBin = Join-Path $ndkDir "toolchains\llvm\prebuilt\windows-x86_64\bin"
$clang = Join-Path $toolchainBin "aarch64-linux-android29-clang.cmd"
$strip = Join-Path $toolchainBin "llvm-strip.exe"

if (-not (Test-Path $clang)) {
    throw "NDK clang wrapper not found: $clang"
}

$outDir = Split-Path -Parent $outFile
if (-not (Test-Path $outDir)) {
    New-Item -ItemType Directory -Path $outDir -Force | Out-Null
}

$clangArgs = @(
    "-O2",
    "-fPIE",
    "-pie",
    "-fstack-protector-strong",
    "-D_FORTIFY_SOURCE=2",
    "-Wl,-z,relro,-z,now",
    "-Wl,-z,noexecstack",
    "-Wl,-z,max-page-size=16384",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-o", $outFile,
    $srcFile
)
& $clang @clangArgs

if ($LASTEXITCODE -ne 0) {
    throw "Compilation failed with exit code $LASTEXITCODE"
}

if (Test-Path $strip) {
    & $strip --strip-all $outFile
    if ($LASTEXITCODE -ne 0) {
        throw "llvm-strip failed with exit code $LASTEXITCODE"
    }
}

$hash = (Get-FileHash -Path $outFile -Algorithm SHA256).Hash.ToLowerInvariant()
$size = (Get-Item $outFile).Length
Write-Output "Built: $outFile ($size bytes)"
Write-Output "SHA-256: $hash"
