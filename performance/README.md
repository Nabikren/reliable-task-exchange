# Нагрузочный прогон 5000 / 20 (k6)

Методика, окружение, пороги и фактические результаты — в [docs/performance.md](../docs/performance.md).

## Запуск

Нужны только Docker Desktop / Docker Engine с Compose v2 и PowerShell 7+ (`pwsh`). Локальный k6 не нужен:
сценарии выполняет контейнер `grafana/k6:1.3.0`.

```powershell
pwsh -File performance/run-perf.ps1
```

Параметры (по умолчанию): `-Project rte-perf`, порты `-FrontendPort 24000 -BackendPort 29080 -EmulatorPort 29081`
(только `127.0.0.1`), `-Tasks 5000 -Vus 20`, `-ReadWarmup 20s -ReadDuration 150s`, `-Incidents 50`,
`-DrainTimeoutSec 1500`, `-SkipDrain`, `-KeepStack`.

Runner работает только со своим Compose-проектом: удаляет остатки прошлого прогона этого проекта, поднимает чистый
стек с ограниченным ожиданием health, при ошибке сохраняет логи Compose и в `finally` выполняет
`docker compose -p rte-perf down -v --remove-orphans`. Рабочий стек `reliable-task-exchange`, `rte-e2e`,
`rte-verify` и чужие проекты не затрагиваются. Собранные образы `rte-perf-*` остаются в кэше Docker (общие слои);
удалить их можно `docker image rm rte-perf-backend rte-perf-emulator rte-perf-frontend`.

Shell-варианта нет: проверен только PowerShell-runner на Windows. Сценарии k6 можно запускать и вручную против
любого стенда: `docker run --rm --network <project>_integration -v ${PWD}/performance/scenarios:/scripts:ro
-v ${PWD}/performance/results/manual:/results grafana/k6:1.3.0 run /scripts/read.js`.

## Сценарии

| Файл | Что делает |
|---|---|
| `scenarios/seed.js` | registry/ingress: ровно `TASKS` POST при `VUS` (shared-iterations), уникальные title/description и `Idempotency-Key` |
| `scenarios/verify.js` | весь реестр оператора через API: `totalItems`, различные `taskId` и `businessKey`, задания прогона, бизнес-статусы |
| `scenarios/read.js` | 20 VU без пауз: списки, карточки и отчёт инициатора, списки, карточки и инциденты оператора; ID из всего реестра |
| `scenarios/common.js` | базовый URL, Basic для публичных демо-учёток, компактная summary без тел ответов |

## Результаты

`performance/results/<yyyyMMdd-HHmmss>/` (игнорируется Git): `environment.json`, `k6-*.log`, `*-summary.json`,
`db-*.txt` (read-only агрегаты обеих БД), `drain-samples.csv`, `docker-stats-*.txt`, `runner-summary.json`,
при ошибке — `compose-logs.txt`. Учётные данные и тела ответов в артефакты не пишутся; `.env` не копируется.
