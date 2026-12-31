param(
    [string[]]$Abis = @("arm64-v8a"),
    [int]$ApiLevel = 26,
    [string]$NdkPath = "",
    [string]$LocalTinyAsrPath = ""
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Resolve-Path (Join-Path $ScriptDir "..")
$BundleDir = Join-Path $RepoRoot "rust-bundle"
$PrebuiltRoot = Join-Path $RepoRoot "tinyasr-android\src\main\cpp\prebuilt"
$IncludeDir = Join-Path $RepoRoot "tinyasr-android\src\main\cpp\include"

$CargoBin = Join-Path $env:USERPROFILE ".cargo\bin"
if ((Test-Path $CargoBin) -and ($env:PATH -notlike "*$CargoBin*")) {
    $env:PATH = "$CargoBin;$env:PATH"
}

if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) {
    throw "cargo not found. Install Rust (>= 1.85, edition 2024) via rustup first."
}

if ([string]::IsNullOrWhiteSpace($NdkPath)) {
    if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) {
        $NdkPath = $env:ANDROID_NDK_HOME
    } elseif ($env:ANDROID_HOME -and (Test-Path (Join-Path $env:ANDROID_HOME "ndk"))) {
        $LatestNdk = Get-ChildItem (Join-Path $env:ANDROID_HOME "ndk") -Directory | Sort-Object Name -Descending | Select-Object -First 1
        if ($LatestNdk) { $NdkPath = $LatestNdk.FullName }
    } else {
        $LocalProps = Join-Path $RepoRoot "local.properties"
        if (Test-Path $LocalProps) {
            $SdkLine = Get-Content $LocalProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
            if ($SdkLine) {
                $SdkDir = ($SdkLine -replace '^sdk\.dir=', '') -replace '\\\\', '\' -replace '\\:', ':'
                $NdkRoot = Join-Path $SdkDir "ndk"
                if (Test-Path $NdkRoot) {
                    $LatestNdk = Get-ChildItem $NdkRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1
                    if ($LatestNdk) { $NdkPath = $LatestNdk.FullName }
                }
            }
        }
    }
}

if ([string]::IsNullOrWhiteSpace($NdkPath) -or -not (Test-Path $NdkPath)) {
    throw "Android NDK not found. Set ANDROID_NDK_HOME or pass -NdkPath."
}

$ToolchainBin = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\bin"
$Lld = Join-Path $ToolchainBin "ld.lld.exe"
$Objcopy = Join-Path $ToolchainBin "llvm-objcopy.exe"
$Ar = Join-Path $ToolchainBin "llvm-ar.exe"

foreach ($tool in @($Lld, $Objcopy, $Ar)) {
    if (-not (Test-Path $tool)) { throw "Required NDK tool missing: $tool" }
}

$CargoArgs = @("build", "--lib", "--release")
$RemapFlags = @("--remap-path-prefix=$RepoRoot=tinyasr-android")
if ($env:USERPROFILE) {
    $RemapFlags += "--remap-path-prefix=$($env:USERPROFILE)=~"
}
$TempManifestDir = $null
if (-not [string]::IsNullOrWhiteSpace($LocalTinyAsrPath)) {
    $ResolvedUpstream = (Resolve-Path $LocalTinyAsrPath).Path
    $SlashUpstream = $ResolvedUpstream.Replace('\', '/')
    $SlashLibRs = (Join-Path $BundleDir "src\lib.rs").Replace('\', '/')
    $TempManifestDir = Join-Path ([System.IO.Path]::GetTempPath()) "tinyasr-android-build-$PID"
    New-Item -ItemType Directory -Force -Path $TempManifestDir | Out-Null
    $TempManifest = Join-Path $TempManifestDir "Cargo.toml"
    Set-Content -Path $TempManifest -Encoding UTF8 -Value @"
[package]
name = "tinyasr_android_bundle"
version = "0.1.0"
edition = "2024"
publish = false

[workspace]

[lib]
crate-type = ["staticlib"]
path = "$SlashLibRs"

[dependencies]
tinyasr = { path = "$SlashUpstream", default-features = false, features = ["std", "c-api"] }

[profile.release]
opt-level = 3
codegen-units = 1
lto = "thin"
panic = "abort"
debug = false
incremental = false
"@
    $CargoArgs += @("--manifest-path", $TempManifest, "--target-dir", (Join-Path $BundleDir "target"))
    $RemapFlags += "--remap-path-prefix=$ResolvedUpstream=tinyasr"
    $RemapFlags += "--remap-path-prefix=$TempManifestDir=tinyasr-android"
}

Write-Host "Building TinyASR + TinyLID Android Rust bundle"
Write-Host "  rustc: $(rustc --version)"
Write-Host "  NDK:   $NdkPath"
Write-Host "  ABIs:  $($Abis -join ', ')"

Push-Location $BundleDir
try {
    foreach ($abi in $Abis) {
        switch ($abi) {
            "arm64-v8a" {
                $rustTarget = "aarch64-linux-android"
                $clangTriple = "aarch64-linux-android"
                $extraRustFlags = ""
            }
            "x86_64" {
                $rustTarget = "x86_64-linux-android"
                $clangTriple = "x86_64-linux-android"
                $extraRustFlags = ""
            }
            "armeabi-v7a" {
                $rustTarget = "armv7-linux-androideabi"
                $clangTriple = "armv7a-linux-androideabi"
                $extraRustFlags = "-Ctarget-feature=+neon"
            }
            default { throw "Unsupported ABI: $abi" }
        }

        $clang = Join-Path $ToolchainBin "${clangTriple}${ApiLevel}-clang.cmd"
        if (-not (Test-Path $clang)) { throw "Clang wrapper not found: $clang" }

        $targetEnvKey = $rustTarget.ToUpperInvariant().Replace("-", "_")
        $targetCcKey = $rustTarget.Replace("-", "_")

        Set-Item -Path "Env:CARGO_TARGET_${targetEnvKey}_LINKER" -Value $clang
        Set-Item -Path "Env:CC_${targetCcKey}" -Value $clang
        Set-Item -Path "Env:AR_${targetCcKey}" -Value $Ar
        $env:CARGO_INCREMENTAL = "0"
        $env:RUSTFLAGS = ("-Cdebuginfo=0 " + ($RemapFlags -join " ") + " " + $extraRustFlags).Trim()

        Write-Host "`n==> Compiling $abi ($rustTarget)..."
        & cargo @CargoArgs --target $rustTarget
        if ($LASTEXITCODE -ne 0) { throw "cargo build failed for $abi ($rustTarget)" }

        $rawArchive = Join-Path $BundleDir "target\$rustTarget\release\libtinyasr_android_bundle.a"
        $prelinked = Join-Path $BundleDir "target\$rustTarget\release\tinyasr_bundle.o"

        & $Lld -r --whole-archive $rawArchive -o $prelinked
        if ($LASTEXITCODE -ne 0) { throw "ld.lld failed for $abi" }

        & $Objcopy --wildcard `
            --keep-global-symbol=tinyasr_* `
            --keep-global-symbol=tinylid_* `
            $prelinked
        if ($LASTEXITCODE -ne 0) { throw "llvm-objcopy failed for $abi" }

        $abiOutDir = Join-Path $PrebuiltRoot $abi
        New-Item -ItemType Directory -Force -Path $abiOutDir | Out-Null
        $outArchive = Join-Path $abiOutDir "libtinyasr_bundle.a"
        if (Test-Path $outArchive) { Remove-Item -Force $outArchive }

        & $Ar rc $outArchive $prelinked
        if ($LASTEXITCODE -ne 0) { throw "llvm-ar failed for $abi" }

        $sizeKb = [Math]::Round((Get-Item $outArchive).Length / 1KB, 1)
        Write-Host "Wrote $outArchive ($sizeKb KB)"
    }
} finally {
    Pop-Location
    if ($TempManifestDir -and (Test-Path $TempManifestDir)) {
        Remove-Item -Recurse -Force $TempManifestDir -ErrorAction SilentlyContinue
    }
}

if (-not [string]::IsNullOrWhiteSpace($LocalTinyAsrPath)) {
    $ResolvedUpstream = (Resolve-Path $LocalTinyAsrPath).Path
    New-Item -ItemType Directory -Force -Path $IncludeDir | Out-Null
    Copy-Item -Force (Join-Path $ResolvedUpstream "include\tinyasr.h") (Join-Path $IncludeDir "tinyasr.h")
    Copy-Item -Force (Join-Path $ResolvedUpstream "include\tinylid.h") (Join-Path $IncludeDir "tinylid.h")
    Write-Host "Copied C headers to $IncludeDir"
}
