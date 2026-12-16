# M3 Community v2

[Development roadmap](docs/v2/roadmap.md) · [Routing, transports and pipeline examples](docs/v2/rule-processing.md) · [API](docs/v2/api-contract.yaml) · [SLA and capacity alerts](docs/PROMETHEUS.md)

Stateless Java 21 service for accepting and executing published rule configurations. The service stores durable state in PostgreSQL and is independent of Enterprise.

```powershell
mvn test
mvn package
docker compose up --build
```

Configuration is validated and published through `/api/v2/configuration`; see `docs/v2/api-contract.yaml` and `docs/v2/configuration.example.json`.

Secrets use an external `M3_SECRET_KEY` (base64-encoded 32-byte key) or `M3_SECRET_KEY_FILE` containing that value. The environment variable takes precedence. Backup and restore requirements are in `docs/operations/backup-and-restore.md`.

Secret writes and metadata use an internal `SecretStore` interface backed by encrypted PostgreSQL values. SFTP credentials may instead be read from HashiCorp Vault KV v2; this is a read-only runtime integration, not a Vault administration or secret-write API. See `docs/SFTP.md` for the required token file, TLS and reference format.

For more than one Community replica, `M3_STORAGE_ROOT` must refer to the same shared volume or filesystem for every replica; container-local storage is not valid durable message storage.

Compose stores PostgreSQL and original messages in named `postgres-data` and `community-data` volumes. Back up both together as described in `docs/operations/backup-and-restore.md`; `docker compose down -v` deletes them. If an existing installation was created with an older Compose file, back up its database before recreating PostgreSQL: the new named volume does not automatically reuse its old anonymous volume. Restore the backup into the new volume before starting Community, and retain the old volume and backup until verification succeeds.

Set `M3_EXECUTION_GROUP` when running multiple logical execution groups. A worker only claims jobs assigned to its group; jobs already created retain their original group.

Set `M3_API_TOKEN` in non-local installations. Community then requires the same `X-M3-Service-Token` on all non-health API calls; Enterprise sends it from `COMMUNITY_SERVICE_TOKEN`.

PostgreSQL integration tests are opt-in via `M3_TEST_POSTGRES_URL`. Use an isolated test server with an `m3test`/`m3test` role granted `CREATEDB`: tests create and remove randomly named databases from `template0` without changing the database named in the URL. Abrupt termination may leave a test database behind. The full-storage test additionally requires an isolated small tmpfs through `M3_TEST_INGEST_TMPFS`; do not point it at a shared or production filesystem.

## Очередь и история

Планировщик использует три потока (`spring.task.scheduling.pool.size`), чтобы обход хранилища мог выполняться одновременно с приёмом и доставкой. Параллельность отправки настраивается отдельно.

За цикл одна реплика начинает до 32 доставок в течение 1 секунды. Уже начатые операции завершаются. После цикла действует обычная пауза `m3.delivery.fixed-delay-ms`. Настройки Spring Boot:

| Свойство | По умолчанию | Диапазон |
| --- | ---: | ---: |
| `m3.delivery.batch-size` | 32 | 1–1000 |
| `m3.delivery.batch-millis` | 1000 | 1–60000 мс |
| `m3.delivery.parallelism` | 1 | 1–32 |

Для прежнего режима задайте размер пакета и параллельность 1. Параллельность ограничена на реплику. При увеличении учитывайте лимиты получателей и пула БД. Правила SEQUENTIAL сохраняют проверку очередности. Аренда выдаётся непосредственно перед доставкой.

У источников directory и SFTP можно включить [архивирование после регистрации](docs/v2/rule-processing.md#архивирование-входящих-файлов). По умолчанию входные файлы остаются на месте.

Для поиска используйте `GET /api/v2/messages/search` и `GET /api/v2/jobs/page`. Передавайте `nextCursor` как `cursor` без изменения фильтров до конца списка. Состав выборки может меняться при смене статусов или удалении записей. Старые методы доступны. См. [контракт](docs/v2/api-contract.yaml).

Миграция V16 добавляет индексы и учёт объёма файлов без ссылок. Очистка проверяет до 64 объектов за транзакцию. В `GET /api/v2/metrics/summary` поле `orphanStorage` содержит число кандидатов `candidates`, объём `bytes` и максимальное ожидание `oldestSeconds`. Сведения о размере старых кандидатов заполняются при следующем обходе. Удаление сообщения возобновляет отсчёт для его файла и физических ссылок на него. Для старых записей без пути и при невозможности исключить общую ссылку срок начинается заново.

## Запуск в IntelliJ IDEA

1. Установите JDK 21 и откройте корневой `pom.xml` как Maven-проект. Дождитесь импорта зависимостей и выберите JDK 21 в настройках проекта.
2. Запустите PostgreSQL: `docker compose up -d postgres`. Конфигурация использует базу `m3` и пользователя `m3` с паролем `m3` на порту 5432.
3. В IDEA выберите конфигурацию **M3 Community** и нажмите Run или Debug. Сервис доступен на `http://localhost:8080`, проверка состояния — `http://localhost:8080/actuator/health`.

Для работы с секретами задайте в переменных окружения конфигурации `M3_SECRET_KEY` — собственный ключ из 32 байт в Base64. Данные сообщений по умолчанию сохраняются в `data/messages` относительно корня проекта. Тесты можно запускать из IDEA или командой `mvn test`; интеграционные тесты PostgreSQL требуют отдельного тестового сервера, как описано выше.
