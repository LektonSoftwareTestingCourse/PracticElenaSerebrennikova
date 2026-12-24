# Финальная тестовая стратегия: СМП

## 1. Контекст и цель тестирования

СМП - симулятор процессингового центра из микросервисов, PostgreSQL и RabbitMQ.
Критический путь проходит через Gateway, Switch, Authorization и Card Management;
после авторизации результат асинхронно поступает в Transaction Logger, а события
Card Management - в Notification Service.

Цель финальной стратегии - зафиксировать какие уровни и сценарии реально проверены, какие дефекты найдены, как система
ведёт себя под штатной нагрузкой и какие риски остаются перед дальнейшим развитием.

Стратегия практики 2 описывала план и приоритеты до выполнения тестов:
глубокая проверка Authorization и Card Management, проверка сквозного стыка,
асинхронности и предполагаемых race condition. Эта стратегия сопоставляет план
с фактическими артефактами: unit/API/integration-тестами, E2E-прогонами,
баг-репортами, CI/Allure и нагрузочным smoke.

## 2. Карта покрытия

Пустая ячейка означает, что отдельного тестового файла для этого уровня в текущей работе нет.

| Требование / область | Unit | API | Интеграционные | E2E | Нагрузка |
|---|---|---|---|---|---|
| Authorization: баланс, лимиты и decline-коды | [AuthServiceImplTest.java](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) | [AuthorizationApiTest.java](../../services/api-tests/src/test/java/com/processing/apitests/AuthorizationApiTest.java) | [LimitUsageRepositoryIT.java](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) | [Practice7E2eTest.java](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/Practice7E2eTest.java) | [load-report.md](load-report.md) |
| Card Management: создание карты и баланс | [CardTest.java](../../services/card-management/src/test/java/com/processing/cardmanagement/models/CardTest.java) | [CardApiTest.java](../../services/api-tests/src/test/java/com/processing/apitests/CardApiTest.java) | [CardRepositoryIT.java](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) | [Practice7E2eTest.java](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/Practice7E2eTest.java) | [load-report.md](load-report.md) |
| Резервирование средств | [CardServiceImplTest.java](../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java) |  | [TransactionChainIT.java](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [Practice7E2eTest.java](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/Practice7E2eTest.java) | [load-report.md](load-report.md) |
| Возврат и идемпотентность rollback | [CardServiceImplTest.java](../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java) |  | [TransactionChainIT.java](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [Practice7E2eTest.java](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/Practice7E2eTest.java) | [load-report.md](load-report.md) |
| Switch: маршрутизация и публикация | [RouteServiceTest.java](../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java) | [SwitchApiTest.java](../../services/api-tests/src/test/java/com/processing/apitests/SwitchApiTest.java) |  | [Practice7E2eTest.java](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/Practice7E2eTest.java) | [load-report.md](load-report.md) |
| RabbitMQ, Logger и eventual consistency | [LoggerClientTest.java](../../services/switch/src/test/java/com/processing/service/LoggerClientTest.java) | [LoggerApiTest.java](../../services/api-tests/src/test/java/com/processing/apitests/LoggerApiTest.java) | [TransactionChainIT.java](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [Practice7E2eTest.java](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/Practice7E2eTest.java) | [load-report.md](load-report.md) |
| Наблюдаемость и отчётность |  |  |  |  |  |

### Фактически доступные CI-артефакты

### Ссылки на CI-прогоны

| Набор | Actions run |
|---|---|
| Run 1 | [51648767359](https://github.com/LektonSoftwareTestingCourse/PracticElenaSerebrennikova/actions/runs/51648767359) |
| Run 2 | [51652625579](https://github.com/LektonSoftwareTestingCourse/PracticElenaSerebrennikova/actions/runs/51652625579) |
| Run 3 | [51653831672](https://github.com/LektonSoftwareTestingCourse/PracticElenaSerebrennikova/actions/runs/51653831672) |

## 3. Карта рисков

Оценка отражает риск для денег, аудита и доступности критического пути.

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Чем закрыт |
|---|---|---|---|---|---|
| R-01 | Повторный rollback зачисляет деньги второй раз | Средняя | Критическое | Сетевой повтор возможен при таймауте клиента; дефект реально найден | SC-004, BR-004; конкурентный rollback не закрыт |
| R-02 | Отказанная операция `51` всё равно резервирует средства | Средняя | Критическое | Отдельные проверки баланса и резервирования находятся на стыке сервисов; дефект найден | SC-002, BR-001 |
| R-03 | Отказ `61` расходует дневной/месячный лимит | Средняя | Высокое | Счётчики обновляются в Authorization и могут повлиять на следующие операции; дефект найден | SC-003, BR-002 |
| R-04 | Отказ авторизации не попадает в Logger | Средняя | Высокое | Результат идёт через RabbitMQ и отдельный consumer; дефект найден | SC-003, BR-003; нагрузочный backlog ещё не измерен |
| R-05 | RabbitMQ consumer не успевает за publisher | Средняя | Высокое | Асинхронный след eventual-consistent и может накапливать очередь | SC-005 и локальный smoke после выполнения; soak-тест не закрыт |
| R-06 | Параллельные покупки по одной карте дают двойной reserve/lost update | Высокая | Критическое | ТЗ допускает неатомарность «проверить баланс → зарезервировать» | Не закрыт; нужен конкурентный E2E/load-сценарий |
| R-07 | Рост хвоста задержек вызывает retry и дополнительную нагрузку | Средняя | Высокое | p95/p99 важнее среднего; ретраи Switch увеличивают поток | E2E timeout checks; p95 ещё не измерен локально |
| R-08 | Низкое branch coverage в Card Management скрывает ветви денег | Высокая | Высокое | Фактическое покрытие 9,13%, ниже Switch и других модулей | JaCoCo; требуется расширить unit/API проверки |

## 4. Сводка дефектов практики 7

| ID | Заголовок | Severity | Звено | Статус |
|---|---|---|---|---|
| BR-001 | При отказе 51 покупка резервирует средства | Critical | Данные + асинхронный след | Воспроизведён 2/2 на `practice-7-bugs` |
| BR-002 | При отказе 61 изменяются счётчики лимитов | Major | Данные | Воспроизведён 2/2 на `practice-7-bugs` |
| BR-003 | Отказ 61 отсутствует в Transaction Logger | Major | Асинхронный след | Воспроизведён 2/2 на `practice-7-bugs` |
| BR-004 | Повторный rollback повторно зачисляет деньги | Critical | Ответ + данные + асинхронный след | Воспроизведён 2/2 на `practice-7-bugs` |

Два критических дефекта относятся непосредственно к денежной корректности.
Два major-дефекта нарушают лимитную модель и аудит отказов. Поэтому зелёный
обычный E2E-прогон необходим, но не является достаточным основанием для go/no-go:
нужно учитывать покрытие и результаты нагрузочного smoke.

## 5. Метрики и отчётность

### Allure

Workflow: [Practice 8 Allure](../../.github/workflows/practice-8-allure.yml).

![Allure Trend E2E](img/trend_e2e.png)

E2E Allure доступен в артефактах [Run 3](https://github.com/LektonSoftwareTestingCourse/PracticElenaSerebrennikova/actions/runs/51653831672).

### Тренд branch coverage

| CI-набор | Gateway | Switch | Authorization | Card Management |
|---|---:|---:|---:|---:|
| Run 1 | 15,06% | 79,17% | 15,74% | 9,13% |
| Run 2 | 15,06% | 79,17% | 15,74% | 9,13% |
| Run 3 | 15,06% | 79,17% | 15,74% | 9,13% |

За три CI-прогона branch coverage во всех четырёх модулях остался неизменным: Gateway - 15,06%, Switch - 79,17%, Authorization - 15,74%, Card Management - 9,13%. Тренд не показывает ни роста, ни падения покрытия, поскольку между запусками набор тестов не изменялся. Наиболее высокий показатель у Switch, а самые большие пробелы — у Card Management, Authorization и Gateway. Следовательно, дальнейшее увеличение покрытия целесообразно начать с Card Management и Authorization, уделив внимание бизнес-веткам резервирования, лимитов, отказов и возвратов.

### Нагрузочные метрики

Локальный smoke выполнен 25.12.2026 на обычной сборке с профилем observability:
5 RPS, warmup 60 секунд вне статистики, измерительная фаза 5 минут,
`NORMAL`, `start-continuous` + `stop`. Полный протокол и скриншоты - в
[load-report.md](load-report.md).

| Метрика | Порог | Факт | Вывод |
|---|---:|---:|---|
| Latency p95 | < 2 с | Gateway 88,3 ms; global 79,0 ms | Пройден |
| Error rate | < 1% | 0% 5xx; success rate 100% | Пройден |
| Throughput | Равен заданному RPS | 1494 / 300 = 4,98 транзакции/с; Gateway: 5,13 req/s | Пройден |
| Лаг асинхронного следа | Backlog не растёт монотонно | Ready 0, Unacked 0, DLQ 0 | Пройден |

## 6. Что осталось непроверенным

1. **Конкурентные покупки по одной карте.** Функциональные E2E выполняются
   последовательно; риск race condition между чтением баланса и reserve остаётся.
2. **Конкурентные rollback по одному RRN.** SC-004 проверяет последовательный
   повтор, но не два одновременных HTTP-запроса.
3. **Длительный soak-тест.** Нагрузочный smoke рассчитан на штатный поток,
   но утечки ресурсов и деградация через часы не подтверждены.
4. **Длительный soak-тест и нагрузка выше 5 RPS.** Smoke подтверждает поведение
   только в пятиминутном профиле 5 RPS; запас capacity и поведение через часы не доказаны.
5. **Отказ PostgreSQL и восстановление после его перезапуска.** Проверка RabbitMQ
   есть в SC-005, аналогичного сценария для базы нет.

## 7. Рекомендации

1. **Низкое покрытие Card Management (9,13%)** → добавить unit/API-тесты ветвей
   reserve/rollback, статусов карт и ошибок транзакций → повысить защиту денежного
   состояния и сделать branch coverage осмысленным.
2. **Риск двойного возврата** → добавить конкурентный тест двух rollback по одному
   RRN и проверку уникальности на уровне БД → исключить повторное зачисление при retry.
3. **Риск race condition при reserve** → включить параллельный нагрузочный сценарий
   по одной карте с проверкой баланса и числа резервов → обнаруживать двойное списание
   до релиза.
4. **Асинхронный backlog** → выполнять регулярный load-smoke с порогом роста очереди
   и лагом Logger → обнаруживать деградацию consumer до пользовательского инцидента.
