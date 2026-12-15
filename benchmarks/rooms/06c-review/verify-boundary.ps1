param([Parameter(Mandatory)][string]$SourceRoot)
$ErrorActionPreference = 'Stop'
$src = (Resolve-Path -LiteralPath $SourceRoot).Path
if (-not (Test-Path -LiteralPath "$src/backend/src/main/java/com/allcanlisten/room/RoomSessionSender.java")) {
    throw 'SourceRoot must contain the 06c sender.'
}
$dir = [IO.Directory]::CreateTempSubdirectory('acl-06c-boundary-').FullName
Write-Output "Isolated tests: $dir"
New-Item -ItemType Directory "$dir/backend","$dir/benchmarks/rooms" | Out-Null
Copy-Item -Path "$src/backend/src","$src/backend/.mvn","$src/backend/mvnw.cmd","$src/backend/pom.xml" -Destination "$dir/backend" -Recurse
Copy-Item -LiteralPath "$PSScriptRoot/Room06cReviewIT.java" -Destination "$dir/backend/src/test/java/com/allcanlisten/room"
$pg = Get-Content -LiteralPath "$PSScriptRoot/../audit-consistency.ps1" -Raw
if (-not $pg.Contains('"-Dtest=$TestClass"')) { throw 'Unexpected PostgreSQL harness' }
$pg.Replace('"-Dtest=$TestClass"', "'-Dtest=Room06cReviewIT'").Replace('mvnw.cmd -B','mvnw.cmd -o -B') |
    Set-Content -LiteralPath "$dir/benchmarks/rooms/probe.ps1"
$oldJava = $env:JAVA_HOME
Push-Location "$dir/backend"
try {
    $env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
    .\mvnw.cmd -o -B -ntp '-Dtest=Room06cReviewIT' test *> ../h2.log
    $h2 = $LASTEXITCODE
    $report = 'target/surefire-reports/TEST-com.allcanlisten.room.Room06cReviewIT.xml'
    if (Test-Path $report) { Move-Item -LiteralPath $report -Destination ../h2.xml }
    pwsh -NoProfile -File ../benchmarks/rooms/probe.ps1 *> ../pg.log
    $pgCode = $LASTEXITCODE
    if (Test-Path $report) { Copy-Item -LiteralPath $report -Destination ../pg.xml }
    foreach ($db in 'h2','pg') {
        if (-not (Test-Path "../$db.xml")) { throw "No $db report, see $dir/$db.log" }
        $suite = ([xml](Get-Content "../$db.xml" -Raw)).testsuite
        Write-Output "$db tests=$($suite.tests) failures=$($suite.failures) errors=$($suite.errors) skipped=$($suite.skipped)"
        foreach ($case in $suite.testcase) {
            if ($case.failure -or $case.error) { Write-Output "$db FAIL $($case.name)" }
        }
        if ([int]$suite.tests -lt 6 -or [int]$suite.skipped -gt 0) { throw "Incomplete $db suite" }
    }
} finally {
    Pop-Location
    $env:JAVA_HOME = $oldJava
}
Write-Output "H2=$h2 PG=$pgCode"
if ($h2 -ne 0 -or $pgCode -ne 0) { exit 1 }
exit 0
