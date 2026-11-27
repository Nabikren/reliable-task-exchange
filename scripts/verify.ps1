<#
.SYNOPSIS
  Полная воспроизводимая проверка этапов C01–C05 на Windows (PowerShell 5.1+ или 7+).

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
# Короткий таймаут ответа backend делает smoke потери ответа быстрым (lease 30 с > 2 с + 3 с + 2 с).
$env:RTE_DELIVERY_REQUEST_TIMEOUT = '3s'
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
function Get-Json([string] $Url, [string] $User = '', [string] $Password = '') {
    $headers = @{}
    if ($User) {
        $token = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${User}:${Password}"))
        $headers['Authorization'] = "Basic $token"
    }
    try { return Invoke-RestMethod -Uri $Url -Headers $headers -TimeoutSec 15 } catch { return $null }
}
function Put-Json([string] $Url, [string] $Body) {
    return Invoke-RestMethod -Uri $Url -Method Put -Body ([Text.Encoding]::UTF8.GetBytes($Body)) -ContentType 'application/json' -TimeoutSec 15
}
function Wait-For([string] $Desc, [scriptblock] $Condition, [int] $TimeoutSec = 60) {
    # Ограниченное ожидание асинхронного события (доставка worker, исполнение эмулятора).
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $value = & $Condition
        if ($value) { Pass "$Desc"; return $value }
        Start-Sleep -Milliseconds 500
    }
    Fail "${Desc}: не дождались за $TimeoutSec с"
}
function Task-Status([string] $BaseUrl, [string] $TaskId) {
    $t = Get-Json "$BaseUrl/api/initiator/tasks/$TaskId" 'initiator' 'initiator-demo'
    if ($t) { return [string] $t.status } else { return '' }
}
function Emulator-Count([string] $TaskId) {
    return Get-Json "http://localhost:$($env:EMULATOR_PORT)/api/diagnostics/execution-count?taskId=$TaskId"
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

function BSql([string] $Query) { return Sql 'backend-db' $BackendDbUser $BackendDbName $Query }
function ESql([string] $Query) { return Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName $Query }
function Business-Status([string] $BaseUrl, [string] $TaskId) {
    $t = Get-Json "$BaseUrl/api/initiator/tasks/$TaskId" 'initiator' 'initiator-demo'
    if ($t) { return [string] $t.businessStatus } else { return '' }
}
function Report-Has([string] $BaseUrl, [string] $TaskId) {
    $r = Get-Json "$BaseUrl/api/initiator/reports/completed?size=100" 'initiator' 'initiator-demo'
    return [bool] ($r -and @($r.items | Where-Object { $_.taskId -eq $TaskId }).Count -gt 0)
}
function Queue-Has([string] $BaseUrl, [string] $TaskId) {
    $r = Get-Json "$BaseUrl/api/operator/incidents?size=100" 'operator' 'operator-demo'
    return [bool] ($r -and @($r.items | Where-Object { $_.taskId -eq $TaskId }).Count -gt 0)
}
function Set-Plan([string] $EmulatorUrl, [string] $Json) { $null = Put-Json "$EmulatorUrl/api/control/fault-plan" $Json }
function New-Task([string] $BaseUrl, [string] $Key, [string] $Title) { return ((Post-Task $BaseUrl $Key $Title) -split ' ')[1] }
function Operator-Post([string] $Url, [string] $Key = '', [string] $Body = $null) {
    # Возвращает объект { Code; Json } (только ASCII в теле запроса).
    $token = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('operator:operator-demo'))
    $headers = @{ 'Authorization' = "Basic $token" }
    if ($Key) { $headers['Idempotency-Key'] = $Key }
    $params = @{ Uri = $Url; Method = 'Post'; Headers = $headers; UseBasicParsing = $true; TimeoutSec = 30 }
    if ($Body) { $params['Body'] = [Text.Encoding]::UTF8.GetBytes($Body); $params['ContentType'] = 'application/json' }
    try {
        $r = Invoke-WebRequest @params
        return [pscustomobject] @{ Code = [int] $r.StatusCode; Json = ($r.Content | ConvertFrom-Json) }
    } catch {
        if ($_.Exception.Response) { return [pscustomobject] @{ Code = [int] $_.Exception.Response.StatusCode; Json = $null } }
        return [pscustomobject] @{ Code = 0; Json = $null }
    }
}
function Codes-Of($Run) { return ((@($Run.discrepancies | ForEach-Object { [string] $_.code }) | Sort-Object) -join ',') }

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

function Get-HostIps([string] $Bind) {
    # HostIp всех опубликованных портов после интерполяции Compose. Пустой env-file: проверяется умолчание
    # docker-compose.yml, а не локальный .env.
    $empty = Join-Path $Root '.verify\empty.env'
    Set-Content -Path $empty -Value '' -Encoding ascii
    $saved = $env:RTE_HOST_BIND_ADDRESS
    try {
        if ($Bind) { $env:RTE_HOST_BIND_ADDRESS = $Bind } else { Remove-Item Env:RTE_HOST_BIND_ADDRESS -ErrorAction SilentlyContinue }
        $json = (& docker compose --env-file $empty config --format json) -join "`n"
        if ($LASTEXITCODE -ne 0) { Fail "docker compose config --format json (exit $LASTEXITCODE)" }
    } finally {
        if ($null -eq $saved) { Remove-Item Env:RTE_HOST_BIND_ADDRESS -ErrorAction SilentlyContinue } else { $env:RTE_HOST_BIND_ADDRESS = $saved }
    }
    $cfg = $json | ConvertFrom-Json
    $pairs = foreach ($svc in $cfg.services.PSObject.Properties) {
        foreach ($port in @($svc.Value.ports)) { if ($port) { "$($svc.Name)=$($port.host_ip)" } }
    }
    return (($pairs | Sort-Object) -join ',')
}

function Run-Config {
    Step '3. docker compose config'
    Invoke-Native 'docker' @('compose', 'config', '-q')
    Pass 'docker compose config'
    # G02-P2-003: по умолчанию все три host-порта (включая frontend-proxy к control API эмулятора) — только loopback.
    Expect-Eq 'HostIp по умолчанию' (Get-HostIps '') 'backend=127.0.0.1,emulator=127.0.0.1,frontend=127.0.0.1'
    Expect-Eq 'HostIp при RTE_HOST_BIND_ADDRESS=0.0.0.0' (Get-HostIps '0.0.0.0') 'backend=0.0.0.0,emulator=0.0.0.0,frontend=0.0.0.0'
}

function Check-Bindings {
    $bind = if ($env:RTE_HOST_BIND_ADDRESS) { $env:RTE_HOST_BIND_ADDRESS } else { EnvVal 'RTE_HOST_BIND_ADDRESS' '127.0.0.1' }
    Expect-Eq 'backend опубликован на' ((& docker compose -p $VerifyProject port backend 8080) -join ',') "${bind}:$($env:BACKEND_PORT)"
    Expect-Eq 'emulator опубликован на' ((& docker compose -p $VerifyProject port emulator 8081) -join ',') "${bind}:$($env:EMULATOR_PORT)"
    Expect-Eq 'frontend опубликован на' ((& docker compose -p $VerifyProject port frontend 80) -join ',') "${bind}:$($env:FRONTEND_PORT)"
}

function Check-HealthAll {
    Expect-Code 200 'backend  GET /api/health' "http://localhost:$($env:BACKEND_PORT)/api/health"
    Expect-Code 200 'emulator GET /api/health' "http://localhost:$($env:EMULATOR_PORT)/api/health"
    Expect-Code 200 'frontend GET /' "http://localhost:$($env:FRONTEND_PORT)/"
    Expect-Code 200 'frontend -> backend proxy /backend/api/health' "http://localhost:$($env:FRONTEND_PORT)/backend/api/health"
    Expect-Code 200 'frontend -> emulator proxy /emulator/api/health' "http://localhost:$($env:FRONTEND_PORT)/emulator/api/health"
}

function Check-Data([string] $Phase) {
    Expect-Eq "[$Phase] backend flyway V1..V6" (Sql 'backend-db' $BackendDbUser $BackendDbName "select string_agg(version||':'||success, ',' order by installed_rank) from flyway_schema_history where version is not null") '1:true,2:true,3:true,4:true,5:true,6:true'
    Expect-Eq "[$Phase] emulator flyway V1..V3" (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select string_agg(version||':'||success, ',' order by installed_rank) from flyway_schema_history where version is not null") '1:true,2:true,3:true'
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
    Check-Bindings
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
    Expect-Eq 'task/idempotency/TASK_CREATED/outbox' (Sql 'backend-db' $BackendDbUser $BackendDbName "select (select count(*) from task where task_id = '$taskId')||'/'||(select count(*) from task_idempotency where task_id = '$taskId')||'/'||(select count(*) from task_audit_event where task_id = '$taskId' and event_type = 'TASK_CREATED')||'/'||(select count(*) from task_outbox where task_id = '$taskId')") '1/1/1/1'
    Expect-Code 200 'operator GET /api/operator/tasks/{id}/attempts' "$b/api/operator/tasks/$taskId/attempts" 'operator' 'operator-demo'

    Step '5b. Доставка в эмулятор и независимая проверка однократного исполнения (C04)'
    $null = Wait-For 'backend: задание DELIVERY_ACCEPTED' { (Task-Status $b $taskId) -eq 'DELIVERY_ACCEPTED' } 60
    $op = Wait-For 'эмулятор: операция EXECUTED' { $c = Emulator-Count $taskId; if ($c -and $c.state -eq 'EXECUTED') { $c } } 30
    $businessKey = [string] $op.businessKey
    Expect-Eq 'эмулятор API: executionCount' ([string] $op.executionCount) '1'
    Expect-Eq 'эмулятор API: принятых попыток' ([string] $op.attemptCount) '1'
    Expect-Eq 'emulator-db SQL: исполнений businessKey' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select count(*) from ext_execution where business_key = '$businessKey'") '1'
    Expect-Eq 'attemptId backend = attemptId эмулятора' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select attempt_id from ext_delivery_attempt where business_key = '$businessKey'") (Sql 'backend-db' $BackendDbUser $BackendDbName "select attempt_id from task_delivery_attempt where task_id = '$taskId' and outcome = 'ACKNOWLEDGED'")
    Expect-Eq 'businessKey backend = businessKey эмулятора' (Sql 'backend-db' $BackendDbUser $BackendDbName "select business_key from task where task_id = '$taskId'") $businessKey
    Expect-Eq 'result outbox эмулятора: одна отправка результата' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select count(*) from ext_result_dispatch where business_key = '$businessKey'") '1'

    Step '5c. Потеря ответа после исполнения: новый attemptId, тот же businessKey, одно исполнение'
    $e = "http://localhost:$($env:EMULATOR_PORT)"
    $plan = Put-Json "$e/api/control/fault-plan" '{"deliveryMode":"LOSE_RESPONSE_AFTER_EXECUTION","deliveryRemaining":1,"resultMode":"NORMAL","resultRemaining":0,"resultDelayMs":0}'
    Expect-Eq 'fault plan установлен' ([string] $plan.deliveryMode) 'LOSE_RESPONSE_AFTER_EXECUTION'
    $lostKey = "$taskKey-lost"
    $lostId = ((Post-Task $b $lostKey 'verify lost response') -split ' ')[1]
    $lostOp = Wait-For 'эмулятор исполнил операцию до ACK' { $c = Emulator-Count $lostId; if ($c -and $c.executionCount -eq 1) { $c } } 30
    Expect-Eq 'backend ещё не получил ACK' (Sql 'backend-db' $BackendDbUser $BackendDbName "select count(*) from task_delivery_attempt where task_id = '$lostId' and outcome = 'ACKNOWLEDGED'") '0'
    $null = Wait-For 'backend: после повтора DELIVERY_ACCEPTED' { (Task-Status $b $lostId) -eq 'DELIVERY_ACCEPTED' } 90
    $lostBk = [string] $lostOp.businessKey
    Expect-Eq 'backend: первая попытка UNKNOWN, затем ACKNOWLEDGED' (Sql 'backend-db' $BackendDbUser $BackendDbName "select string_agg(outcome, ',' order by attempt_number) from task_delivery_attempt where task_id = '$lostId'") 'UNKNOWN,ACKNOWLEDGED'
    Expect-Eq 'попытки backend и эмулятора совпадают' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select string_agg(attempt_id::text, ',' order by attempt_id) from ext_delivery_attempt where business_key = '$lostBk'") (Sql 'backend-db' $BackendDbUser $BackendDbName "select string_agg(attempt_id::text, ',' order by attempt_id) from task_delivery_attempt where task_id = '$lostId'")
    Expect-Eq 'эмулятор: RESPONSE_LOST, затем ACK_SENT' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select string_agg(response_disposition, ',' order by accept_seq) from ext_delivery_attempt where business_key = '$lostBk'") 'RESPONSE_LOST,ACK_SENT'
    Expect-Eq 'эмулятор API: executionCount после повтора' ([string] (Emulator-Count $lostId).executionCount) '1'
    Expect-Eq 'emulator-db: максимум исполнений на businessKey' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select coalesce(max(c), 0) from (select count(*) c from ext_execution group by business_key) x") '1'
    Expect-Eq 'operator POST /api/initiator/tasks' ((Post-Task $b "$taskKey-op" 'operator' 'operator' 'operator-demo') -split ' ')[0] '403'
    Expect-Code 200 'operator GET /api/operator/tasks/{id}/audit' "$b/api/operator/tasks/$taskId/audit" 'operator' 'operator-demo'

    Step '5d. NORMAL: callback результата -> подтверждённое исполнение и отчёт (C05)'
    $null = Wait-For 'backend: задание COMPLETED (подтверждённый результат)' { (Business-Status $b $taskId) -eq 'COMPLETED' } 60
    $null = Wait-For 'отчёт выполненных содержит задание' { Report-Has $b $taskId } 10
    Expect-Eq 'эмулятор: отправка результата DELIVERED' (ESql "select string_agg(state, ',') from ext_result_dispatch where business_key = '$businessKey'") 'DELIVERED'
    Expect-Eq 'backend: receipt/сообщение/подтверждение' (BSql "select (select count(*) from task_result_receipt where task_id = '$taskId' and outcome = 'ACCEPTED')||'/'||(select count(*) from task_result_message where task_id = '$taskId')||'/'||(select count(*) from task_audit_event where task_id = '$taskId' and event_type = 'EXECUTION_CONFIRMED')") '1/1/1'
    Expect-Eq 'статус доставки остаётся отдельным (DELIVERY_ACCEPTED)' (Task-Status $b $taskId) 'DELIVERY_ACCEPTED'
    Expect-Eq 'эмулятор API: executionCount' ([string] (Emulator-Count $taskId).executionCount) '1'
    $null = Wait-For 'потерянный ответ: одно подтверждение исполнения' { (Business-Status $b $lostId) -eq 'COMPLETED' } 60
    Expect-Eq 'потерянный ответ: EXECUTION_CONFIRMED и executionCount' ("$(BSql "select count(*) from task_audit_event where task_id = '$lostId' and event_type = 'EXECUTION_CONFIRMED'")/$((Emulator-Count $lostId).executionCount)") '1/1'

    Step '5e. DUPLICATE: два receipt, одно логическое сообщение, одно подтверждение'
    Set-Plan $e '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"DUPLICATE","resultRemaining":1,"resultDelayMs":0}'
    $dupId = New-Task $b "$taskKey-dup" 'verify duplicate'
    $null = Wait-For 'DUPLICATE: два receipt (ACCEPTED, DUPLICATE)' { (BSql "select string_agg(outcome, ',' order by arrival_seq) from task_result_receipt where task_id = '$dupId'") -eq 'ACCEPTED,DUPLICATE' } 60
    Expect-Eq 'DUPLICATE: сообщений/подтверждений/исполнений' ("$(BSql "select (select count(*) from task_result_message where task_id = '$dupId')||'/'||(select count(*) from task_audit_event where task_id = '$dupId' and event_type = 'EXECUTION_CONFIRMED')")/$((Emulator-Count $dupId).executionCount)") '1/1/1'
    Expect-Eq 'DUPLICATE: бизнес-исход' (Business-Status $b $dupId) 'COMPLETED'
    Expect-Eq 'DUPLICATE: дубль с наибольшим arrival_seq — текущее вхождение (C05R1)' (BSql "select (r.current_arrival_seq = (select max(arrival_seq) from task_result_receipt x where x.task_id = r.task_id))::text||'/'||(r.confirmed_arrival_seq < r.current_arrival_seq)::text from task_result_state r where r.task_id = '$dupId'") 'true/true'

    Step '5f. OLD_AFTER_NEW: позднее STARTED — текущее по arrival order, подтверждение не откатилось'
    Set-Plan $e '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"OLD_AFTER_NEW","resultRemaining":1,"resultDelayMs":0}'
    $oldId = New-Task $b "$taskKey-old" 'verify old after new'
    $null = Wait-For 'OLD_AFTER_NEW: два принятых сообщения' { (BSql "select count(*) from task_result_message where task_id = '$oldId'") -eq '2' } 60
    Expect-Eq 'OLD_AFTER_NEW: текущее/подтверждённое' (BSql "select r.current_result_status||'/'||m.result_status from task_result_state r join task_result_message m on m.message_id = r.confirmed_message_id where r.task_id = '$oldId'") 'STARTED/COMPLETED'
    Expect-Eq 'OLD_AFTER_NEW: внешнее время позднего сообщения раньше' (BSql "select (select external_created_at from task_result_message where task_id = '$oldId' and result_status = 'STARTED') < (select external_created_at from task_result_message where task_id = '$oldId' and result_status = 'COMPLETED')") 't'
    Expect-Eq 'OLD_AFTER_NEW: бизнес-исход остаётся COMPLETED' (Business-Status $b $oldId) 'COMPLETED'

    Step '5g. MALFORMED: backend сохраняет отклонённый receipt (4xx), эмулятор паркует отправку без цикла'
    $malformedBefore = [int] (BSql "select count(*) from task_result_receipt where outcome = 'MALFORMED_JSON'")
    Set-Plan $e '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"MALFORMED","resultRemaining":1,"resultDelayMs":0}'
    $badId = New-Task $b "$taskKey-malformed" 'verify malformed'
    $badOp = Wait-For 'MALFORMED: эмулятор исполнил операцию' { $c = Emulator-Count $badId; if ($c -and $c.executionCount -eq 1) { $c } } 60
    $badBk = [string] $badOp.businessKey
    $null = Wait-For 'MALFORMED: отправка эмулятора PARKED (HTTP_400)' { (ESql "select state||':'||last_error_code from ext_result_dispatch where business_key = '$badBk'") -eq 'PARKED:HTTP_400' } 60
    Expect-Eq 'MALFORMED: backend сохранил receipt MALFORMED_JSON' (BSql "select count(*) from task_result_receipt where outcome = 'MALFORMED_JSON'") ([string] ($malformedBefore + 1))
    Start-Sleep -Seconds 3
    Expect-Eq 'MALFORMED: автоматического цикла нет (одна отправка)' (ESql "select count(*) from ext_result_send_attempt a join ext_result_dispatch d on d.dispatch_id = a.dispatch_id where d.business_key = '$badBk'") '1'
    Expect-Eq 'MALFORMED: задание не стало COMPLETED' (Business-Status $b $badId) 'IN_PROGRESS'
    if (Report-Has $b $badId) { Fail 'MALFORMED-задание попало в отчёт' } else { Pass 'MALFORMED-задание не в отчёте' }

    Step '5h. Resolve-without-result: инцидент закрыт, отчёт пуст; поздний COMPLETED включает задание'
    Set-Plan $e '{"deliveryMode":"CONTENT_REJECTED","deliveryRemaining":2,"resultMode":"NORMAL","resultRemaining":0,"resultDelayMs":0}'
    $resId = New-Task $b "$taskKey-resolve" 'verify resolve'
    $null = Wait-For 'задание DELIVERY_PROBLEM (422 эмулятора)' { (Task-Status $b $resId) -eq 'DELIVERY_PROBLEM' } 60
    $missId = New-Task $b "$taskKey-missing" 'verify missing operation'
    $null = Wait-For 'второе задание DELIVERY_PROBLEM' { (Task-Status $b $missId) -eq 'DELIVERY_PROBLEM' } 60
    $null = Wait-For 'инцидент в очереди оператора' { Queue-Has $b $resId } 10
    Expect-Eq 'бизнес-исход до закрытия' (Business-Status $b $resId) 'ACTION_REQUIRED'
    $r = Operator-Post "$b/api/operator/tasks/$resId/resolve-without-result" "$taskKey-resolve-op" '{"reason":"verify: closed without result"}'
    Expect-Eq 'resolve-without-result' "$($r.Code)/$($r.Json.newState)/$($r.Json.executionConfirmed)" '200/RESOLVED_WITHOUT_RESULT/False'
    $r = Operator-Post "$b/api/operator/tasks/$resId/resolve-without-result" "$taskKey-resolve-op" '{"reason":"verify: closed without result"}'
    Expect-Eq 'повтор resolve (идемпотентно)' "$($r.Code)/$($r.Json.replayed)" '200/True'
    if (Queue-Has $b $resId) { Fail 'инцидент остался в очереди' } else { Pass 'инцидент исчез из очереди' }
    if (Report-Has $b $resId) { Fail 'закрытое без результата задание в отчёте' } else { Pass 'отчёт не содержит закрытое без результата задание' }
    Expect-Eq 'бизнес-исход после закрытия' (Business-Status $b $resId) 'CLOSED_WITHOUT_RESULT'
    $r = Operator-Post "$b/api/operator/tasks/$resId/retry" "$taskKey-retry-op" '{"reason":"verify: partner fixed the data"}'
    Expect-Eq 'ручной повтор после закрытия' ([string] $r.Code) '202'
    $null = Wait-For 'поздний результат: задание COMPLETED' { (Business-Status $b $resId) -eq 'COMPLETED' } 90
    $null = Wait-For 'поздний результат: задание в отчёте' { Report-Has $b $resId } 10
    Expect-Eq 'аудит: закрытие и подтверждение' (BSql "select string_agg(event_type, ',' order by event_id) from task_audit_event where task_id = '$resId' and event_type in ('INCIDENT_OPENED','INCIDENT_RESOLVED_WITHOUT_RESULT','EXECUTION_CONFIRMED')") 'INCIDENT_OPENED,INCIDENT_RESOLVED_WITHOUT_RESULT,EXECUTION_CONFIRMED'

    Step '5i. Reconciliation через HTTP diagnostics API эмулятора (ничего не исправляет)'
    $r = Operator-Post "$b/api/operator/tasks/$taskId/reconciliations"
    Expect-Eq 'сверка NORMAL' "$($r.Code)/$($r.Json.status)" '201/MATCHED'
    $badStateQuery = "select t.status||'/'||o.status||'/'||(select count(*) from task_result_state r where r.task_id = t.task_id) from task t join task_outbox o on o.task_id = t.task_id where t.task_id = '$badId'"
    $beforeBad = BSql $badStateQuery
    $r = Operator-Post "$b/api/operator/tasks/$badId/reconciliations"
    Expect-Eq 'сверка MALFORMED: расхождения' "$($r.Code)/$($r.Json.status)/$(Codes-Of $r.Json)" '201/DISCREPANCIES_FOUND/EXECUTED_BUT_NOT_CONFIRMED,RESULT_DISPATCH_PARKED'
    Expect-Eq 'сверка ничего не изменила' (BSql $badStateQuery) $beforeBad
    $r = Operator-Post "$b/api/operator/tasks/$missId/reconciliations"
    Expect-Eq 'сверка: операции нет у эмулятора' "$($r.Code)/$($r.Json.status)/$(Codes-Of $r.Json)" '201/DISCREPANCIES_FOUND/EXTERNAL_OPERATION_MISSING'
    Expect-Eq 'снимки сверки сохранены' (BSql "select count(*) from task_reconciliation_run where task_id in ('$taskId','$badId','$missId')") '3'
    Expect-Code 401 'anonymous GET /api/operator/incidents' "$b/api/operator/incidents"
    Expect-Code 403 'initiator GET /api/operator/incidents' "$b/api/operator/incidents" 'initiator' 'initiator-demo'
    Set-Plan $e '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"NORMAL","resultRemaining":0,"resultDelayMs":0}'

    Step '6. Изоляция БД: backend <-/-> emulator'
    if (DcProbe @('exec', '-T', 'backend', 'getent', 'hosts', 'emulator-db')) { Fail 'backend разрешает имя emulator-db' } else { Pass 'backend не видит emulator-db в сети' }
    if (DcProbe @('exec', '-T', 'emulator', 'getent', 'hosts', 'backend-db')) { Fail 'emulator разрешает имя backend-db' } else { Pass 'emulator не видит backend-db в сети' }
    if (DcProbe @('exec', '-T', 'backend', 'curl', '-s', '-m', '3', 'telnet://emulator-db:5432')) { Fail 'backend достучался до emulator-db:5432' } else { Pass 'backend: TCP emulator-db:5432 недоступен' }
    if (DcProbe @('exec', '-T', 'emulator', 'curl', '-s', '-m', '3', 'telnet://backend-db:5432')) { Fail 'emulator достучался до backend-db:5432' } else { Pass 'emulator: TCP backend-db:5432 недоступен' }
    Expect-Eq "роль '$BackendDbUser' в emulator-db" (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select count(*) from pg_roles where rolname = '$BackendDbUser'") '0'
    Expect-Eq "роль '$EmulatorDbUser' в backend-db" (Sql 'backend-db' $BackendDbUser $BackendDbName "select count(*) from pg_roles where rolname = '$EmulatorDbUser'") '0'
    Expect-Eq 'таблица demo_user в emulator-db' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select coalesce(to_regclass('public.demo_user')::text, 'absent')") 'absent'
    Expect-Eq 'таблица emulator_setting в backend-db' (Sql 'backend-db' $BackendDbUser $BackendDbName "select coalesce(to_regclass('public.emulator_setting')::text, 'absent')") 'absent'
    Expect-Eq 'таблица ext_operation в backend-db' (Sql 'backend-db' $BackendDbUser $BackendDbName "select coalesce(to_regclass('public.ext_operation')::text, 'absent')") 'absent'
    Expect-Eq 'таблица task в emulator-db' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select coalesce(to_regclass('public.task')::text, 'absent')") 'absent'

    Step '7. Сохранность данных: restart и down/up без -v'
    $marker = 'verify-' + (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssZ')
    $bInstalled = Sql 'backend-db' $BackendDbUser $BackendDbName "select installed_on from flyway_schema_history where version = '1'"
    $eInstalled = Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "select installed_on from flyway_schema_history where version = '1'"
    Sql 'backend-db' $BackendDbUser $BackendDbName "create table if not exists verify_marker(v text primary key); insert into verify_marker values ('$marker')" | Out-Null
    Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName "insert into emulator_setting(setting_key, setting_value) values ('verify.marker', '$marker')" | Out-Null
    # Fault plan эмулятора (result-режим не влияет на доставку) и внешние операции должны пережить рестарт.
    $null = Put-Json "$e/api/control/fault-plan" '{"deliveryMode":"NORMAL","deliveryRemaining":0,"resultMode":"DELAYED","resultRemaining":9,"resultDelayMs":1500}'
    $emuQuery = "select string_agg(o.business_key||':'||o.state||':'||(select count(*) from ext_execution x where x.business_key = o.business_key)||':'||(select count(*) from ext_delivery_attempt a where a.business_key = o.business_key), ',' order by o.business_key) from ext_operation o"
    $emuState = Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName $emuQuery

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
    Expect-Eq 'эмулятор: операции, исполнения и попытки после down/up' (Sql 'emulator-db' $EmulatorDbUser $EmulatorDbName $emuQuery) $emuState
    $planAfter = Get-Json "$e/api/control/fault-plan"
    Expect-Eq 'эмулятор: fault plan после down/up' "$($planAfter.resultMode)/$($planAfter.resultRemaining)/$($planAfter.resultDelayMs)" 'DELAYED/9/1500'
    $null = Invoke-RestMethod -Uri "$e/api/control/fault-plan/reset" -Method Post -TimeoutSec 15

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
