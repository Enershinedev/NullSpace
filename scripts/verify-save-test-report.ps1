$ErrorActionPreference = "Stop"

$scriptPath = Join-Path $PSScriptRoot "save-test-report.ps1"
$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("nullspace-report-test-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $tempRoot | Out-Null

function Assert-Eq($expected, $actual, [string]$msg) {
    if ($expected -ne $actual) {
        throw "ASSERT FAILED ($msg): expected='$expected' actual='$actual'"
    }
}

function Invoke-Report([hashtable]$params) {
    $out = & $scriptPath @params
    $line = ($out | Select-Object -Last 1)
    if ($line -notmatch '^Saved report: (.+) \(') {
        throw "Unexpected script output: $line"
    }
    $path = $Matches[1]
    return [pscustomobject]@{
        Path = $path
        Json = (Get-Content -LiteralPath $path -Raw | ConvertFrom-Json)
        Raw  = (Get-Content -LiteralPath $path -Raw)
    }
}

try {
    $outDir = Join-Path $tempRoot "reports"
    $now = (Get-Date).ToUniversalTime()
    $startIso = $now.ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
    $finishIso = $now.AddSeconds(1).ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
    $headA = "1111111111111111111111111111111111111111"
    $headB = "2222222222222222222222222222222222222222"

    # 1) Old XML with new HEAD -> NO_FRESH_XML, valid=false
    $dir1 = Join-Path $tempRoot "case1"
    New-Item -ItemType Directory -Force -Path $dir1 | Out-Null
    $oldXml = Join-Path $dir1 "TEST-Old.xml"
    Set-Content -Path $oldXml -Value '<testsuite name="OldSuite" tests="5" failures="0" errors="0" skipped="0"><testcase classname="Old" name="ok"/></testsuite>' -Encoding UTF8
    (Get-Item $oldXml).LastWriteTimeUtc = $now.AddMinutes(-10)
    $r1 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq "NO_FRESH_XML" $r1.Json.outcome "case1 outcome"
    Assert-Eq $false $r1.Json.validEvidence "case1 valid"
    Assert-Eq 0 $r1.Json.freshXmlCount "case1 freshXml"
    Assert-Eq 1 $r1.Json.staleXmlCount "case1 staleXml"

    # 2) Old + fresh XML together -> counts ONLY fresh XML
    $freshXml = Join-Path $dir1 "TEST-Fresh.xml"
    Set-Content -Path $freshXml -Value '<testsuites tests="99"><testsuite name="FreshSuite" tests="3" failures="0" errors="0" skipped="0"><testcase classname="Fresh" name="t1"/></testsuite></testsuites>' -Encoding UTF8
    (Get-Item $freshXml).LastWriteTimeUtc = $now.AddSeconds(1)
    $r2 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq "PASSED" $r2.Json.outcome "case2 outcome"
    Assert-Eq 3 $r2.Json.tests "case2 tests (no testsuites double count)"
    Assert-Eq 1 $r2.Json.freshXmlCount "case2 freshXml"
    Assert-Eq 1 $r2.Json.staleXmlCount "case2 staleXml"

    # 3) HEAD changed mid-run via overrides (without switching Git) -> UNBOUND_HEAD_CHANGED
    $r3 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headB
    }
    Assert-Eq "UNBOUND_HEAD_CHANGED" $r3.Json.outcome "case3 outcome"
    Assert-Eq $false $r3.Json.headConsistent "case3 headConsistent"
    Assert-Eq $false $r3.Json.validEvidence "case3 valid"

    # 4) Missing XML dir / no executed tests -> MISSING_XML_DIR, never 0 failures PASS
    $r4 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = (Join-Path $tempRoot "nope"); OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq "MISSING_XML_DIR" $r4.Json.outcome "case4 outcome"
    Assert-Eq $false $r4.Json.validEvidence "case4 valid"

    # 5) Two builds within the same second -> two distinct report files, no overwrite
    $r5a = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso; RunId = "same"
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    $r5b = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso; RunId = "same"
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq $true ($r5a.Path -ne $r5b.Path) "case5 unique file paths in same second"
    Assert-Eq $true ((Test-Path $r5a.Path) -and (Test-Path $r5b.Path)) "case5 both files exist"

    # 6) Malformed XML -> MALFORMED_XML, valid=false
    $dir6 = Join-Path $tempRoot "case6"
    New-Item -ItemType Directory -Force -Path $dir6 | Out-Null
    $badXml = Join-Path $dir6 "TEST-Broken.xml"
    Set-Content -Path $badXml -Value '<testsuite name="Broken" tests="1"><broken' -Encoding UTF8
    (Get-Item $badXml).LastWriteTimeUtc = $now.AddSeconds(1)
    $r6 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir6; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq "MALFORMED_XML" $r6.Json.outcome "case6 outcome"
    Assert-Eq 1 $r6.Json.malformedXmlCount "case6 malformedXmlCount"
    Assert-Eq $false $r6.Json.validEvidence "case6 valid"

    # 7) Failed + skipped test with secret in exception body -> TESTS_FAILED, secret NEVER in JSON
    $dir7 = Join-Path $tempRoot "case7"
    New-Item -ItemType Directory -Force -Path $dir7 | Out-Null
    $failXml = Join-Path $dir7 "TEST-FailSkip.xml"
    Set-Content -Path $failXml -Value '<testsuite name="FailSkip" tests="3" failures="1" errors="0" skipped="1"><testcase classname="C" name="pass"/><testcase classname="C" name="fail"><failure message="Bearer SUPER_SECRET_TOKEN_12345">stack with 203.0.113.55</failure></testcase><testcase classname="C" name="skip"><skipped message="stand disabled"/></testcase></testsuite>' -Encoding UTF8
    (Get-Item $failXml).LastWriteTimeUtc = $now.AddSeconds(1)
    $r7 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir7; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq "TESTS_FAILED" $r7.Json.outcome "case7 outcome"
    Assert-Eq 1 $r7.Json.passed "case7 passed"
    Assert-Eq 1 $r7.Json.failures "case7 failures"
    Assert-Eq 1 $r7.Json.skipped "case7 skipped"
    Assert-Eq $false ($r7.Raw.Contains("SUPER_SECRET_TOKEN_12345")) "case7 no secret body in report"
    Assert-Eq $false ($r7.Raw.Contains("203.0.113.55")) "case7 no address in report"

    # 8) Mixed JVM/Android variant -> INVALID_MIXED_VARIANT
    $r8 = Invoke-Report @{
        Variant = "isolatedDebug-androidTest"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq "INVALID_MIXED_VARIANT" $r8.Json.outcome "case8 outcome"
    Assert-Eq $false $r8.Json.validEvidence "case8 valid"

    # 9) Dirty tracked input or untracked build input -> validEvidence=false
    $r9 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "EXECUTED"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
        UntrackedBuildInputsOverride = @("app/src/androidTest/java/com/mirage/vpn/vpn/DeviceRecoveryCheck.kt")
    }
    Assert-Eq $false $r9.Json.validEvidence "case9 valid with untracked build input"
    Assert-Eq $true ($r9.Json.provenanceIssues -contains "UNTRACKED_BUILD_INPUTS_PRESENT") "case9 provenance issue"

    # 10) Android build-only vs Android run with unverified installed APK origin
    $fakeApk = Join-Path $tempRoot "app-isolatedDebug-androidTest.apk"
    Set-Content -Path $fakeApk -Value "synthetic-apk-bytes" -Encoding ASCII
    $r10build = Invoke-Report @{
        Variant = "isolatedDebug-androidTest-build"; SuiteKind = "android-build-only"; TaskStatus = "BUILD_ONLY"
        OutDir = $outDir; ApkPaths = @($fakeApk)
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq $false $r10build.Json.executed "case10 build-only executed=false"
    Assert-Eq "BUILD_ONLY_NOT_EXECUTED" $r10build.Json.outcome "case10 build-only outcome"
    Assert-Eq $false $r10build.Json.apkArtifacts[0].installedInstanceVerified "case10 local APK does not prove installed binary"

    $r10run = Invoke-Report @{
        Variant = "isolatedDebug-androidTest-run"; SuiteKind = "android-run"; TaskStatus = "EXECUTED"
        XmlDir = $dir1; OutDir = $outDir; ApkPaths = @($fakeApk)
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq $false $r10run.Json.validEvidence "case10 android-run without verified installed APK is not validEvidence"
    Assert-Eq $true ($r10run.Json.provenanceIssues -contains "INSTALLED_APK_ORIGIN_UNVERIFIED") "case10 unverified installed APK issue"

    # 11) UP-TO-DATE / FROM-CACHE explicitly distinguished from fresh EXECUTED
    $r11 = Invoke-Report @{
        Variant = "debug-jvm"; SuiteKind = "jvm"; TaskStatus = "UP-TO-DATE"; XmlDir = $dir1; OutDir = $outDir
        StartedAtUtc = $startIso; FinishedAtUtc = $finishIso
        UseOverridesForTest = $true; StartHeadOverride = $headA; EndHeadOverride = $headA
    }
    Assert-Eq "UP_TO_DATE_NO_FRESH_RUN" $r11.Json.outcome "case11 UP-TO-DATE outcome"
    Assert-Eq $false $r11.Json.executed "case11 UP-TO-DATE executed=false"

    Write-Output "ALL 11 SYNTHETIC POWERSHELL REPORT CASES PASSED"
} finally {
    if (Test-Path -LiteralPath $tempRoot) {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
