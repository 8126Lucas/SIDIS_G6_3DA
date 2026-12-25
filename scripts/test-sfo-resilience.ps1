# Run the focused SFO and WP3 tests with disposable PostgreSQL and RabbitMQ.
# Requires Docker, a JDK for Java 21 and the Maven wrapper in the repository.
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

function Start-SfoContainer([string[]] $Options) {
    $id = docker run --rm --detach --health-interval 2s --health-timeout 10s --health-retries 60 @Options
    if ($LASTEXITCODE -ne 0 -or $id -notmatch '^[a-f0-9]{64}$') {
        throw "Failed to start $($Options[-1])."
    }
    return $id
}

function Wait-SfoPort([string] $Id, [int] $Port) {
    $deadline = [DateTime]::UtcNow.AddMinutes(2)
    do {
        $status = docker inspect --format '{{.State.Health.Status}}' $Id
        if ($LASTEXITCODE -ne 0 -or $status -eq 'unhealthy') {
            throw "Container $Id failed its health check."
        }
        if ($status -eq 'healthy') {
            $binding = docker port $Id "$Port/tcp"
            if ($LASTEXITCODE -ne 0 -or $binding -notmatch '^127\.0\.0\.1:(\d+)$') {
                throw "Missing loopback binding for port $Port on $Id."
            }
            return $Matches[1]
        }
        Start-Sleep -Seconds 2
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Timed out waiting for $Id."
}

function Assert-SfoReports([DateTime] $Since) {
    $required = 'SfoAircraftPersistenceTest', 'EventStoreImplTest', 'SfoAirportListenerTest', 'SfoRouteListenerTest',
                'SfoDependencyFailureTest', 'DeadLetterIntegrationTest', 'SfoBrokerIntegrationTest',
                'SfoSagaMetricsTest', 'RestTimeoutTest', 'RetryPolicyTest'
    $reports = Get-ChildItem -Path '*-service/target/surefire-reports/TEST-*.xml' -File |
        Where-Object { $_.LastWriteTimeUtc -ge $Since }
    $total = 0
    $classes = foreach ($report in $reports) {
        $suite = ([xml](Get-Content -LiteralPath $report.FullName -Raw -Encoding UTF8)).testsuite
        if ([int]$suite.tests -lt 1 -or [int]$suite.skipped -or [int]$suite.errors -or [int]$suite.failures) {
            throw "Missing, skipped or failed tests in $($report.Name)."
        }
        $total += [int]$suite.tests
        $suite.name.Split('.')[-1]
    }
    foreach ($name in $required) {
        if ($name -notin $classes) { throw "No fresh Surefire report for $name." }
    }
    Write-Host "SFO and WP3 passed: $total tests across $($classes.Count) suites, no skips."
}

$containers = @()
$saved = @{}
foreach ($key in 'POSTGRES_PASSWORD', 'SPRING_DATASOURCE_URL', 'SPRING_DATASOURCE_USERNAME',
                 'SPRING_DATASOURCE_PASSWORD', 'SIDIS_TEST_RABBIT_PORT') {
    $saved[$key] = [Environment]::GetEnvironmentVariable($key)
}

Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $env:POSTGRES_PASSWORD = [Guid]::NewGuid().ToString('N')
    $postgres = Start-SfoContainer @(
        '-p', '127.0.0.1::5432', '-e', 'POSTGRES_USER=sidis', '-e', 'POSTGRES_DB=aircraft_db',
        '-e', 'POSTGRES_PASSWORD', '--health-cmd', 'pg_isready -h 127.0.0.1 -U sidis -d aircraft_db',
        'postgres:15-alpine'
    )
    $containers += $postgres
    # Check the AMQP listener without starting a second Erlang runtime during broker startup.
    $rabbit = Start-SfoContainer @(
        '-p', '127.0.0.1::5672', '--hostname', 'sfo-test', '-e', 'RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS=+S 2:2',
        '--health-cmd', 'nc -z 127.0.0.1 5672',
        'rabbitmq:3.12-management-alpine'
    )
    $containers += $rabbit
    $dbPort = Wait-SfoPort $postgres 5432
    $rabbitPort = Wait-SfoPort $rabbit 5672

    $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://127.0.0.1:$dbPort/aircraft_db"
    $env:SPRING_DATASOURCE_USERNAME = 'sidis'
    $env:SPRING_DATASOURCE_PASSWORD = $env:POSTGRES_PASSWORD
    $since = [DateTime]::UtcNow
    .\mvnw.cmd -B -ntp -pl aircraft-service test `
        '-Dtest=Sfo*Test,*CircuitBreakerTest,*GrpcAdapterTest,RabbitMQConfigTest,EventStoreImplTest#shouldCreateSnapshotAtVersion11'
    if ($LASTEXITCODE -ne 0) { throw 'Aircraft tests failed.' }

    # The other modules use their embedded databases.
    $env:SPRING_DATASOURCE_URL = $env:SPRING_DATASOURCE_USERNAME = $env:SPRING_DATASOURCE_PASSWORD = $null
    $env:POSTGRES_PASSWORD = $null
    $env:SIDIS_TEST_RABBIT_PORT = $rabbitPort
    .\mvnw.cmd -B -ntp -pl 'airport-service,route-service,flight-service,maintenance-service' test `
        '-Dtest=Sfo*Test,!SfoSagaObservabilityHttpTest,*CircuitBreakerTest,*GrpcAdapterTest,RetryPolicyTest,RestTimeoutTest,RabbitMQConfigTest,DeadLetterIntegrationTest'
    if ($LASTEXITCODE -ne 0) { throw 'SFO and resilience tests failed.' }
    Assert-SfoReports $since
} finally {
    foreach ($key in $saved.Keys) { [Environment]::SetEnvironmentVariable($key, $saved[$key]) }
    Pop-Location
    if ($containers.Count) {
        docker stop @containers | Out-Null
        if ($LASTEXITCODE -ne 0) { Write-Warning "Check disposable containers: $containers" }
    }
}
