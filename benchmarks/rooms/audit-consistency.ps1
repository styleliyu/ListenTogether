param(
    [string]$PgBin = 'D:\Tools\PostgreSQL\bin',
    [switch]$LegacySchema,
    [ValidateSet('RoomConsistencyAuditIT', 'Room06bReviewIT', 'Room06bBoundaryIT', 'RoomConsistencyRegressionTest', 'RoomSlowSocketIsolationTest', 'RoomStaleMemberEvictionTest', 'RoomEventPaginationAndGapRecoveryTest', 'RoomJointRepairTest')]
    [string]$TestClass = 'RoomConsistencyAuditIT'
)
$ErrorActionPreference = 'Stop'
$backend = (Resolve-Path (Join-Path $PSScriptRoot '..\..\backend')).Path
$previousJava = $env:JAVA_HOME
$root = [IO.Directory]::CreateTempSubdirectory('listen-consistency-').FullName
$data = Join-Path $root 'pgdata'
$started = $false
Push-Location $backend
try {
    $env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac.exe).Source)
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $listener.Start()
    $port = $listener.LocalEndpoint.Port
    $listener.Stop()

    & (Join-Path $PgBin 'initdb.exe') -D $data -U postgres -A trust --encoding=UTF8 --locale=C
    if ($LASTEXITCODE -ne 0) { throw 'initdb failed' }
    & (Join-Path $PgBin 'pg_ctl.exe') -D $data -l (Join-Path $root 'pg.log') -o "-h 127.0.0.1 -p $port" -w start
    if ($LASTEXITCODE -ne 0) { throw 'Temporary PostgreSQL failed to start' }
    $started = $true
    if ($LegacySchema) {
        $connection = @('-X', '-h', '127.0.0.1', '-p', "$port", '-U', 'postgres', '-d', 'postgres', '-v', 'ON_ERROR_STOP=1')
        & (Join-Path $PgBin 'psql.exe') @connection -f '..\server\src\db\postgres\schema.sql'
        if ($LASTEXITCODE -ne 0) { throw 'Legacy schema initialization failed' }
        & (Join-Path $PgBin 'psql.exe') @connection -1 -f 'src\main\resources\schema.sql'
    } else {
        & .\mvnw.cmd -B -ntp "-Dtest=$TestClass" `
            "-Dspring.datasource.url=jdbc:postgresql://127.0.0.1:$port/postgres" `
            '-Dspring.datasource.username=postgres' "-Dapp.catalog.storage-dir=$root\catalog" test
    }
    $result = $LASTEXITCODE
} finally {
    $env:JAVA_HOME = $previousJava
    Pop-Location
    if ($started) {
        & (Join-Path $PgBin 'pg_ctl.exe') -D $data -m fast -w stop
        if ($LASTEXITCODE -ne 0) { throw "Stop failed, preserving $root" }
    }
    $actual = (Resolve-Path -LiteralPath $root).Path
    $temp = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).Path.TrimEnd('\')
    if ((Split-Path $actual) -ne $temp -or (Split-Path $actual -Leaf) -notlike 'listen-consistency-*' -or
        (Test-Path -LiteralPath (Join-Path $data 'postmaster.pid'))) {
        throw "Unexpected temporary directory or PostgreSQL still active, preserving $root"
    }
    Remove-Item -LiteralPath $actual -Recurse -Force
}
exit $result
