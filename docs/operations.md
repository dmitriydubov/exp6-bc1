# Эксплуатация `subscription-billing`

Сводка конфигурации, таблиц реляционного хранилища и событий транзакционного аудита. Описание предметной модели и HTTP API приведено в [`README.md`](../README.md).

## Свойства конфигурации (`application.properties`)

| Свойство | Значение по умолчанию | Назначение |
|---|---|---|
| `spring.application.name` | `subscription-billing` | Имя сервиса в контексте Spring Boot |
| `spring.datasource.url` | `jdbc:h2:mem:billing;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1` | Встроенная БД H2 в режиме совместимости с PostgreSQL |
| `spring.datasource.driver-class-name` | `org.h2.Driver` | JDBC-драйвер хранилища |
| `spring.sql.init.mode` | `never` | Отключение инициализации `schema.sql` Spring Boot (схемой БД управляют миграции Flyway) |
| `billing.gateway.base-url` | `http://localhost:8099` | Базовый HTTP-адрес внешнего платёжного шлюза |
| `billing.gateway.connect-timeout` | `PT1S` | Таймаут установления TCP-соединения со шлюзом |
| `billing.gateway.read-timeout` | `PT2S` | Таймаут ожидания HTTP-ответа шлюза |
| `billing.gateway.max-attempts` | `3` | Максимальное число вызовов шлюза на одно списание или возврат (первый вызов и повторы) |
| `billing.gateway.initial-backoff` | `PT0.2S` | Пауза перед вторым вызовом шлюза; перед каждым следующим удваивается |
| `billing.gateway.currency` | `USD` | Валюта запросов списания в шлюз |
| `billing.gateway.webhook-secret` | `local-dev-secret` (`${BILLING_GATEWAY_WEBHOOK_SECRET:local-dev-secret}`) | Секрет HMAC-SHA256 подписи вебхуков; в эксплуатации задаётся переменной окружения `BILLING_GATEWAY_WEBHOOK_SECRET` |
| `billing.gateway.signature-tolerance` | `PT5M` | Максимально допустимое расхождение времени `t` подписи вебхука и `Clock` сервиса |
| `billing.payments.stuck-after` | `PT15M` | Возраст записи `PENDING`, начиная с которого платёж или возврат подлежит сверке |
| `billing.payments.reconcile-interval` | `PT1M` | Интервал и начальная задержка фоновой сверки зависших операций |
| `billing.outbox.publish-interval` | `PT1S` | Интервал и начальная задержка фоновой публикации событий из `outbox_events` |

## Реляционная схема (миграции Flyway `src/main/resources/db/migration/V1__baseline.sql`, `V2__payments.sql`)

| Таблица | Ключи и ограничения | Назначение |
|---|---|---|
| `plans` | `PRIMARY KEY (code)` | Каталог тарифных планов (`MONTHLY` / `ANNUAL`, базовая ставка за место, квота за место, ставка перерасхода) |
| `accounts` | `PRIMARY KEY (id)`, `UNIQUE (external_ref)` | Организации-клиенты и их статус (`ACTIVE`, `SUSPENDED`) |
| `subscriptions` | `PRIMARY KEY (id)`, `FOREIGN KEY (account_id, plan_code)`, поле `version` | Подписки, границы текущего периода `[period_start, period_end)` и версия оптимистической блокировки |
| `usage_records` | `PRIMARY KEY (id)`, `UNIQUE (subscription_id, idempotency_key)` | События потребления ресурсов с защитой от дублей |
| `invoices` | `PRIMARY KEY (id)`, `FOREIGN KEY (subscription_id, account_id)` | Выставленные счета (`RECURRING`, `OVERAGE`) и их статус (`OPEN`, `PAID`, `VOID`) |
| `invoice_lines` | `PRIMARY KEY (id)`, `FOREIGN KEY (invoice_id) ON DELETE CASCADE` | Строки счёта в порядке `line_order` |
| `audit_events` | `PRIMARY KEY (id)`, `UNIQUE (seq)` | Журнал доменных событий, записываемый в одной транзакции с изменением состояния |
| `payments` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, `UNIQUE (invoice_id, idempotency_key)`, `FOREIGN KEY (invoice_id, account_id)`, индекс `(status, created_at)` | Платежи по счетам, сумма возвратов, статус (`PENDING`, `SUCCEEDED`, `FAILED`, `PARTIALLY_REFUNDED`, `REFUNDED`), идентификатор списания шлюза и счётчик попыток |
| `refunds` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, `UNIQUE (payment_id, idempotency_key)`, `FOREIGN KEY (payment_id)`, индекс `(status, created_at)` | Частичные и полные возвраты платежей (`PENDING`, `SUCCEEDED`, `FAILED`) |
| `outbox_events` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, индекс `(published_at, seq)` | Транзакционный outbox событий для внешних сервисов с отметкой времени публикации `published_at` |
| `payment_gateway_events` | `PRIMARY KEY (event_id)` | Журнал принятых событий вебхука платёжного шлюза для идемпотентной дедупликации |
| `flyway_schema_history` | служебная таблица Flyway | История применённых версионных миграций схемы (`V1__baseline.sql`, `V2__payments.sql`) |

## События Outbox (`outbox_events`)

| `aggregate_type` | `event_type` | Поля JSON `payload` | Когда записывается |
|---|---|---|---|
| `INVOICE` | `INVOICE_PAID` | `{"invoiceId", "accountId", "subscriptionId", "paymentId", "amount", "paidAt"}` | Успешная оплата счёта через шлюз, вебхук `charge.succeeded` или сверку (не более одного раза на счёт) |
| `PAYMENT` | `PAYMENT_FAILED` | `{"paymentId", "invoiceId", "reason"}` | Отказ платежа (`DECLINED:…`, `GATEWAY_REJECTED:…`, `NOT_CHARGED`) |
| `PAYMENT` | `PAYMENT_REFUNDED` | `{"paymentId", "refundId", "amount", "refundedTotal"}` | Успешный возврат средств по платежу (ответ шлюза или сверка) |

## События аудита

| `entity_type` | `event_type` | Когда записывается |
|---|---|---|
| `ACCOUNT` | `ACCOUNT_CREATED` | Создание организации |
| `ACCOUNT` | `ACCOUNT_SUSPENDED` | Перевод активной организации в `SUSPENDED` |
| `ACCOUNT` | `ACCOUNT_ACTIVATED` | Возврат приостановленной организации в `ACTIVE` |
| `SUBSCRIPTION` | `SUBSCRIPTION_CREATED` | Оформление новой подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_PAUSED` | Приостановка активной подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_RESUMED` | Возобновление приостановленной подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_CANCELED` | Отмена подписки |
| `SUBSCRIPTION` | `PERIOD_CLOSED` | Закрытие расчётного периода и переход к следующему |
| `INVOICE` | `INVOICE_ISSUED` | Выпуск счёта (`RECURRING` или `OVERAGE`) |
| `INVOICE` | `INVOICE_PAID` | Оплата открытого счёта (вручную через `pay` или при успешном завершении платежа через шлюз, вебхук, сверку) |
| `INVOICE` | `INVOICE_VOIDED` | Аннулирование открытого счёта |
| `PAYMENT` | `PAYMENT_SUCCEEDED` | Успешное списание платежа по счёту (`invoiceId=…,amount=…,chargeId=…`) |
| `PAYMENT` | `PAYMENT_REFUNDED` | Успешный возврат по платежу (`refundId=…,amount=…,refundedTotal=…`) |
