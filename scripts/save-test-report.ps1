param(
    [Parameter(Mandatory = $true)]
    [string]$Variant,

    [string]$XmlDir = "",

    [switch]$Executed,

    [string]$OutDir = "build/local/test-reports",

    [string]$Notes = ""
)

$ErrorActionPreference = "Stop"

$head = (git rev-parse --short HEAD).Trim()
if (-not $head) { $head = "unknown" }

$safeVariant = ($Variant -replace '[^a-zA-Z0-9._-]', '_')
$timestamp = (Get-Date).ToUniversalTime().ToString("yyyyMMdd-HHmmssZ")

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$seq = 1
do {
    $fileName = "{0}_{1}_{2}_{3:D2}.json" -f $head, $safeVariant, $timestamp, $seq
    $outPath = Join-Path $OutDir $fileName
    $seq++
} while (Test-Path $outPath)

$tests = 0
$failures = 0
$errors = 0
$skipped = 0
$suites = 0
$failedCases = @()
$skippedCases = @()

if ($Executed -and $XmlDir -and (Test-Path $XmlDir)) {
    $xmlFiles = Get-ChildItem -Path $XmlDir -Filter "TEST-*.xml" -File -ErrorAction SilentlyContinue
    foreach ($file in $xmlFiles) {
        [xml]$doc = Get-Content -Path $file.FullName -Raw
        $suiteNodes = @()
        if ($null -ne $doc.testsuites -and $null -ne $doc.testsuites.testsuite) {
            $suiteNodes = @($doc.testsuites.testsuite)
        } elseif ($null -ne $doc.testsuite) {
            $suiteNodes = @($doc.testsuite)
        }
        foreach ($ts in $suiteNodes) {
            $suites++
            $tests += [int]$ts.tests
            $failures += [int]$ts.failures
            $errors += [int]$ts.errors
            $skipped += [int]$ts.skipped
            foreach ($tc in $ts.testcase) {
                if ($null -ne $tc.failure -or $null -ne $tc.error) {
                    $failedCases += "$($tc.classname)#$($tc.name)"
                }
                if ($null -ne $tc.skipped) {
                    $skippedCases += "$($tc.classname)#$($tc.name)"
                }
            }
        }
    }
}

$report = [ordered]@{
    head         = $head
    variant      = $Variant
    timestampUtc = $timestamp
    executed     = [bool]$Executed
    suites       = $suites
    tests        = $tests
    failures     = $failures
    errors       = $errors
    skipped      = $skipped
    failedCases  = $failedCases
    skippedCases = $skippedCases
    notes        = $Notes
}

$report | ConvertTo-Json -Depth 4 | Set-Content -Path $outPath -Encoding UTF8
Write-Output "Saved anonymized test report: $outPath (executed=$($report.executed), tests=$tests, failures=$failures, errors=$errors, skipped=$skipped)"
