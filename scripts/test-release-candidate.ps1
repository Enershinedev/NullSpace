param([Parameter(Mandatory)][string]$BuildTools)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/verify-release-candidate.ps1"
$pin = 'b' * 64
$signature = @("Signer #1 certificate SHA-256 digest: $pin", "Verified using v3 scheme (APK Signature Scheme v3): true")
$manifest = @("package: name='com.mirage.vpn' versionCode='17' versionName='1.1.0'", "native-code: 'arm64-v8a'")
function Assert-Gate($actual, $expected) {
    if ($actual -ne $expected) { throw "Expected $expected, found $actual" }
}
Assert-Gate (Test-ReleaseEvidence $manifest $signature '1.1.0' 16 $pin) 'manual-review'
Assert-Gate (Test-ReleaseEvidence $manifest $signature '1.1.0' 17 $pin) 'version'
Assert-Gate (Test-ReleaseEvidence $manifest $signature '1.1.0' 16 ('c' * 64)) 'signer'
Assert-Gate (Test-ReleaseEvidence ($manifest + 'application-debuggable') $signature '1.1.0' 16 $pin) 'debug'
Assert-Gate (Test-ReleaseEvidence ($manifest -replace 'arm64-v8a','x86') $signature '1.1.0' 16 $pin) 'abi'
Assert-Gate (Test-ReleaseEvidence ($manifest -replace 'mirage','different') $signature '1.1.0' 16 $pin) 'package'
$folder = Join-Path (Get-Location).Path ([guid]::NewGuid().ToString())
$sample = Join-Path $folder 'NullSpace-arm64.apk'
New-Item -ItemType Directory -Path $folder | Out-Null
try {
    [System.IO.File]::WriteAllText($sample, 'not an apk')
    $params = @{
        Apk = $sample
        BuildTools = $BuildTools
        ReleaseUrl = 'https://github.com/Enershinedev/NullSpace/releases/download/v1.1.0/NullSpace-arm64.apk'
        ExpectedSha256 = 'a' * 64
        TrustedSignerSha256 = $pin
        InstalledCode = 16
        AvailableBytes = 100000000
        DeviceAbi = 'arm64-v8a'
        VpnActive = $false
        Cancelled = $false
    }
    Assert-Gate (Test-ReleaseCandidate @params) 'hash'
    $params.ExpectedSha256 = (Get-FileHash -LiteralPath $sample).Hash
    Assert-Gate (Test-ReleaseCandidate @params) 'signature'
    $params.AvailableBytes = 0
    Assert-Gate (Test-ReleaseCandidate @params) 'space'
    $params.ReleaseUrl = 'https://example.org/NullSpace-arm64.apk'
    Assert-Gate (Test-ReleaseCandidate @params) 'origin'
    $params.VpnActive = $true
    Assert-Gate (Test-ReleaseCandidate @params) 'defer-vpn'
    $params.Cancelled = $true
    Assert-Gate (Test-ReleaseCandidate @params) 'cancelled'
    'PASS 12'
} finally {
    Remove-Item -LiteralPath $sample -Force
    Remove-Item -LiteralPath $folder
}
