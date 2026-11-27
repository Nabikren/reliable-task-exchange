<#
.SYNOPSIS
  Полная воспроизводимая проверка этапов C01–C02 на Windows (PowerShell 5.1+ или 7+).

.DESCRIPTION
  Требуется только Docker Desktop (Compose v2). Java не нужна: Maven выполняется в контейнере JDK 21.
  Node используется локально, если он есть, иначе — в контейнере node:22.
  Проверочный стек поднимается в ОТДЕЛЬНОМ Compose-проекте rte-verify с другими портами и volume,
  поэтому рабочие данные проекта reliable-task-exchange не затрагиваются.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\verify.ps1
  powershell -ExecutionPolicy Bypass -File scripts\verify.ps1 -Steps maven,frontend
  powershell -ExecutionPolicy Bypass -File scripts\verify.ps1 -Steps stack -KeepStack
#>
param(
    [ValidateSet('config', 'maven', 'frontend', 'stack')]
    [string[]] $Steps = @('config', 'maven', 'frontend', 'stack'),
    [switch] $KeepStack
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

# Лог каждого запуска: .verify\verify-<UTC>.log (каталог исключён из Git).
New-Item -ItemType Directory -Force -Path (Join-Path $Root '.verify') | Out-Null
$LogFile = Join-Path $Root ('.verify\verify-' + (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ') + '.log')
$ResultFile = Join-Path $Root '.verify\last-result.txt'
Start-Transcript -Path $LogFile | Out-Null
Set-Content -Path $ResultFile -Value "RUNNING $(Get-Date -Format o)" -Encoding UTF8

$JdkImage = 'eclipse-temurin:21.0.13.1_2-jdk-noble'
$NodeImage = 'node:22.22-alpine'
$VerifyProject = if ($env:VERIFY_PROJECT) { $env:VERIFY_PROJECT } else { 'rte-verify' }
# R02-P2-001: посторонняя общая переменная LOG_FORMAT (значение, неизвестное Spring Boot) не должна влиять ни на
# Maven-тесты, ни на Compose. Проект читает только RTE_LOG_FORMAT, поэтому проверки идут с враждебным значением.
$env:LOG_FORMAT = 'json'
$env:FRONTEND_PORT = if ($env:VERIFY_FRONTEND_PORT) { $env:VERIFY_FRONTEND_PORT } else { '13000' }
$env:BACKEND_PORT = if ($env:VERIFY_BACKEND_PORT) { $env:VERIFY_BACKEND_PORT } else { '18080' }
$env:EMULATOR_PORT = if ($env:VERIFY_EMULATOR_PORT) { $env:VERIFY_EMULATOR_PORT } else { '18081' }

$EnvFile = if (Test-Path '.env') { '.env' } else { '.env.example' }
$EnvValues = @{}
Get-Content $EnvFile | Where-Object { $_ -match '^[A-Z0-9_]+=' } | ForEach-Object {
    $k, $v = $_ -split '=', 2
    $EnvValues[$k] = $v
}
function EnvVal([string] $Name, [string] $Default) {
    if ($EnvValues.ContainsKey($Name) -and $EnvValues[$Name]) { return $EnvValues[$Name] } else { return $Default }
}
$BackendDbName = EnvVal 'BACKEND_DB_NAME' 'backend'
$BackendDbUser = EnvVal 'BACKEND_DB_USER' 'backend'
$EmulatorDbName = EnvVal 'EMULATOR_DB_NAME' 'emulator'
$EmulatorDbUser = EnvVal 'EMULATOR_DB_USER' 'emulator'

function Step([string] $Text) { Write-Host ''; Write-Host "=== $Text ===" -ForegroundColor Cyan }
function Pass([string] $Text) { Write-Host "  PASS  $Text" -ForegroundColor Green }
function Fail([string] $Text) {
    Write-Host "  FAIL  $Text" -ForegroundColor Red
    Set-Content -Path $ResultFile -Value "FAIL $(Get-Date -Format o) $Text" -Encoding UTF8
    Stop-Transcript | Out-Null
    exit 1
}

function Invoke-Native {
    param([string] $File, [string[]] $Arguments)
    & $File @Arguments
    if ($LASTEXITCODE -ne 0) { Fail "$File $($Arguments -join ' ') (exit $LASTEXITCODE)" }
}
function Dc([string[]] $Arguments) { Invoke-Native 'docker' (@('compose', '-p', $VerifyProject) + $Arguments) }
function DcProbe([string[]] $Arguments) {
    # Возвращает $true, если команда завершилась успешно (используется для негативных проверок).
    # Локально SilentlyContinue: в Windows PowerShell 5.1 перенаправленный stderr native-команды иначе
    # прерывает скрипт или засоряет лог записями NativeCommandError.
    $ErrorActionPreference = 'SilentlyContinue'
    & docker compose -p $VerifyProject @Arguments *> $null
    return ($LASTEXITCODE -eq 0)
}
function Sql([string] $Service, [string] $User, [string] $Db, [string] $Query) {
    # В SQL используются только одинарные кавычки: так аргумент одинаково передаётся в PowerShell 5.1 и 7.
    $out = & docker compose -p $VerifyProject exec -T $Service psql -v ON_ERROR_STOP=1 -U $User -d $Db -tAc $Query
    if ($LASTEXITCODE -ne 0) { Fail "psql $Service : $Query" }
    return (($out | Out-String) -replace '\s', '')
}
function Get-HttpCode([string] $Url, [string] $User, [string] $Password) {
    $headers = @{}
    if ($User) {
        $token = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${User}:${Password}"))
        $headers['Authorization'] = "Basic $token"
    }
    try {
        $r = Invoke-WebRequest -Uri $Url -Headers $headers -UseBasicParsing -TimeoutSec 15
        return [int] $r.StatusCode
    } catch {
        if ($_.Exception.Response) { return [int] $_.Exception.Response.StatusCode }
        return 0
    }
}
function Expect-Code([int] $Expected, [string] $Desc, [string] $Url, [string] $User = '', [string] $Password = '') {
    $got = Get-HttpCode $Url $User $Password
    if ($got -eq $Expected) { Pass "$Desc -> $got" } else { Fail "${Desc}: ожидался $Expected, получен $got" }
}
function Expect-Eq([string] $Desc, [string] $Actual, [string] $Expected) {
    if ($Actual -eq $Expected) { Pass "$Desc = $Expected" } else { Fail "${Desc}: ожидалось '$Expected', получено '$Actual'" }
}
function Post-Task([string] $BaseUrl, [string] $Key, [string] $Title, [string] $User = 'initiator', [string] $Password = 'initiator-demo') {
    # Возвращает "<http-code> <taskId|-> <Idempotent-Replayed|->" (только ASCII, без зависимости от кодировки консоли).
    $token = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${User}:${Password}"))
    $headers = @{ 'Authorization' = "Basic $token"; 'Idempotency-Key' = $Key }
    $body = [Text.Encoding]::UTF8.GetBytes("{`"title`": `"$Title`", `"description`": `"verify smoke`"}")
    try {
        $r = Invoke-WebRequest -Uri "$BaseUrl/api/initiator/tasks" -Method Post -Headers $headers -Body $body `
            -ContentType 'application/json' -UseBasicParsing -TimeoutSec 15
        $id = ($r.Content | ConvertFrom-Json).task.taskId
        $replayed = $r.Headers['Idempotent-Replayed']
        if ($replayed -is [array]) { $replayed = $replayed[0] }
        return "$([int] $r.StatusCode) $id $replayed"
    } catch {
        if ($_.Exception.Response) { return "$([int] $_.Exception.Response.StatusCode) - -" }
        return '0 - -'
    }
}

# unzip нужен Maven Wrapper (SHA-256 зафиксирован для .zip-дистрибутива Maven).
$MavenInContainer = "apt-get update -qq && apt-get install -y -qq --no-install-recommends unzip >/dev/null && sed -i 's/\r`$//' mvnw && chmod +x mvnw && ./mvnw -B -ntp verify"

function Run-Maven {
    Step '1. Maven: unit/context tests + Testcontainers smoke (mvnw verify)'
    $javaOk = $false
    $ErrorActionPreference = 'Continue'
    if (Get-Command java -ErrorAction SilentlyContinue) {
        $ver = (& java -version 2>&1 | Out-String)
        $javaOk = $ver -match 'version "21'
    }
    $ErrorActionPreference = 'Stop'
    if ($javaOk) {
        Invoke-Native '.\mvnw.cmd' @('-B', '-ntp', 'verify')
    } else {
        Invoke-Native 'docker' @('run', '--rm',
            '-v', "${Root}:/workspace", '-w', '/workspace',
            '-v', 'rte-maven-repo:/root/.m2',
            '-v', '/var/run/docker.sock:/var/run/docker.sock',
            '-e', 'TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal',
            $JdkImage, 'sh', '-c', $MavenInContainer)
    }
    Pass 'maven verify'
}

function Run-Frontend {
    Step '2. Frontend: typecheck, unit tests, production build'
    if (Get-Command npm -ErrorAction SilentlyContinue) {
        Push-Location frontend
        try {
            Invoke-Native 'npm' @('ci', '--no-audit', '--no-fund')
            Invoke-Native 'npm' @('run', 'typecheck')
            Invoke-Native 'npm' @('test')
            Invoke-Native 'npm' @('run', 'build')
        } finally { Pop-Location }
    } else {
        Invoke-Native 'docker' @('run', '--rm', '-v', "${Root}\frontend:/app", '-w', '/app', $NodeImage, 'sh', '-c',
            'npm ci --no-audit --no-fund && npm run typecheck && npm test && npm run build')
    }
    Pass 'frontend typecheck/test/build'
}

function Run-Config {
    Step '3. docker compose config'
    Invoke-Native 'docker' @('compose', 'config', '-q')
    Pass 'docker compose config'
}

function Check-HealthAll {
    Expect-Code 200 'backend  GET /api/health' "http://localhost:$($env:BACKEND_PORT)/api/health"
    Expect-Code 200 'emulator GET /api/health' "http://localhost:$($env:EMULATOR_PORT)/api/health"
    Expect-Code 200 'frontend GET /' "http://localhost:$($env:FRONTEND_PORT)/"
    Expect-Code 200 'frontend -> backend proxy /backend/api/health' "http://localhost:$($env:FRONTEND_PORT)/backend/api/health"
    Expect-Code 200 'frontend -> emulator proxy /emulator/api/health' "http://localhost:$($env:FRONTEND_PORT)/emulator/api/health"
}

function Check-Data([string] $Phase) {
    Expect-Eq "[$Phase] backend flyway V1..V3" (Sql 'backend-db' $BackendDbUser $BackendDbName "select string_agg(version||':'||success, ',' order by installed_rank) from flyway_schema_history where version is not null") '1:true,2:true,3:true'
    Expect-Eq "[$Phase] emulator flyway V1" (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select string_agg(version||':'||success, ',') from flyway_schema_history where version is not null") '1:true'
    Expect-Eq "[$Phase] backend seed" (Sql 'backend-db' $BackendDbUser $BackendDbName "select string_agg(username||'/'||role, ',' order by id) from demo_user") 'initiator/INITIATOR,operator/OPERATOR'
    Expect-Eq "[$Phase] emulator seed" (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select count(*) from emulator_setting where setting_key = 'instance.label'") '1'
}

function Run-Stack {
    Step "4. Clean Compose build/up ($VerifyProject, порты $($env:FRONTEND_PORT)/$($env:BACKEND_PORT)/$($env:EMULATOR_PORT))"
    $null = DcProbe @('down', '-v', '--remove-orphans')
    Dc @('build', '--pull')
    Dc @('up', '-d', '--wait', '--wait-timeout', '300')
    $running = @(& docker compose -p $VerifyProject ps --status running -q).Count
    if ($running -eq 5) { Pass 'запущено 5 контейнеров' } else { Fail "ожидалось 5 контейнеров, запущено $running" }
    Check-HealthAll
    Check-Data 'after up'

    Step '5. Серверное разграничение ролей (seed-пользователи, HTTP Basic)'
    $b = "http://localhost:$($env:BACKEND_PORT)"
    Expect-Code 401 'anonymous  /api/me' "$b/api/me"
    Expect-Code 200 'initiator  /api/initiator/access-probe' "$b/api/initiator/access-probe" 'initiator' 'initiator-demo'
    Expect-Code 403 'initiator  /api/operator/access-probe' "$b/api/operator/access-probe" 'initiator' 'initiator-demo'
    Expect-Code 200 'operator   /api/operator/access-probe' "$b/api/operator/access-probe" 'operator' 'operator-demo'
    Expect-Code 403 'operator   /api/initiator/access-probe' "$b/api/initiator/access-probe" 'operator' 'operator-demo'

    Step '5a. Идемпотентное создание задания (C02)'
    $taskKey = 'verify-' + (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ') + '-' + $PID
    $created = Post-Task $b $taskKey 'verify smoke'
    $taskId = ($created -split ' ')[1]
    Expect-Eq 'POST /api/initiator/tasks (новый ключ)' ((($created -split ' ')[0, 2]) -join ' ') '201 false'
    Expect-Eq 'повтор того же submit' (Post-Task $b $taskKey 'verify smoke') "200 $taskId true"
    Expect-Eq 'тот же ключ, другой payload' ((Post-Task $b $taskKey 'other payload') -split ' ')[0] '409'
    Expect-Eq 'task/idempotency/audit/outbox' (Sql 'backend-db' $BackendDbUser $BackendDbName "select (select count(*) from task where task_id = '$taskId')||'/'||(select count(*) from task_idempotency where task_id = '$taskId')||'/'||(select count(*) from task_audit_event where task_id = '$taskId')||'/'||(select count(*) from task_outbox where task_id = '$taskId' and status = 'PENDING')") '1/1/1/1'
    # C03: worker в обычном Compose выключен до появления эмулятора C04 — попыток доставки нет.
    Expect-Eq 'worker выключен: попыток доставки нет' (Sql 'backend-db' $BackendDbUser $BackendDbName "select count(*) from task_delivery_attempt") '0'
    Expect-Code 200 'operator GET /api/operator/tasks/{id}/attempts' "$b/api/operator/tasks/$taskId/attempts" 'operator' 'operator-demo'
    Expect-Eq 'operator POST /api/initiator/tasks' ((Post-Task $b "$taskKey-op" 'operator' 'operator' 'operator-demo') -split ' ')[0] '403'
    Expect-Code 200 'operator GET /api/operator/tasks/{id}/audit' "$b/api/operator/tasks/$taskId/audit" 'operator' 'operator-demo'

    Step '6. Изоляция БД: backend <-/-> emulator'
    if (DcProbe @('exec', '-T', 'backend', 'getent', 'hosts', 'emulator-db')) { Fail 'backend разрешает имя emulator-db' } else { Pass 'backend не видит emulator-db в сети' }
    if (DcProbe @('exec', '-T', 'emulator', 'getent', 'hosts', 'backend-db')) { Fail 'emulator разрешает имя backend-db' } else { Pass 'emulator не видит backend-db в сети' }
    if (DcProbe @('exec', '-T', 'backend', 'curl', '-s', '-m', '3', 'telnet://emulator-db:5432')) { Fail 'backend достучался до emulator-db:5432' } else { Pass 'backend: TCP emulator-db:5432 недоступен' }
    if (DcProbe @('exec', '-T', 'emulator', 'curl', '-s', '-m', '3', 'telnet://backend-db:5432')) { Fail 'emulator достучался до backend-db:5432' } else { Pass 'emulator: TCP backend-db:5432 недоступен' }
    Expect-Eq "роль '$BackendDbUser' в emulator-db" (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select count(*) from pg_roles where rolname = '$BackendDbUser'") '0'
    Expect-Eq "роль '$EmulatorDbUser' в backend-db" (Sql 'backend-db' $BackendDbUser $BackendDbName "select count(*) from pg_roles where rolname = '$EmulatorDbUser'") '0'
    Expect-Eq 'таблица demo_user в emulator-db' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select coalesce(to_regclass('public.demo_user')::text, 'absent')") 'absent'
    Expect-Eq 'таблица emulator_setting в backend-db' (Sql 'backend-db' $BackendDbUser $BackendDbName "select coalesce(to_regclass('public.emulator_setting')::text, 'absent')") 'absent'

    Step '7. Сохранность данных: restart и down/up без -v'
    $marker = 'verify-' + (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ')
    $bInstalled = Sql 'backend-db' $BackendDbUser $BackendDbName "select installed_on from flyway_schema_history where version = '1'"
    $eInstalled = Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select installed_on from flyway_schema_history where version = '1'"
    Sql 'backend-db' $BackendDbUser $BackendDbName "create table if not exists verify_marker(v text primary key); insert into verify_marker values ('$marker')" | Out-Null
    Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "insert into emulator_setting(setting_key, setting_value) values ('verify.marker', '$marker')" | Out-Null

    Dc @('restart')
    Dc @('up', '-d', '--wait', '--wait-timeout', '300')
    Check-HealthAll
    Check-Data 'after restart'

    Dc @('down')
    Dc @('up', '-d', '--wait', '--wait-timeout', '300')
    Check-HealthAll
    Check-Data 'after down/up'
    Expect-Eq 'backend marker' (Sql 'backend-db' $BackendDbUser $BackendDbName "select count(*) from verify_marker where v = '$marker'") '1'
    Expect-Eq 'emulator marker' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select count(*) from emulator_setting where setting_value = '$marker'") '1'
    Expect-Eq 'backend V1 не переприменялась' (Sql 'backend-db' $BackendDbUser $BackendDbName "select installed_on from flyway_schema_history where version = '1'") $bInstalled
    Expect-Eq 'emulator V1 не переприменялась' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select installed_on from flyway_schema_history where version = '1'") $eInstalled
    Expect-Eq 'повтор submit после down/up' (Post-Task $b $taskKey 'verify smoke') "200 $taskId true"

    if ($KeepStack) {
        Write-Host "Проверочный стек оставлен: docker compose -p $VerifyProject down -v"
    } else {
        Dc @('down', '-v', '--remove-orphans')
        Pass "проверочный стек $VerifyProject удалён (рабочие volume не затронуты)"
    }
}

try {
    foreach ($s in $Steps) {
        switch ($s) {
            'config' { Run-Config }
            'maven' { Run-Maven }
            'frontend' { Run-Frontend }
            'stack' { Run-Stack }
        }
    }
} catch {
    Fail "непредвиденная ошибка: $($_.Exception.Message)"
}
Write-Host ''
Write-Host "ВСЕ ПРОВЕРКИ ПРОЙДЕНЫ: $($Steps -join ', ')" -ForegroundColor Green
Set-Content -Path $ResultFile -Value "PASS $(Get-Date -Format o) $($Steps -join ',')" -Encoding UTF8
Stop-Transcript | Out-Null
