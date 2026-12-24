# Нагрузочный smoke: СМП

## Статус

Локальный нагрузочный smoke выполнен 25.12.2026 на обычной сборке с профилем
`observability`.

## 1. Профиль прогона

| Интенсивность (RPS) | Warmup | Измерительная фаза | Всего транзакций | Дата, стенд |
|---:|-------:|---:|---:|---|
| 5 RPS | 60 с | 300 с: `00:59:40–01:04:40` | 1494 транзакции; 1494 уникальных STAN | 25.12.2026, Docker Compose + observability |

Профиль использовал Terminal Simulator в режиме `start-continuous`.

## 2. Данные

- Перед прогоном: `docker compose down -v`.
- Стенд: `docker compose --profile observability up -d`.
- Пул: карты создаются через powershell -NoProfile -ExecutionPolicy Bypass -File .\demo-scripts\00b-reset-data.ps1
- До измерения выполнен warmup 60 секунд; его транзакции и ошибки не входят
  в расчёт четырёх метрик.

## 3. Метрики против порогов

| Метрика | Порог | Факт | Вывод |
|---|---:|---:|---|
| Latency p95 | < 2 с | Gateway: 88,3 ms; global: 79,0 ms; max на Gateway: 236 ms | Пройден: значения значительно ниже 2 с |
| Error rate | < 1% | 0% 5xx; Global Error Rate 0%; Success Rate 100% | Пройден |
| Throughput | Равен заданному RPS без провала | 1494 / 300 = 4,98 транзакции/с; Gateway: 5,13 req/s | Пройден: 99,6% ожидаемого объёма |
| Лаг асинхронного следа | Backlog не растёт монотонно; записи доходят до Logger | Ready: 0; Unacked: 0; DLQ: 0 после прогона | Пройден: постоянного backlog не наблюдается |

## 4. Наблюдения и изображения

Скриншоты сняты за интервал `2026-12-25 00:59:40–01:04:40`:

![Gateway metrics](img/gateway.png)

*Gateway RPS около 5,13 req/s, p95 88,3 ms, 5xx error rate 0%.*

![System overview](img/overview2.png)

*Общий p95 79,0 ms, global error rate 0%, success rate 100%.*

![RabbitMQ queues](img/rabbitMQqueues.png)

*Ready и Unacked равны 0, DLQ равен 0; backlog не сохраняется.*

Скриншоты используются вместе с числовыми фактами из таблицы. Все три изображения
показывают один временной диапазон измерительной фазы, без warmup.

## 5. Разбор отклонений

Измерительная фаза показала стабильный поток около 5 RPS без ошибок Gateway.
Gateway p95 88,3 ms и global p95 79,0 ms значительно ниже порога 2 секунды.
Очереди RabbitMQ не накопили постоянный backlog: после прогона Ready и Unacked
равны нулю, DLQ пуст. По доступным графикам признаков насыщения или деградации
за пятиминутный интервал не видно.

SQL по измерительному окну дал фактический результат: 1494 транзакции,
1494 уникальных STAN, 1494 `APPROVED`, 0 `DECLINED`.

## 6. Подсчёт транзакций по измерительному окну

```powershell
docker exec smp-postgres psql -U smp_user -d smp_db -c "
SELECT
    count(*) AS total_transactions,
    count(DISTINCT stan) AS unique_stan,
    min(created_at) AS first_transaction,
    max(created_at) AS last_transaction,
    count(*) FILTER (WHERE status = 'APPROVED') AS approved,
    count(*) FILTER (WHERE status = 'DECLINED') AS declined
FROM transactions
WHERE created_at >= TIMESTAMPTZ '2026-12-25 00:59:40+03'
  AND created_at <  TIMESTAMPTZ '2026-12-25 01:04:40+03';
"
```

Ожидание для профиля 5 RPS за 300 секунд - примерно 1500 транзакций.
Фактический результат: 1494 транзакции (99,6% ожидаемого объёма),
1494 уникальных STAN, 1494 `APPROVED`, 0 `DECLINED`.
