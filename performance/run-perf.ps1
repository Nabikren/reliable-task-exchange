<#
.SYNOPSIS
  Воспроизводимый нагрузочный прогон 5000 / 20 на изолированном Docker Compose (Windows PowerShell 7+).

.DESCRIPTION
  Этапы:
    0. контекст машины (OS, CPU/RAM, ресурсы Docker, версии Docker/Compose/k6, git HEAD) -> environment.json;
    1. чистый стек в отдельном Compose project (по умолчанию rte-perf) с loopback-портами 24000/29080/29081 и своими
       volumes; delivery worker выключен (RTE_DELIVERY_ENABLED=false) — профиль registry/ingress;
    2. seed: k6 shared-iterations, ровно 5000 POST /api/initiator/tasks при 20 VU, уникальные payload и ключи;
    3. проверка реестра через API (totalItems, различные taskId/businessKey) + read-only диагностика БД;
    4. restart backend без удаления volume и повторная проверка 5000;
    5. drain (end-to-end): backend пересоздаётся с включённым worker, первые N доставок эмулятор отклоняет
       (CONTENT_REJECTED -> инциденты), остальные исполняются и подтверждаются; ожидание с пределом времени;
    6. профиль чтения: 20 VU, warm-up + 150 с, шесть групп endpoint-ов;
    7. finally: при ошибке — логи Compose; удаляется ТОЛЬКО свой стек и его volumes.

  k6 запускается контейнером grafana/k6 в сети Compose (обращение к backend напрямую по имени сервиса).
  Результаты — в игнорируемый performance/results/<время>/. .env и секреты туда не копируются.

.EXAMPLE
  pwsh -File performance/run-perf.ps1
#>
[CmdletBinding()]
param(
  [string]$Project = 'rte-perf',
  [int]$FrontendPort = 24000,
  [int]$BackendPort = 29080,
  [int]$EmulatorPort = 29081,
  [int]$Tasks = 5000,
  [int]$Vus = 20,
  [string]$ReadWarmup = '20s',
  [string]$ReadDuration = '150s',
  [int]$Incidents = 50,
  [int]$WaitTimeoutSec = 600,
  [int]$DrainTimeoutSec = 1500,
  [string]$K6Image = 'grafana/k6:1.3.0',
  [switch]$SkipDrain,
  [switch]$KeepStack
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repo = Split-Path -Parent $PSScriptRoot
$scenarios = Join-Path $PSScriptRoot 'scenarios'
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$results = Join-Path $PSScriptRoot "results/$stamp"
New-Item -ItemType Directory -Force $results | Out-Null
$runId = "perf-$stamp"
$composeFile = Join-Path $repo 'docker-compose.yml'
$network = "${Project}_integration"
$backendUrl = "http://127.0.0.1:$BackendPort"
$emulatorUrl = "http://127.0.0.1:$EmulatorPort"
$log = Join-Path $results 'runner.log'
$summary = [ordered]@{ runId = $runId; project = $Project; startedAt = (Get-Date).ToString('o'); steps = [ordered]@{} }

function Write-Step([string]$text) {
  $line = "[{0}] {1}" -f (Get-Date -Format 'HH:mm:ss'), $text
  Write-Host $line
  Add-Content -Path $log -Value $line -Encoding utf8
}

# Окружение Compose только для дочерних процессов этого скрипта; значения явно перекрывают возможный .env.
$env:COMPOSE_PROJECT_NAME = $Project
$env:RTE_HOST_BIND_ADDRESS = '127.0.0.1'
$env:FRONTEND_PORT = "$FrontendPort"
$env:BACKEND_PORT = "$BackendPort"
$env:EMULATOR_PORT = "$EmulatorPort"
$env:RTE_DEMO_USERS_ENABLED = 'true'

function Invoke-Compose([string[]]$Arguments) {
  $ErrorActionPreference = 'Continue'  # stderr нативных команд — не исключение; коды проверяются явно
  & docker compose -p $Project -f $composeFile @Arguments 2>&1 | ForEach-Object { "$_" } | Tee-Object -FilePath (Join-Path $results 'compose.log') -Append | Out-Host
  return $LASTEXITCODE
}

function Invoke-K6([string]$Script, [hashtable]$Vars) {
  $ErrorActionPreference = 'Continue'  # stderr нативных команд — не исключение; коды проверяются явно
  $envArgs = @()
  foreach ($k in $Vars.Keys) { $envArgs += @('-e', "$k=$($Vars[$k])") }
  $name = [IO.Path]::GetFileNameWithoutExtension($Script)
  if ($Vars.ContainsKey('LABEL')) { $name = $Vars['LABEL'] }
  $out = Join-Path $results "k6-$name.log"
  & docker run --rm --network $network `
    -v "${scenarios}:/scripts:ro" -v "${results}:/results" `
    -e BASE_URL=http://backend:8080 @envArgs `
    $K6Image run --quiet "/scripts/$Script" *>&1 | Tee-Object -FilePath $out | Out-Host
  return $LASTEXITCODE
}

function Wait-Healthy([string]$Url, [int]$TimeoutSec) {
  $deadline = (Get-Date).AddSeconds($TimeoutSec)
  while ((Get-Date) -lt $deadline) {
    try {
      $r = Invoke-WebRequest -Uri $Url -TimeoutSec 5 -SkipHttpErrorCheck
      if ($r.StatusCode -eq 200) { return $true }
    } catch { }
    Start-Sleep -Seconds 2
  }
  return $false
}

function Get-Json([string]$Url, [string]$User) {
  $pair = if ($User -eq 'operator') { 'operator:operator-demo' } else { 'initiator:initiator-demo' }
  $auth = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($pair))
  return Invoke-RestMethod -Uri $Url -Headers @{ Authorization = $auth } -TimeoutSec 15
}

function Save-Stats([string]$Name) {
  $ErrorActionPreference = 'Continue'  # stderr нативных команд — не исключение; коды проверяются явно
  $file = Join-Path $results "docker-stats-$Name.txt"
  & docker stats --no-stream --format '{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}' |
    Where-Object { $_ -like "$Project-*" } | Set-Content -Path $file -Encoding utf8
}

function Invoke-DbDiagnostic([string]$Name) {
  $ErrorActionPreference = 'Continue'  # stderr нативных команд — не исключение; коды проверяются явно
  # Только чтение: транзакция READ ONLY, агрегаты без пользовательских данных.
  $sql = @'
BEGIN TRANSACTION READ ONLY;
SELECT 'task_rows', count(*) FROM task
UNION ALL SELECT 'task_distinct_task_id', count(DISTINCT task_id) FROM task
UNION ALL SELECT 'task_distinct_business_key', count(DISTINCT business_key) FROM task
UNION ALL SELECT 'idempotency_rows', count(*) FROM task_idempotency
UNION ALL SELECT 'idempotency_distinct_keys', count(DISTINCT (initiator_id, idempotency_key)) FROM task_idempotency
UNION ALL SELECT 'outbox_rows', count(*) FROM task_outbox;
COMMIT;
'@
  $file = Join-Path $results "db-backend-$Name.txt"
  $sql | & docker compose -p $Project -f $composeFile exec -T backend-db psql -U backend -d backend -At -F '=' -v ON_ERROR_STOP=1 |
    Set-Content -Path $file -Encoding utf8
  Get-Content $file | ForEach-Object { Write-Step "  db[$Name] $_" }
}

function Invoke-EmulatorDiagnostic([string]$Name) {
  $ErrorActionPreference = 'Continue'  # stderr нативных команд — не исключение; коды проверяются явно
  $sql = @'
BEGIN TRANSACTION READ ONLY;
SELECT 'ext_operation_rows', count(*) FROM ext_operation
UNION ALL SELECT 'ext_execution_rows', count(*) FROM ext_execution
UNION ALL SELECT 'ext_execution_distinct_business_key', count(DISTINCT business_key) FROM ext_execution;
COMMIT;
'@
  $file = Join-Path $results "db-emulator-$Name.txt"
  $sql | & docker compose -p $Project -f $composeFile exec -T emulator-db psql -U emulator -d emulator -At -F '=' -v ON_ERROR_STOP=1 |
    Set-Content -Path $file -Encoding utf8
  Get-Content $file | ForEach-Object { Write-Step "  emulator-db[$Name] $_" }
}

function Save-Environment {
  $ErrorActionPreference = 'Continue'  # stderr нативных команд — не исключение; коды проверяются явно
  $os = Get-CimInstance Win32_OperatingSystem
  $cpu = Get-CimInstance Win32_Processor | Select-Object -First 1
  $info = (& docker info --format '{{json .}}') | ConvertFrom-Json
  $backend = (& docker compose -p $Project -f $composeFile ps -q backend)
  $backendEnv = @()
  if ($backend) {
    $backendEnv = ((& docker inspect $backend --format '{{json .Config.Env}}') | ConvertFrom-Json) |
      Where-Object { $_ -like 'RTE_*' -and $_ -notmatch 'PASSWORD|SECRET|TOKEN' }
  }
  $jvm = if ($backend) { (& docker exec $backend sh -c 'java -XX:MaxRAMPercentage=75 -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " MaxHeapSize | ActiveProcessorCount "') -join '; ' } else { $null }
  $envInfo = [ordered]@{
    date = (Get-Date).ToString('o')
    timezone = (Get-TimeZone).Id
    os = "$($os.Caption) $($os.Version) (build $($os.BuildNumber))"
    cpu = $cpu.Name.Trim()
    cpuCores = $cpu.NumberOfCores
    cpuLogical = $cpu.NumberOfLogicalProcessors
    ramTotalGiB = [math]::Round($os.TotalVisibleMemorySize / 1MB, 1)
    docker = (& docker version --format 'client {{.Client.Version}} / server {{.Server.Version}}')
    compose = (& docker compose version --short)
    dockerEngineOs = $info.OperatingSystem
    dockerKernel = $info.KernelVersion
    dockerCpus = $info.NCPU
    dockerMemGiB = [math]::Round($info.MemTotal / 1GB, 1)
    k6 = ((& docker run --rm $K6Image version) -join ' ')
    k6Image = $K6Image
    gitHead = (& git -C $repo rev-parse HEAD)
    gitDirty = [bool](& git -C $repo status --porcelain)
    backendEnv = $backendEnv
    backendJvm = 'java -XX:MaxRAMPercentage=75 (backend/Dockerfile); ' + $jvm
    backendPool = 'HikariCP по умолчанию Spring Boot (maximumPoolSize=10); Tomcat по умолчанию (max threads 200)'
    deliveryWorker = 'RTE_DELIVERY_POLL_INTERVAL=1s, RTE_DELIVERY_BATCH_SIZE=10 (значения по умолчанию application.yml)'
    k6Network = "$network (k6 -> http://backend:8080, без frontend-proxy)"
  }
  $envInfo | ConvertTo-Json -Depth 4 | Set-Content -Path (Join-Path $results 'environment.json') -Encoding utf8
  return $envInfo
}

$failed = $false
try {
  Write-Step "Compose project $Project, порты $FrontendPort/$BackendPort/$EmulatorPort (127.0.0.1), результаты: $results"
  Invoke-Compose @('down', '-v', '--remove-orphans') | Out-Null  # остатки прерванного прогона этого же проекта

  Write-Step '1. Чистый стек, delivery worker выключен (registry/ingress)'
  $env:RTE_DELIVERY_ENABLED = 'false'
  if ((Invoke-Compose @('up', '-d', '--build', '--wait', '--wait-timeout', "$WaitTimeoutSec")) -ne 0) {
    throw 'Стек не стал healthy за отведённое время'
  }
  $envInfo = Save-Environment
  Write-Step ("   {0}; CPU {1} ({2}c/{3}t); RAM {4} GiB; Docker {5} CPU / {6} GiB; {7}" -f $envInfo.os, $envInfo.cpu, $envInfo.cpuCores, $envInfo.cpuLogical, $envInfo.ramTotalGiB, $envInfo.dockerCpus, $envInfo.dockerMemGiB, $envInfo.k6)
  Invoke-DbDiagnostic 'empty'

  Write-Step "2. Seed: $Tasks заданий, $Vus VU (shared-iterations)"
  $t0 = Get-Date
  $summary.steps.seed = @{ exitCode = (Invoke-K6 'seed.js' @{ TASKS = $Tasks; VUS = $Vus; RUN_ID = $runId }); seconds = [math]::Round(((Get-Date) - $t0).TotalSeconds, 1) }
  Save-Stats 'after-seed'

  Write-Step '3. Проверка реестра после seed'
  $summary.steps.verifyAfterSeed = @{ exitCode = (Invoke-K6 'verify.js' @{ EXPECTED = $Tasks; RUN_ID = $runId; LABEL = 'verify-after-seed' }) }
  Invoke-DbDiagnostic 'after-seed'

  Write-Step '4. Restart backend без удаления volume'
  if ((Invoke-Compose @('restart', 'backend')) -ne 0) { throw 'restart backend завершился ошибкой' }
  if (-not (Wait-Healthy "$backendUrl/api/health" 180)) { throw 'backend не ответил health после restart за 180 с' }
  $summary.steps.verifyAfterRestart = @{ exitCode = (Invoke-K6 'verify.js' @{ EXPECTED = $Tasks; RUN_ID = $runId; LABEL = 'verify-after-restart' }) }
  Invoke-DbDiagnostic 'after-restart'

  if (-not $SkipDrain) {
    Write-Step "5. Drain: worker включён, первые $Incidents доставок отклоняются эмулятором (CONTENT_REJECTED)"
    $plan = @{ deliveryMode = 'CONTENT_REJECTED'; deliveryRemaining = $Incidents; resultMode = 'NORMAL'; resultRemaining = 0; resultDelayMs = 0 } | ConvertTo-Json
    Invoke-RestMethod -Method Put -Uri "$emulatorUrl/api/control/fault-plan" -ContentType 'application/json' -Body $plan -TimeoutSec 15 | Out-Null
    $env:RTE_DELIVERY_ENABLED = 'true'
    $drainStart = Get-Date
    if ((Invoke-Compose @('up', '-d', '--no-deps', '--wait', '--wait-timeout', '300', 'backend')) -ne 0) { throw 'backend с включённым worker не стал healthy' }
    $samples = @()
    $deadline = $drainStart.AddSeconds($DrainTimeoutSec)
    $done = $false
    while ((Get-Date) -lt $deadline) {
      $completed = (Get-Json "$backendUrl/api/initiator/reports/completed?page=0&size=1" 'initiator').totalItems
      $open = (Get-Json "$backendUrl/api/operator/incidents?page=0&size=1" 'operator').totalItems
      $elapsed = [math]::Round(((Get-Date) - $drainStart).TotalSeconds, 0)
      $samples += [pscustomobject]@{ seconds = $elapsed; completed = $completed; openIncidents = $open }
      Write-Step "   drain t=${elapsed}s completed=$completed openIncidents=$open"
      if ($completed + $open -ge $Tasks) { $done = $true; break }
      Start-Sleep -Seconds 15
    }
    $samples | Export-Csv -Path (Join-Path $results 'drain-samples.csv') -NoTypeInformation -Encoding utf8
    Invoke-RestMethod -Method Post -Uri "$emulatorUrl/api/control/fault-plan/reset" -TimeoutSec 15 | Out-Null
    $summary.steps.drain = @{ completedAll = $done; seconds = [math]::Round(((Get-Date) - $drainStart).TotalSeconds, 1); last = $samples[-1] }
    if (-not $done) { Write-Step "   drain не завершился за $DrainTimeoutSec с — профиль чтения пойдёт на частично обработанных данных" }
    $summary.steps.verifyAfterDrain = @{ exitCode = (Invoke-K6 'verify.js' @{ EXPECTED = $Tasks; RUN_ID = $runId; LABEL = 'verify-after-drain' }) }
    Invoke-DbDiagnostic 'after-drain'
    Invoke-EmulatorDiagnostic 'after-drain'
  }

  Write-Step "6. Профиль чтения: $Vus VU, warm-up $ReadWarmup + $ReadDuration"
  $statsJob = Start-Job -ScriptBlock {
    param($project, $file)
    Start-Sleep -Seconds 90
    docker stats --no-stream --format '{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}' | Where-Object { $_ -like "$project-*" } | Set-Content -Path $file -Encoding utf8
  } -ArgumentList $Project, (Join-Path $results 'docker-stats-during-read.txt')
  $summary.steps.read = @{ exitCode = (Invoke-K6 'read.js' @{ VUS = $Vus; WARMUP = $ReadWarmup; DURATION = $ReadDuration; EXPECTED = $Tasks }) }
  Receive-Job $statsJob -Wait -AutoRemoveJob | Out-Null
}
catch {
  $failed = $true
  Write-Step "ОШИБКА: $($_.Exception.Message)"
  $summary.error = $_.Exception.Message
  $ErrorActionPreference = 'Continue'
  & docker compose -p $Project -f $composeFile logs --no-color --timestamps *>&1 | Set-Content -Path (Join-Path $results 'compose-logs.txt') -Encoding utf8
  Write-Step "   логи Compose сохранены: $(Join-Path $results 'compose-logs.txt')"
}
finally {
  $summary.finishedAt = (Get-Date).ToString('o')
  $summary | ConvertTo-Json -Depth 5 | Set-Content -Path (Join-Path $results 'runner-summary.json') -Encoding utf8
  if ($KeepStack) {
    Write-Step "Стек $Project оставлен (-KeepStack). Удаление: docker compose -p $Project down -v --remove-orphans"
  } else {
    Write-Step "Удаление стека $Project и его volumes"
    Invoke-Compose @('down', '-v', '--remove-orphans') | Out-Null
  }
  foreach ($name in 'COMPOSE_PROJECT_NAME', 'RTE_HOST_BIND_ADDRESS', 'FRONTEND_PORT', 'BACKEND_PORT', 'EMULATOR_PORT', 'RTE_DEMO_USERS_ENABLED', 'RTE_DELIVERY_ENABLED') {
    Remove-Item "Env:$name" -ErrorAction SilentlyContinue
  }
}

$codes = $summary.steps.Values | Where-Object { $_ -is [hashtable] -and $_.ContainsKey('exitCode') } | ForEach-Object { $_.exitCode }
if ($failed -or ($codes | Where-Object { $_ -ne 0 })) {
  Write-Step "Итог: есть проваленные шаги или пороги (коды k6: $($codes -join ', ')); подробности в $results"
  exit 1
}
Write-Step "Итог: все шаги и пороги пройдены; результаты в $results"
