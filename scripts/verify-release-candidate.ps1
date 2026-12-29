# Local, read-only gate. Never downloads, installs, signs or executes the APK.
function Test-ReleaseCandidate {
    param(
        [Parameter(Mandatory)][string]$Apk,
        [Parameter(Mandatory)][string]$BuildTools,
        [Parameter(Mandatory)][string]$ReleaseUrl,
        [Parameter(Mandatory)][string]$ExpectedSha256,
        [Parameter(Mandatory)][string]$TrustedSignerSha256,
        [Parameter(Mandatory)][int]$InstalledCode,
        [Parameter(Mandatory)][long]$AvailableBytes,
        [Parameter(Mandatory)][string]$DeviceAbi,
        [Parameter(Mandatory)][bool]$VpnActive,
        [Parameter(Mandatory)][bool]$Cancelled
    )
    $ErrorActionPreference = 'Stop'
    if ($Cancelled) { return 'cancelled' }
    if ($VpnActive) { return 'defer-vpn' }
    if ($DeviceAbi -cne 'arm64-v8a') { return 'abi' }
    if ($ReleaseUrl -cnotmatch '^https://github\.com/Enershinedev/NullSpace/releases/download/v([0-9]+\.[0-9]+\.[0-9]+)/NullSpace-arm64\.apk\z') { return 'origin' }
    $version = $Matches[1]
    $file = Get-Item -LiteralPath $Apk
    if ($file.Name -cne 'NullSpace-arm64.apk' -or $file.Length -le 0) { return 'file' }
    if ($AvailableBytes -lt 3L * $file.Length) { return 'space' }
    if ($ExpectedSha256 -notmatch '^[a-f0-9]{64}\z' -or
        (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash -ne $ExpectedSha256) { return 'hash' }
    if ($TrustedSignerSha256 -notmatch '^[a-f0-9]{64}\z') { return 'pin' }
    $jar = Join-Path $BuildTools 'lib/apksigner.jar'
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $signatures = @(& java -jar $jar verify --verbose --print-certs $file.FullName 2>&1 | ForEach-Object { "$_" })
        $sigExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($sigExit -ne 0) { return 'signature' }
    $ErrorActionPreference = 'Continue'
    try {
        $badging = @(& (Join-Path $BuildTools 'aapt.exe') dump badging $file.FullName 2>&1 | ForEach-Object { "$_" })
        $badgingExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($badgingExit -ne 0) { return 'format' }
    $verdict = Test-ReleaseEvidence $badging $signatures $version $InstalledCode $TrustedSignerSha256
    if ((Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash -ne $ExpectedSha256) { return 'changed' }
    return $verdict
}

function Test-ReleaseEvidence {
    param([string[]]$Badging, [string[]]$Signatures, [string]$Version, [int]$InstalledCode, [string]$Pin)
    $certs = @($Signatures -cmatch '^Signer #\d+ certificate SHA-256 digest: ')
    if ($certs.Count -ne 1 -or $certs[0] -ine "Signer #1 certificate SHA-256 digest: $Pin") { return 'signer' }
    if (!($Signatures -cmatch '^Verified using v[23](\.1)? scheme .*: true$')) { return 'signature' }
    if ($Badging -cmatch '^application-debuggable' -or $Signatures -match 'CN=Android Debug') { return 'debug' }
    if (!($Badging -cmatch "^native-code: 'arm64-v8a'$")) { return 'abi' }
    $package = @($Badging -cmatch '^package: ')
    if ($package.Count -ne 1 -or $package[0] -cnotmatch "^package: name='com\.mirage\.vpn' versionCode='([0-9]+)' versionName='([^']+)'") { return 'package' }
    if ($Matches[2] -cne $Version -or $InstalledCode -le 0 -or [long]$Matches[1] -le $InstalledCode) { return 'version' }
    return 'manual-review'
}
