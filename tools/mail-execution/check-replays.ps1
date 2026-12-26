# Derive the Maven selection and the expected Surefire markers from the same inventory.
param(
    [string] $Reports = "$PSScriptRoot/../../modules/simple-java-mail/target/surefire-reports",
    [string] $Fixtures = "$PSScriptRoot/../../modules/simple-java-mail/src/test/resources/mail-execution",
    [string] $RunId,
    [switch] $ListTests
)
$ErrorActionPreference = 'Stop'
$ids = Get-Content -Raw -LiteralPath "$Fixtures/manifest.json" | ConvertFrom-Json -NoEnumerate
if ($ids -isnot [array] -or !$ids.Count -or @($ids | Sort-Object -Unique).Count -ne $ids.Count) {
    throw 'Empty or duplicate scenario inventory'
}

$remaining = @{}
foreach ($id in $ids) {
    if ($id -isnot [string] -or $id -cnotmatch '^[a-z][a-z0-9-]*$') { throw 'Invalid scenario ID' }
    $fixture = Get-Content -Raw -LiteralPath "$Fixtures/$id.json" | ConvertFrom-Json
    if ($fixture.id -cne $id -or $fixture.suite -isnot [string] -or $fixture.suite -cnotmatch '^[A-Z][A-Za-z0-9]*Test$' -or
            $fixture.suite -eq 'ExecutionScenarioTest') {
        throw "Invalid replay registration for $id"
    }
    $remaining[$id] = $fixture.suite
}

$suites = @('ExecutionScenarioTest') + @($remaining.Values | Sort-Object -Unique)
if ($ListTests) {
    Write-Output ($suites -join ',')
    return
}

foreach ($class in $suites) {
    $files = @(Get-ChildItem -LiteralPath $Reports -File -Filter "TEST-*.$class.xml")
    if ($files.Count -ne 1) { throw "Expected one report for $class" }
    [xml] $report = Get-Content -Raw -LiteralPath $files[0].FullName
    if ($RunId) {
        # A previous run might have left a passing report for a suite Maven skipped.
        $stamp = $report.SelectSingleNode('/testsuite/properties/property[@name="execution.replayRun"]')
        if ($stamp.value -cne $RunId) { throw "No report from this run for $class" }
    }
    $suite = $report.testsuite.name
    $tests = $report.SelectNodes('/testsuite/testcase')
    if ($suite -cnotlike "*.$class" -or !$tests.Count) { throw "Missing or empty suite for $class" }
    foreach ($test in $tests) {
        if ($test.classname -cne $suite -or $test.SelectSingleNode('failure|error|skipped')) {
            throw "$suite did not pass $($test.name)"
        }
        if ($class -eq 'ExecutionScenarioTest') { continue }
        $output = $test.SelectSingleNode('system-out').InnerText
        $markers = [regex]::Matches($output, '(?m)^SJM-REPLAY ([a-z0-9-]+)\r?$')
        if ($markers.Count -ne 1) { throw "Missing or duplicate scenario result in $suite $($test.name)" }
        $id = $markers[0].Groups[1].Value
        if ($remaining[$id] -cne $class) { throw "Unexpected or repeated $id in $class" }
        $remaining.Remove($id)
    }
}
if ($remaining.Count) { throw "Missing replays: $($remaining.Keys -join ', ')" }
Write-Output "Verified $($ids.Count) named replays across $($suites.Count - 1) suites"
