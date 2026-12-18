# subscription-billing

Сервис биллинга подписок и квот потребления для корпоративных клиентов: тарифные планы, организации, жизненный цикл
подписок, идемпотентный приём событий потребления, выставление и оплата счетов, транзакционный аудит.

Стек: Java 21, Gradle 8.14 (`./gradlew`), Spring Boot 4.0.7, Spring JDBC (`JdbcClient`), Flyway, H2 (режим PostgreSQL), JUnit 6.

```bash
./gradlew test
./gradlew bootRun
```

Эксплуатационные параметры, схема таблиц и перечень событий аудита описаны в [`docs/operations.md`](docs/operations.md).

## Пакеты `com.example.billing`

| Пакет | Назначение | Разрешённые зависимости |
|---|---|---|
| `domain` | `Money`, `Plan`, `Account`, `Subscription`, `UsageRecord`, `Invoice`, `Payment`, `Refund`, `OutboxEvent`, `PaymentGatewayEvent`, `AuditEvent`, `SubscriptionPolicy`, `InvoiceCalculator` | нет |
| `application` | транзакционные шаги и оркестраторы, порты хранилищ и шлюза, проверка подписи, валидация входа, `BillingException` | `domain` |
| `adapter.persistence` | SQL-репозитории на `JdbcClient` поверх миграций Flyway | `application`, `domain` |
| `adapter.web` | HTTP-контроллеры, JSON-представления, разбор тела вебхука, маппинг ошибок | `application`, `domain` |
| `adapter.gateway` | HTTP-клиент платёжного шлюза на `RestClient` с таймаутами и классификацией ответов | `application`, `domain` |
| `adapter.outbox` | публикация событий `outbox_events` в структурированный лог | `application`, `domain` |
| `adapter.scheduling` | фоновые задачи сверки зависших операций и публикации outbox (`@Scheduled`) | `application` |
| `config` | сборка бинов инфраструктуры (`Clock`, `IdGenerator`, репозитории, свойства) и сервисов | `adapter`, `application`, `domain` |

## Инварианты и соглашения

- Деньги хранятся в `Money` (`NUMERIC(14, 2)`), всегда два десятичных знака, округление `HALF_EVEN`. В JSON денежные поля передаются строкой `"120.50"`; значения с числом дробных знаков больше двух отвергаются.
- Время читается только через бин `Clock` (UTC). Расчётный период подписки — полуинтервал дат `[periodStart, periodEnd)` в UTC: один календарный месяц для `MONTHLY` и один год для `ANNUAL`.
- У активной организации (`AccountStatus.ACTIVE`) одновременно допускается не более одной неотменённой подписки (`ACTIVE` или `PAUSED`).
- Стоимость периода по тарифу составляет `seats × basePrice`, включённая квота периода — `seats × includedUnits`. При создании подписки в той же транзакции выпускается счёт `RECURRING` в статусе `OPEN`.
- Приём потребления идемпотентен по паре `(subscriptionId, idempotencyKey)`: первая запись возвращает `201` (`replayed: false`), повтор с теми же `metric`, `units`, `recordedAt` — `200` (`replayed: true`), повтор с другими параметрами — `409 IDEMPOTENCY_CONFLICT`.
- Закрытие периода (`close-period`) доступно для `ACTIVE`-подписки при `today >= periodEnd` (UTC): при `usedUnits > seats × includedUnits` выпускается счёт `OVERAGE`, период подписки сдвигается вперёд с проверкой оптимистической версии `version`, выпускается счёт `RECURRING` следующего периода.
- Оплата счёта через шлюз идемпотентна по `(invoiceId, idempotencyKey)` и всегда выполняется на полный `total` открытого счёта: запись `PENDING` фиксируется до HTTP-вызова, сам шлюз вызывается вне транзакции БД с таймаутами и экспоненциальными повторами (`initial-backoff × 2^(n−1)`, до `max-attempts`). Одновременно у счёта не более одного платежа `PENDING`; пока он существует, ручные `pay` и `void` отклоняются с `409 PAYMENT_IN_PROGRESS`.
- Вебхук шлюза проверяет подпись `Gateway-Signature` (`HMAC-SHA256` по сырым байтам `<t>.<rawBody>`) и окно `signature-tolerance` по `Clock` до разбора JSON, дедуплицирует принятые доставки по `eventId` в `payment_gateway_events` и переводит платёж из `PENDING` условно: за всё время жизни счёта формируется не более одного события `INVOICE_PAID`.
- События `INVOICE_PAID`, `PAYMENT_FAILED` и `PAYMENT_REFUNDED` записываются в `outbox_events` в одной транзакции со сменой состояния и публикуются фоновой задачей в порядке `seq` вне транзакции («хотя бы один раз»).
- Частичный возврат платежа идемпотентен по `(paymentId, idempotencyKey)` со сверкой `amount`: сумма успешных и ожидающих (`PENDING`) возвратов не превышает `amount` платежа даже под параллельными запросами; счёт после возврата остаётся `PAID`.
- Сверка зависших операций (`POST /api/payments/reconcile` и фоновая задача) опрашивает шлюз вне транзакции БД по платежам и возвратам `PENDING` с `createdAt <= clock.instant() − stuck-after` в порядке `seq`.
- Любой отказ возвращается в формате `{"error": "<КОД>", "detail": "<подробность>"}`: `400 VALIDATION` (`detail` — имя поля или `body`), `401` (`INVALID_SIGNATURE`, `STALE_SIGNATURE`), `404 NOT_FOUND`, `409` конфликт уникальности, состояния или блокировки (`PAYMENT_IN_PROGRESS`, `IDEMPOTENCY_CONFLICT`, `CONCURRENT_MODIFICATION`), `422` нарушение бизнес-правила (`INVOICE_NOT_OPEN`, `PAYMENT_NOT_REFUNDABLE`, `REFUND_EXCEEDS_PAYMENT`).

## HTTP API

| Метод и путь | Запрос | Ответ и коды отказа |
|---|---|---|
| `POST /api/plans` | `{"code", "name", "tier", "cycle", "basePrice", "includedUnits", "overageUnitPrice"}` | `201` тариф; `409 DUPLICATE_PLAN_CODE` |
| `GET /api/plans?activeOnly=false` | — | `200` список тарифов |
| `GET /api/plans/{code}` | — | `200` тариф; `404 NOT_FOUND` |
| `POST /api/plans/{code}/deactivate` | — | `200` деактивированный тариф |
| `POST /api/accounts` | `{"externalRef", "name"}` | `201` организация; `409 DUPLICATE_EXTERNAL_REF` |
| `GET /api/accounts/{accountId}` | — | `200` организация; `404 NOT_FOUND` |
| `POST /api/accounts/{accountId}/suspend` | — | `200` организация (`SUSPENDED`) |
| `POST /api/accounts/{accountId}/activate` | — | `200` организация (`ACTIVE`) |
| `GET /api/accounts/{accountId}/invoices` | — | `200` счета организации по времени выпуска |
| `POST /api/subscriptions` | `{"accountId", "planCode", "seats", "startDate"}` | `201` `{"subscription", "initialInvoice"}`; `409 ACTIVE_SUBSCRIPTION_EXISTS`; `422 ACCOUNT_SUSPENDED`, `PLAN_INACTIVE` |
| `GET /api/subscriptions/{subscriptionId}` | — | `200` подписка |
| `POST /api/subscriptions/{subscriptionId}/pause` | — | `200` подписка; `422 SUBSCRIPTION_NOT_ACTIVE` |
| `POST /api/subscriptions/{subscriptionId}/resume` | — | `200` подписка; `422 SUBSCRIPTION_NOT_PAUSED` |
| `POST /api/subscriptions/{subscriptionId}/cancel` | — | `200` подписка; `422 SUBSCRIPTION_ALREADY_CANCELED` |
| `POST /api/subscriptions/{subscriptionId}/close-period` | — | `200` `{"subscription", "renewalInvoice", "overageInvoice"}`; `422 SUBSCRIPTION_NOT_ACTIVE`, `PERIOD_NOT_ENDED` |
| `POST /api/subscriptions/{subscriptionId}/usage` | `{"idempotencyKey", "metric", "units", "recordedAt"}` | `201` новая запись / `200` повтор; `409 IDEMPOTENCY_CONFLICT`; `422 SUBSCRIPTION_NOT_ACTIVE`, `USAGE_OUTSIDE_PERIOD` |
| `GET /api/subscriptions/{subscriptionId}/usage` | — | `200` записи потребления подписки |
| `GET /api/subscriptions/{subscriptionId}/quota` | — | `200` снимок квоты текущего периода |
| `GET /api/invoices/{invoiceId}` | — | `200` счёт со строками |
| `POST /api/invoices/{invoiceId}/pay` | — | `200` оплаченный счёт (`PAID`); `409 PAYMENT_IN_PROGRESS`; `422 INVOICE_NOT_OPEN` |
| `POST /api/invoices/{invoiceId}/void` | — | `200` аннулированный счёт (`VOID`); `409 PAYMENT_IN_PROGRESS`; `422 INVOICE_NOT_OPEN` |
| `GET /api/audit-events?entityType=…&entityId=…` | — | `200` события аудита сущности в порядке записи |
| `POST /api/invoices/{invoiceId}/payments` | `{"idempotencyKey"}` | `201` завершённый платёж (`SUCCEEDED` / `FAILED`), `202` `PENDING`, `200` повтор (`replayed: true`); `404 NOT_FOUND`; `409 PAYMENT_IN_PROGRESS`; `422 INVOICE_NOT_OPEN` |
| `GET /api/invoices/{invoiceId}/payments` | — | `200` платежи счёта в порядке создания (`seq`); `404 NOT_FOUND` |
| `GET /api/payments/{paymentId}` | — | `200` платёж (`replayed: false`); `404 NOT_FOUND` |
| `POST /api/payments/{paymentId}/refunds` | `{"idempotencyKey", "amount"}` | `201` завершённый возврат (`SUCCEEDED` / `FAILED`), `202` `PENDING`, `200` повтор (`replayed: true`); `404 NOT_FOUND`; `409 IDEMPOTENCY_CONFLICT`; `422 PAYMENT_NOT_REFUNDABLE`, `REFUND_EXCEEDS_PAYMENT` |
| `GET /api/payments/{paymentId}/refunds` | — | `200` возвраты платежа в порядке создания (`seq`); `404 NOT_FOUND` |
| `POST /api/payments/reconcile` | — | `200` `{"checked", "succeeded", "failed", "stillPending"}` |
| `POST /api/payment-gateway/webhooks` | заголовок `Gateway-Signature: t=…,v1=…`, сырое JSON-тело события | `200` `{"eventId", "outcome"}` (`APPLIED`, `DUPLICATE`, `UNKNOWN_PAYMENT`, `ALREADY_FINAL`); `401 INVALID_SIGNATURE`, `STALE_SIGNATURE`; `400 VALIDATION` |
