# Практика 6. Интеграционное тестирование PostgreSQL и RabbitMQ

## 1. Граница уровней и почему H2 это не поймал бы

Unit-тесты проверяют бизнес-ветвления, формирование ответов, работу с отказами
клиентов и порядок вызовов. В существующем `AuthServiceImplTest` репозиторий
лимитов подменён: возвращаемые 0 и 1 позволяют проверить решение авторизации,
но не доказывают корректность SQL. Здесь `LimitUsageRepositoryIT` выполняет
настоящий `upsertLimitUsage` на PostgreSQL, включая `ON CONFLICT`, `DATE_TRUNC`,
генерацию UUID и ограничение `(pan, usage_date)`.

`CardRepositoryIT` проверяет доменный адаптер, MapStruct, JPA, реальные миграции
и PostgreSQL. `PoisonMessageIT` проверяет реальный обработчик Logger, брокер
и сохранение валидного события после ошибочного. `TransactionChainIT` проверяет
один успешный проход четырёх сервисов с внутренними проверками данных.
Комбинаторика бизнес-отказов, нагрузка и отдельные E2E-баг-репорты сюда не входят.

### Фактическое сравнение с H2

Локально выполнен SQL-эксперимент на H2 2.3.232 в режиме PostgreSQL через
`org.h2.tools.Shell`:

| Проверка | Наблюдение |
|---|---|
| INSERT и SELECT PAN/status | Успешно, прочитана добавленная строка |
| Вторая ACTIVE с тем же PAN и обычным UNIQUE | Ошибка 23505 |
| Повторное использование PAN после UPDATE в DELETED при обычном UNIQUE | Ошибка 23505: ограничение не учитывает статус |
| `CREATE UNIQUE INDEX ... ON cards(pan) WHERE status != 'DELETED'` | Синтаксическая ошибка 42000 |

Этот эксперимент показывает,
почему два простых зелёных теста на H2 недостаточны. Hibernate-схема из
`CardEntity` создаёт обычную уникальность PAN, а production-миграция V5.8 —
частичную. Отключение Flyway для H2 фактически меняет объект проверки.
В основном наборе Flyway включён, а H2 отсутствует.

## 2. Persistence-checklist

| Категория | Покрытие |
|---|---|
| Round-trip | `CardRepositoryIT`: все поля карты после commit и чтения в новой транзакции |
| Ограничения целостности | Дубликат ACTIVE PAN → `PanCollisionException`; прежняя строка сохранена |
| Частичный индекс | DELETED и новая ACTIVE с одним PAN сосуществуют; JPA возвращает активную |
| Миграции | Чистый PostgreSQL; проверяются восемь успешных версий 5.1–5.8 и определение индекса |
| Диалектный upsert | Первый INSERT, повторный UPDATE без дубликата, точное равенство дневному лимиту |
| Отказ без изменения | Превышение дневного лимита при INSERT/UPDATE; превышение месячного при UPDATE и на новом дне |
| Накопление по месяцу | Перенос месячной суммы между двумя днями |
| Транзакционность | Запись и чтение в разных транзакциях; чтение сквозных эффектов через JDBC |
| Асинхронная запись | Строка Logger с теми же PAN/RRN/STAN, суммой и комиссией |
| Брокер | Независимая probe-очередь подтверждает реальную публикацию события Switch |

Authorization использует `ddl-auto=update`: таблицу `limit_usage` создаёт
Hibernate, Flyway управляет sequence RRN. Тест не выдаёт генерацию этой таблицы
за проверку миграций. Конкурентные гонки и rollback распределённой цепочки
данным набором не проверяются.

## 3. Стратегия изоляции

- Каждый класс имеет статические `@Container`: PostgreSQL 16, при необходимости
  RabbitMQ 3.13. В сквозном тесте отдельный PostgreSQL общий для таблиц сервисов,
  как в стенде, и отдельная Docker-сеть. Контейнеры не переиспользуются между JVM.
- В `@BeforeEach` выполняется `TRUNCATE ... RESTART IDENTITY CASCADE`; очереди
  очищаются через purge; WireMock mappings и журнал запросов сбрасываются.
- Случайные числовые PAN/STAN и UUID исключают фиксированные бизнес-ключи.
  В сквозном сценарии RRN генерирует настоящий Authorization; проверки используют
  RRN из ответа вместе с PAN/STAN. В DTO входного запроса поля RRN нет.
- У JPA-срезов отключена внешняя транзакция `@DataJpaTest` через
  `Propagation.NOT_SUPPORTED`. Действия и чтение выполняются отдельными
  `TransactionTemplate`, а не одной откатываемой транзакцией теста.
- Асинхронные эффекты проверяются Awaitility: максимум 5 секунд, интервал 100 мс.
  Ошибки SQL не игнорируются, `Thread.sleep` и retries тестов отсутствуют.
- Сообщение из DLQ считывается сразу после ожидания количества сообщений;
  проверяются тело, messageId и `x-death` с причиной rejected и count=1.
  TTL 60 секунд сохранён. После этого проверяется успешная запись валидного DTO.

## 4. Диаграмма цепочки и особенности текущего кода

```mermaid
flowchart LR
    T[TransactionChainIT] -->|HTTP /api/internal/route| S[Switch]
    S -->|HTTP| A[Authorization]
    A -->|HTTP чтение и резерв| C[Card Management]
    A -->|GET /api/bin/400000| W[WireMock — unmanaged BIN Lookup]
    S -->|POST /api/simulator/merchant/fee| M[WireMock — unmanaged Merchant Acquirer]
    A --> P[(PostgreSQL — managed limit_usage)]
    C --> Q[(PostgreSQL — managed cards/reservations)]
    S --> R[RabbitMQ — managed]
    R --> L[Transaction Logger]
    L --> D[(PostgreSQL — managed transactions)]
    R --> B[Probe-очередь теста]
```


## 5. Запуск и результаты проверки

Из корня репозитория при доступных JDK 21, Maven и Docker:

```shell
mvn -B -f services/pom.xml -Pintegration-tests verify
mvn -B -f services/pom.xml -Pintegration-tests verify
```

Команда собирает приложения перед запуском цепочки, а Testcontainers сам
создаёт инфраструктуру и Docker-образы из собранных boot JAR. Ручная подготовка
карт, запуск Compose и настройка внешних сервисов не требуются.

Профиль `integration-tests` включает только необходимые модули. По умолчанию
`skipITs=true`, поэтому существующий лёгкий CI не запускает контейнеры.
Unit-тесты исполняет Surefire; классы `*IT` — Failsafe на `verify`.

Workflow `.github/workflows/integration-tests.yml` содержит job `integration-tests`
с двумя последовательными полными прогонами и отдельными артефактами отчётов.

Локальные Failsafe-отчёты: `services/{module}/target/failsafe-reports`.

### Локальная проверка 02.12.2026

Окружение: Windows 11, JDK 21.0.11, Maven 3.9.11, Docker Desktop Engine 29.10.1.
Оба полных успешных прогона: **BUILD SUCCESS**.

| Набор | Тестов | Ошибок / отказов |
|---|---:|---:|
| `CardRepositoryIT` | 4 | 0 / 0 |
| `LimitUsageRepositoryIT` | 5 | 0 / 0 |
| `PoisonMessageIT` | 1 | 0 / 0 |
| `TransactionChainIT` | 1 | 0 / 0 |
