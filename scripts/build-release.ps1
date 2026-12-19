$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    if (-not (Test-Path -LiteralPath 'keystore.properties')) {
        throw 'Signed release requires local keystore.properties.'
    }
    & .\gradlew.bat :app:testDebugUnitTest :app:assembleRelease --console=plain
    if ($LASTEXITCODE -ne 0) { throw 'Tests or release build failed.' }

    $folder = 'app/build/outputs/apk/release'
    $metadata = Get-Content -Raw "$folder/output-metadata.json" | ConvertFrom-Json
    $apk = $metadata.elements[0]
    if ($metadata.elements.Count -ne 1 -or $apk.outputFile -ne 'app-release.apk') {
        throw 'Expected a single signed release APK.'
    }
    $name = "NullSpace-$($apk.versionName)-build$($apk.versionCode)-arm64.apk"
    New-Item -ItemType Directory -Force -Path 'build/releases' | Out-Null
    Copy-Item -LiteralPath "$folder/app-release.apk" -Destination "build/releases/$name"
    Get-FileHash -Algorithm SHA256 -LiteralPath "build/releases/$name"
} finally {
    Pop-Location
}
