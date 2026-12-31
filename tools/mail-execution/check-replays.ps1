# Derive the Maven selection and the expected Surefire markers from the same inventory.
param(
    [string] $Reports = "$PSScriptRoot/../../modules/simple-java-mail/target/surefire-reports",
    [string] $Fixtures = "$PSScriptRoot/../../modules/simple-java-mail/src/test/resources/mail-execution",
    [switch] $IncludeCli,
    [string] $CliReports = "$PSScriptRoot/../../modules/cli-module/target/surefire-reports",
    [string] $CliFixtures = "$PSScriptRoot/../../modules/cli-module/src/test/resources/daemon-execution",
    [string] $RunId,
    [switch] $ListTests
)
$ErrorActionPreference = 'Stop'
$owners = Get-Content -Raw -LiteralPath "$PSScriptRoot/replay-suites.json" | ConvertFrom-Json -AsHashtable
# Minimum parser/harness behaviors required alongside the named replay inventory.
# This is an explicit witness list, not discovery of every test in this class.
$mainCases = @(
    'eitherCompleteHistoryIsLegal',
    'cannotSwitchHistoriesMidwayThroughARace',
    'checkpointOrderAndCompletionMatter',
    'aMarkerRequiresEveryReplayOfThisFixtureToFinishOnce',
    'bothReadersRejectTheSameInvalidFixtures',
    'badFixturesFailBeforeScheduling',
    'workerReplayReportsTheRegisteredSuiteAtTheFirstDivergence',
    'joinedSchedulesCannotChangeTheCompetingOwnersOrEnableFaults',
    'aShutdownReplayCannotChangeItsWorkerOrEnableTheBlockingControl',
    'rejectMismatchedModelAndDriverConfigurationsBeforeOpeningTheServer'
)

$modules = @(
    @{
        Name = 'simple-java-mail'
        Reports = $Reports
        Fixtures = $Fixtures
        Package = 'org.simplejavamail.mailer.internal'
        Parser = 'ExecutionScenarioTest'
        Cases = $mainCases
    }
    if ($IncludeCli) {
        @{
            Name = 'cli-module'
            Reports = $CliReports
            Fixtures = $CliFixtures
            Package = 'org.simplejavamail.internal.clisupport.daemon'
            Parser = 'DaemonScenarioTest'
            Cases = @(
                'rejectsMalformedDocumentsBeforeStartingAnyCommand',
                'onlyTheRegisteredDriverCanChooseItsInputsAndBounds',
                'oneHistoryMustExplainEveryCheckpoint'
            )
        }
    }
)

# A fixture cannot choose a different test, package or module to vouch for itself.
$seen = @{}
foreach ($module in $modules) {
    $directory = $module.Fixtures
    $ids = Get-Content -Raw -LiteralPath "$directory/manifest.json" | ConvertFrom-Json -NoEnumerate
    if ($ids -isnot [array] -or !$ids.Count) { throw "Empty scenario inventory in $directory" }
    $module.Expected = @{}
    foreach ($id in $ids) {
        if ($id -isnot [string] -or $id -cnotmatch '^[a-z][a-z0-9-]*$') { throw 'Invalid scenario ID' }
        if ($seen.ContainsKey($id)) { throw "Duplicate scenario ID $id" }
        $seen[$id] = $true
        $fixture = Get-Content -Raw -LiteralPath "$directory/$id.json" | ConvertFrom-Json
        if ($fixture.driver -isnot [string] -or $fixture.id -isnot [string] -or
                $fixture.suite -isnot [string] -or $fixture.model -isnot [string]) {
            throw "Malformed replay registration for $id"
        }
        $owner = $owners[$module.Name][$fixture.driver]
        if (!$owner -or $fixture.id -cne $id -or $fixture.suite -cne $owner.suite -or $fixture.model -cne $owner.model) {
            throw "Invalid replay registration for $id"
        }
        $module.Expected[$id] = $owner.suite
    }
    $files = @(Get-ChildItem -LiteralPath $directory -Recurse -File -Filter '*.json')
    if ($files.Count -ne $ids.Count + 1) { throw "Unexpected fixtures in $directory" }
    $module.Classes = @($module.Parser) + @($module.Expected.Values | Sort-Object -Unique)
}

if ($ListTests) {
    Write-Output ($modules.Classes -join ',')
    return
}
if ([string]::IsNullOrWhiteSpace($RunId)) {
    throw 'Supply a nonempty RunId from the current Maven execution when verifying reports'
}
foreach ($module in $modules) {
    $remaining = $module.Expected
    $classes = $module.Classes
    foreach ($class in $classes) {
        $files = @(Get-ChildItem -LiteralPath $module.Reports -File -Filter "TEST-*.$class.xml")
        if ($files.Count -ne 1) { throw "Expected one report for $class" }
        [xml] $report = Get-Content -Raw -LiteralPath $files[0].FullName
        # A previous run might have left a passing report for a suite Maven skipped.
        $stamps = $report.SelectNodes('/testsuite/properties/property[@name="execution.replayRun"]')
        if ($stamps.Count -ne 1 -or $stamps[0].value -cne $RunId) { throw "No report from this run for $class" }
        $identity = "$($module.Package).$class"
        if ($files[0].Name -cne "TEST-$identity.xml") { throw "Wrong report path for $identity" }
        # Required observations establish scope; selector syntax is not evidence.
        $suite = $report.testsuite.name
        $tests = $report.SelectNodes('/testsuite/testcase')
        if ($suite -cne $identity -or !$tests.Count) { throw "Wrong identity or empty suite for $class" }
        $counts = @{ tests = $tests.Count; failures = 0; errors = 0; skipped = 0 }
        foreach ($key in $counts.Keys) {
            if ($report.testsuite.HasAttribute($key) -and $report.testsuite.GetAttribute($key) -cne [string]$counts[$key]) {
                throw "Inconsistent $key in $identity"
            }
        }
        foreach ($block in $report.SelectNodes('/testsuite/system-out')) {
            if ($block.InnerText -cmatch '(?m)^SJM-REPLAY ') { throw "Unassigned replay marker in $identity" }
        }
        $names = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
        foreach ($test in $tests) {
            $testName = $test.GetAttribute('name')
            if ([string]::IsNullOrWhiteSpace($testName) -or !$names.Add($testName)) {
                throw "Missing or duplicate testcase name in $suite"
            }
            if ($test.classname -cne $suite -or $test.SelectSingleNode('failure|error|skipped|flakyFailure|flakyError|rerunFailure|rerunError')) {
                throw "$suite did not pass $($test.name)"
            }
            $output = ($test.SelectNodes('system-out') | ForEach-Object { $_.InnerText }) -join "`n"
            $markers = [regex]::Matches($output, '(?m)^SJM-REPLAY ([a-z0-9-]+)\r?$')
            if ($class -eq $module.Parser) {
                if ($markers.Count) { throw "Unexpected scenario result in $suite" }
                continue
            }
            if ($markers.Count -ne 1) { throw "Missing or duplicate scenario result in $suite $($test.name)" }
            $id = $markers[0].Groups[1].Value
            if ($remaining[$id] -cne $class) { throw "Unexpected or repeated $id in $class" }
            $remaining.Remove($id)
        }
        if ($class -eq $module.Parser) {
            $missing = @($module.Cases | Where-Object { !$names.Contains($_) })
            if ($missing.Count) { throw "Missing parser evidence: $($missing -join ', ')" }
        }
    }
    if ($remaining.Count) { throw "Missing replays: $($remaining.Keys -join ', ')" }
}
Write-Output "Verified $($seen.Count) named replays across $($modules.Classes.Count - $modules.Count) suites"
