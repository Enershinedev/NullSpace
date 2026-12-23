param(
    [Parameter(Mandatory = $true)]
    [string]$Variant,

    [ValidateSet("jvm", "android-build-only", "android-run")]
    [string]$SuiteKind = "jvm",

    [ValidateSet("EXECUTED", "UP-TO-DATE", "FROM-CACHE", "SKIPPED", "BUILD_ONLY", "NOT_RUN", "FAILED")]
    [string]$TaskStatus = "EXECUTED",

    [string]$XmlDir = "",

    [int]$ExitCode = 0,

    [string]$RunId = "",

    [string]$StartedAtUtc = "",

    [string]$FinishedAtUtc = "",

    [double]$ClockSkewSeconds = 2.0,

    [string]$OutDir = "build/local/test-reports",

    [string[]]$ApkPaths = @(),

    [switch]$InstalledInstanceVerified,

    [string]$Label = "",

    # Optional test-only overrides so provenance mismatch can be verified without switching Git.
    [string]$StartHeadOverride = "",
    [string]$EndHeadOverride = "",
    [string]$TrackedDirtyOverride = "",
    [string[]]$UntrackedBuildInputsOverride = $null,
    [switch]$UseOverridesForTest
)

$ErrorActionPreference = "Stop"

function Get-GitFullHead {
    $h = (& git rev-parse HEAD 2>$null)
    if ($LASTEXITCODE -ne 0 -or -not $h) { return "unknown" }
    return $h.Trim()
}

function Get-GitWorkingTreeState {
    $lines = @(& git status --porcelain=v1 --untracked-files=all 2>$null)
    $trackedDirty = $false
    $untrackedBuildInputs = @()
    foreach ($line in $lines) {
        if (-not $line -or $line.Length -lt 4) { continue }
        $xy = $line.Substring(0, 2)
        $path = $line.Substring(3).Trim()
        if ($xy -eq "??") {
            if ($path -match '^(app/src/|app/build\.gradle\.kts|build\.gradle\.kts|settings\.gradle\.kts|gradle/|version\.properties)') {
                $untrackedBuildInputs += $path
            }
        } else {
            $trackedDirty = $true
        }
    }
    return [pscustomobject]@{
        TrackedDirty         = $trackedDirty
        UntrackedBuildInputs = $untrackedBuildInputs
    }
}

function Parse-UtcOrNow([string]$raw, [datetime]$fallback) {
    if ([string]::IsNullOrWhiteSpace($raw)) { return $fallback }
    $dto = [datetimeoffset]::Parse($raw, [System.Globalization.CultureInfo]::InvariantCulture, [System.Globalization.DateTimeStyles]::AssumeUniversal)
    return $dto.UtcDateTime
}

$nowUtc = (Get-Date).ToUniversalTime()
$startUtc = Parse-UtcOrNow $StartedAtUtc $nowUtc
$finishUtc = Parse-UtcOrNow $FinishedAtUtc (Get-Date).ToUniversalTime()

if ([string]::IsNullOrWhiteSpace($RunId)) {
    $RunId = [guid]::NewGuid().ToString("N").Substring(0, 12)
}

if ($UseOverridesForTest) {
    $startHead = if ($StartHeadOverride) { $StartHeadOverride.Trim() } else { Get-GitFullHead }
    $endHead = if ($EndHeadOverride) { $EndHeadOverride.Trim() } else { $startHead }
    $trackedDirty = if ($TrackedDirtyOverride -ne "") { $TrackedDirtyOverride.Equals("true", [System.StringComparison]::OrdinalIgnoreCase) } else { $false }
    $untrackedInputs = if ($null -ne $UntrackedBuildInputsOverride) { @($UntrackedBuildInputsOverride) } else { @() }
} else {
    $startHead = if ($StartHeadOverride) { $StartHeadOverride.Trim() } else { Get-GitFullHead }
    $endHead = Get-GitFullHead
    $wt = Get-GitWorkingTreeState
    $trackedDirty = $wt.TrackedDirty
    $untrackedInputs = @($wt.UntrackedBuildInputs)
}

$shortHead = if ($startHead.Length -ge 7) { $startHead.Substring(0, 7) } else { $startHead }
$safeVariant = ($Variant -replace '[^a-zA-Z0-9._-]', '_')
$safeLabel = if ($Label) { ($Label -replace '[^a-zA-Z0-9._-]', '_').Substring(0, [Math]::Min(64, ($Label -replace '[^a-zA-Z0-9._-]', '_').Length)) } else { "" }

# Reject mixed JVM/Android variant declarations.
$variantMismatch = $false
if ($SuiteKind -eq "jvm" -and $Variant -match '(?i)androidTest|isolatedDebug-android') {
    $variantMismatch = $true
}
if ($SuiteKind -ne "jvm" -and $Variant -match '(?i)debug-jvm|testDebugUnitTest') {
    $variantMismatch = $true
}

$apkArtifacts = @()
foreach ($apk in $ApkPaths) {
    if ([string]::IsNullOrWhiteSpace($apk)) { continue }
    if (Test-Path -LiteralPath $apk -PathType Leaf) {
        $item = Get-Item -LiteralPath $apk
        $hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
        $apkArtifacts += [ordered]@{
            fileName                  = $item.Name
            sizeBytes                 = $item.Length
            sha256                    = $hash
            lastWriteUtc              = $item.LastWriteTimeUtc.ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
            installedInstanceVerified = [bool]$InstalledInstanceVerified
        }
    } else {
        $apkArtifacts += [ordered]@{
            fileName                  = [System.IO.Path]::GetFileName($apk)
            missing                   = $true
            installedInstanceVerified = $false
        }
    }
}

$freshXmlCount = 0
$staleXmlCount = 0
$malformedXmlCount = 0
$suites = 0
$tests = 0
$failures = 0
$errors = 0
$skipped = 0
$duplicateSuites = @()
$failedCases = @()
$skippedCases = @()
$seenSuiteNames = @{}

$shouldReadXml = ($SuiteKind -ne "android-build-only") -and ($TaskStatus -ne "BUILD_ONLY") -and ($TaskStatus -ne "NOT_RUN") -and ($TaskStatus -ne "SKIPPED")
$xmlDirExists = (-not [string]::IsNullOrWhiteSpace($XmlDir)) -and (Test-Path -LiteralPath $XmlDir -PathType Container)

if ($shouldReadXml -and $xmlDirExists) {
    $freshThresholdUtc = $startUtc.AddSeconds(-[Math]::Abs($ClockSkewSeconds))
    $xmlFiles = @(Get-ChildItem -LiteralPath $XmlDir -Filter "TEST-*.xml" -File -ErrorAction SilentlyContinue | Sort-Object Name)
    foreach ($file in $xmlFiles) {
        if ($file.LastWriteTimeUtc -lt $freshThresholdUtc) {
            $staleXmlCount++
            continue
        }
        $freshXmlCount++
        try {
            $rawXml = Get-Content -LiteralPath $file.FullName -Raw -ErrorAction Stop
            if ([string]::IsNullOrWhiteSpace($rawXml)) {
                $malformedXmlCount++
                continue
            }
            [xml]$doc = $rawXml
            $suiteNodes = @()
            if ($null -ne $doc.testsuites) {
                if ($null -ne $doc.testsuites.testsuite) {
                    $suiteNodes = @($doc.testsuites.testsuite)
                } else {
                    $malformedXmlCount++
                    continue
                }
            } elseif ($null -ne $doc.testsuite) {
                $suiteNodes = @($doc.testsuite)
            } else {
                $malformedXmlCount++
                continue
            }

            foreach ($ts in $suiteNodes) {
                $suites++
                $suiteName = [string]$ts.name
                if (-not [string]::IsNullOrWhiteSpace($suiteName)) {
                    if ($seenSuiteNames.ContainsKey($suiteName)) {
                        $duplicateSuites += $suiteName
                    } else {
                        $seenSuiteNames[$suiteName] = $true
                    }
                }
                $tests += [int]$ts.tests
                $failures += [int]$ts.failures
                $errors += [int]$ts.errors
                $skipped += [int]$ts.skipped
                foreach ($tc in @($ts.testcase)) {
                    if ($null -eq $tc) { continue }
                    $caseId = "$($tc.classname)#$($tc.name)"
                    if ($null -ne $tc.failure -or $null -ne $tc.error) {
                        $failedCases += $caseId
                    }
                    if ($null -ne $tc.skipped) {
                        $skippedCases += $caseId
                    }
                }
            }
        } catch {
            $malformedXmlCount++
        }
    }
}

$passed = [Math]::Max(0, $tests - $failures - $errors - $skipped)
$headConsistent = ($startHead -eq $endHead) -and ($startHead -ne "unknown")
$provenanceIssues = @()
if (-not $headConsistent) { $provenanceIssues += "HEAD_CHANGED_OR_UNKNOWN" }
if ($trackedDirty) { $provenanceIssues += "TRACKED_WORKING_TREE_DIRTY" }
if ($untrackedInputs.Count -gt 0) { $provenanceIssues += "UNTRACKED_BUILD_INPUTS_PRESENT" }
if ($variantMismatch) { $provenanceIssues += "MIXED_SUITE_KIND_AND_VARIANT" }
if ($staleXmlCount -gt 0) { $provenanceIssues += "STALE_XML_IGNORED" }
if ($duplicateSuites.Count -gt 0) { $provenanceIssues += "DUPLICATE_SUITE_IN_XML" }
if ($SuiteKind -eq "android-run" -and (-not $InstalledInstanceVerified)) {
    $provenanceIssues += "INSTALLED_APK_ORIGIN_UNVERIFIED"
}

$executed = $false
$outcome = "UNKNOWN"
$valid = $false

if ($variantMismatch) {
    $outcome = "INVALID_MIXED_VARIANT"
} elseif (-not $headConsistent) {
    $outcome = "UNBOUND_HEAD_CHANGED"
} elseif ($ExitCode -ne 0 -or $TaskStatus -eq "FAILED") {
    $outcome = "COMMAND_FAILED"
} elseif ($SuiteKind -eq "android-build-only" -or $TaskStatus -eq "BUILD_ONLY") {
    $executed = $false
    $outcome = "BUILD_ONLY_NOT_EXECUTED"
    $valid = ($apkArtifacts.Count -eq 0 -or (-not ($apkArtifacts | Where-Object { $_.missing })))
} elseif ($TaskStatus -eq "NOT_RUN" -or $TaskStatus -eq "SKIPPED") {
    $executed = $false
    $outcome = "NOT_EXECUTED"
} elseif ($TaskStatus -eq "UP-TO-DATE") {
    $executed = $false
    $outcome = "UP_TO_DATE_NO_FRESH_RUN"
} elseif ($TaskStatus -eq "FROM-CACHE") {
    $executed = $false
    $outcome = "FROM_CACHE_NO_FRESH_RUN"
} elseif (-not $xmlDirExists) {
    $executed = $false
    $outcome = "MISSING_XML_DIR"
} elseif ($malformedXmlCount -gt 0) {
    $executed = $true
    $outcome = "MALFORMED_XML"
} elseif ($freshXmlCount -eq 0 -or $tests -eq 0) {
    $executed = $false
    $outcome = "NO_FRESH_XML"
} elseif ($failures -gt 0 -or $errors -gt 0) {
    $executed = $true
    $outcome = "TESTS_FAILED"
} elseif ($skipped -gt 0) {
    $executed = $true
    $outcome = "PASSED_WITH_SKIPPED"
    $valid = (-not $trackedDirty) -and ($untrackedInputs.Count -eq 0) -and (-not ($SuiteKind -eq "android-run" -and (-not $InstalledInstanceVerified)))
} else {
    $executed = $true
    $outcome = "PASSED"
    $valid = (-not $trackedDirty) -and ($untrackedInputs.Count -eq 0) -and (-not ($SuiteKind -eq "android-run" -and (-not $InstalledInstanceVerified)))
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$fileStamp = $finishUtc.ToString("yyyyMMdd-HHmmssfffZ")
$seq = 1
do {
    $fileName = "{0}_{1}_{2}_{3}_{4:D2}.json" -f $shortHead, $safeVariant, $fileStamp, $RunId, $seq
    $outPath = Join-Path $OutDir $fileName
    $seq++
} while (Test-Path -LiteralPath $outPath)

$report = [ordered]@{
    schemaVersion        = 2
    runId                = $RunId
    startHead            = $startHead
    endHead              = $endHead
    headConsistent       = $headConsistent
    variant              = $Variant
    suiteKind            = $SuiteKind
    taskStatus           = $TaskStatus
    exitCode             = $ExitCode
    startedAtUtc         = $startUtc.ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
    finishedAtUtc        = $finishUtc.ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
    trackedDirty         = $trackedDirty
    untrackedBuildInputs = $untrackedInputs
    executed             = $executed
    outcome              = $outcome
    validEvidence        = $valid
    provenanceIssues     = $provenanceIssues
    freshXmlCount        = $freshXmlCount
    staleXmlCount        = $staleXmlCount
    malformedXmlCount    = $malformedXmlCount
    duplicateSuites      = $duplicateSuites
    suites               = $suites
    tests                = $tests
    passed               = $passed
    failures             = $failures
    errors               = $errors
    skipped              = $skipped
    failedCases          = $failedCases
    skippedCases         = $skippedCases
    apkArtifacts         = $apkArtifacts
    label                = $safeLabel
}

$report | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $outPath -Encoding UTF8
Write-Output "Saved report: $outPath (outcome=$outcome, valid=$valid, executed=$executed, freshXml=$freshXmlCount, staleXml=$staleXmlCount, tests=$tests, passed=$passed, failures=$failures, errors=$errors, skipped=$skipped)"
