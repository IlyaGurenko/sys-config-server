# sys-config-server

Сервис централизованной конфигурации контура `itone-pipeline`. Периодически синхронизирует Git-репозиторий конфигураций (`config-server`), собирает итоговый словарь свойств по имени приложения и профилю и разворачивает секреты через HashiCorp Vault (KV v2 и Transit) и Jasypt.

## Стек

- **Язык:** Java 25 (`sourceCompatibility` / `targetCompatibility = 25`)
- **Фреймворк:** Quarkus `4.0.1` (`quarkus-arc`, `quarkus-config-yaml`, `quarkus-rest`, `quarkus-rest-jackson`, `quarkus-scheduler`)
- **Сборка:** Gradle `9.9.0`, упаковка `quarkus-app` (`build/quarkus-app/quarkus-run.jar`)
- **Парсинг и шифрование:** SnakeYAML (`SafeConstructor`), Jackson, Jasypt `1.9.3` (`PooledPBEStringEncryptor`, `PBEWithHMACSHA512AndAES_256`), `java.net.http.HttpClient` для HashiCorp Vault HTTP API, системный `git` через `ProcessBuilder`
- **База данных:** не используется (хранит локальный Git-клон и снимок в памяти)
- **Наблюдаемость:** Quarkus Logging, SmallRye Health (`/q/health`), Micrometer + Prometheus (`/q/metrics`), Quarkus OpenTelemetry (OTLP gRPC `4317`, sampler `parentbased_always_on`)
- **Тестирование:** `quarkus-junit`, `quarkus-junit5`, REST Assured

## Архитектура и логика работы

```text
Git repo (config-server)
       |  git clone / fetch --depth=1 + reset --hard (раз в 30s или POST /refresh)
       v
GitConfigService (AtomicReference<ConfigSnapshot>)
       |  сборка плоских ключей по приоритету файлов
       v
SecretResolutionService
  |-- vault:...         --> VaultSecretResolver        --> HashiCorp Vault KV v2 (/v1/<path>)
  |-- vault-transit:... --> VaultTransitSecretResolver --> HashiCorp Vault Transit (/v1/transit/decrypt/<key>)
  +-- ENC(...)          --> JasyptSecretResolver       --> локальное расшифровывание по мастер-паролю
       |
       v
ConfigResource (/api/v1/config/{application}[/{profile}]) --> JSON ConfigResponse + ETag
```

Основные компоненты:

- **Синхронизация с Git (`GitConfigService`):**
  - При старте (`StartupEvent`) и по расписанию `@Scheduled(every = "{sys-config-server.git.sync-interval:30s}", concurrentExecution = SKIP)` клонирует или обновляет локальный клон в `sys-config-server.git.local-dir` и фиксирует короткий хеш коммита в `ConfigSnapshot`.
  - После каждой синхронизации очищает кэши резолверов секретов (`SecretResolutionService.clearCaches()`).
  - При чтении YAML вложенные объекты разворачиваются в ключи через `.`, списки — в нотацию `[i]`.
- **Порядок наложения файлов (`GitConfigService.candidates`):**
  1. `application.{yaml,yml,properties}`
  2. `application-<profile>.{yaml,yml,properties}`
  3. `<application>/application.{yaml,yml,properties}`
  4. `<application>/<application>.{yaml,yml,properties}`
  5. `<application>/application-<profile>.{yaml,yml,properties}`
  6. `<application>/<application>-<profile>.{yaml,yml,properties}`
  Внутри каждого логического имени файлы читаются в порядке `.yaml` -> `.yml` -> `.properties`; последующий файл перезаписывает ключи предыдущего.
- **Разрешение секретов (`SecretResolutionService`):**
  - `VaultSecretResolver` (`name = "vault"`): ссылки `vault:<path>#<field>`, запрос `GET <vault.address>/v1/<path>`, чтение `data.data.<field>` с кэшированием в `ConcurrentHashMap`.
  - `VaultTransitSecretResolver` (`name = "vault"`): значения `vault-transit:<ciphertext>`, запрос `POST <vault.address>/v1/transit/decrypt/<transit-key>` (и `encrypt` для `/encrypt/vault`) с кэшированием в `ConcurrentHashMap`.
  - `JasyptSecretResolver` (`name = "jasypt"`): значения `ENC(<base64>)`, расшифровка с 1000 итерациями и случайными salt/IV.
  - Режим `mode`: `all` (Vault + Jasypt), `vault`, `jasypt`, `none`. При `strict = false` ошибка расшифровки логируется и возвращается исходное значение; при `strict = true` выбрасывается `IllegalStateException`.
- **Readiness-проба (`ConfigRepositoryHealthCheck`):** проверка `config-repository` возвращает `UP` и поле `version`, если выполнена хотя бы одна успешная синхронизация Git (`version != "none"`).

Прикладная метрика (`ConfigResource`): `itone_config_requests_total{application,profile}`.

## API и эндпоинты

HTTP-порт по умолчанию: локально `8888` (`SERVER_PORT`), в `docker-compose.yml` репозитория `8888:8080`, в `itone-pipeline` проброшен как `8086:8080`.

### Прикладные эндпоинты (`/api/v1/config`)

| Метод | Путь | Формат | Назначение |
|---|---|---|---|
| `GET` | `/api/v1/config/{application}/{profile}` | `application/json` | Итоговая конфигурация `ConfigResponse` (`application`, `profile`, `version`, `properties`) + заголовок `ETag: "<commit>"` |
| `GET` | `/api/v1/config/{application}` | `application/json` | Базовая конфигурация без профиля + заголовок `ETag` |
| `POST` | `/api/v1/config/refresh` | `204 No Content` | Внеочередная синхронизация с Git и сброс кэша секретов |
| `POST` | `/api/v1/config/encrypt` | `text/plain` -> `text/plain` | Шифрование строки через Jasypt (возвращает `ENC(...)`) |
| `POST` | `/api/v1/config/encrypt/vault` | `text/plain` -> `text/plain` | Шифрование строки через Vault Transit (возвращает `vault-transit:...`) |

### Служебные эндпоинты (тот же HTTP-порт)

- `GET /q/health`, `GET /q/health/live`, `GET /q/health/ready` (включает проверку `config-repository`);
- `GET /q/metrics` — метрики Prometheus.

Аутентификация входящих HTTP-запросов отсутствует (сервис работает внутри сети контура). При обращении к Vault передаётся заголовок `X-Vault-Token` и опционально `X-Vault-Namespace`.

## Конфигурация

Локальная конфигурация хранится в `src/main/resources/application.yml`.

| Переменная окружения | Свойство | По умолчанию (`application.yml`) | Назначение |
|---|---|---|---|
| `SERVER_PORT` | `quarkus.http.port` | `8888` (в Docker `8080`) | HTTP-порт сервера |
| `CONFIG_SERVER_GIT_REPO_URL` | `sys-config-server.git.repo-url` | `file:///D:/gpb_task/config-server` | URL Git-репозитория конфигов (в Docker `https://github.com/IlyaGurenko/config-server.git`) |
| `CONFIG_SERVER_GIT_BRANCH` | `sys-config-server.git.branch` | `main` | Ветка репозитория конфигов |
| `CONFIG_SERVER_GIT_LOCAL_DIR` | `sys-config-server.git.local-dir` | `D:/gpb_task/temp` (в Docker `/tmp/config-repo`) | Локальный каталог клона Git |
| `CONFIG_SERVER_GIT_SYNC_INTERVAL` | `sys-config-server.git.sync-interval` | `30s` | Период синхронизации с Git |
| `CONFIG_SERVER_SECRETS_MODE` | `sys-config-server.secrets.mode` | `all` (в `docker-compose.yml` `jasypt`) | Режим резолверов: `all`, `vault`, `jasypt`, `none` |
| `CONFIG_SERVER_SECRETS_STRICT` | `sys-config-server.secrets.strict` | `false` | Падать с ошибкой при неудачном разрешении секрета |
| `CONFIG_SERVER_SECRETS_VAULT_ADDRESS` | `sys-config-server.secrets.vault.address` | `http://127.0.0.1:8200` | Адрес HashiCorp Vault |
| `VAULT_TOKEN` | `sys-config-server.secrets.vault.token` | пусто | Токен доступа к Vault |
| `CONFIG_SERVER_SECRETS_VAULT_NAMESPACE` | `sys-config-server.secrets.vault.namespace` | пусто | Опциональный namespace Vault |
| `CONFIG_SERVER_SECRETS_VAULT_TRANSIT_KEY` | `sys-config-server.secrets.vault.transit-key` | `itone-config` | Имя ключа Vault Transit |
| `JASYPT_ENCRYPTOR_PASSWORD` | `sys-config-server.secrets.jasypt.password` | пусто | Мастер-пароль Jasypt (алгоритм `PBEWithHMACSHA512AndAES_256`) |
| `OTEL_SDK_DISABLED` | `quarkus.otel.sdk.disabled` | `false` (в `docker-compose.yml` `true`) | Отключение OpenTelemetry SDK |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `quarkus.otel.exporter.otlp.endpoint` | `http://localhost:4317` | OTLP gRPC-эндпоинт |

Логирование настроено в `application.yml`: консоль и файл `./logs/app.log` (ротация `.yyyy-MM-dd.gz`, 25 MB, до 3 архивов). Формат:

```text
%d{yyyy-MM-dd HH:mm:ss.SSS} [%t] %-5p %c{36} - %s%e%n
```

## Локальный запуск

Требуется **JDK 25** и установленный системный `git` в `PATH` (вызывается напрямую из `GitConfigService`).

1. Запуск в режиме разработки (Quarkus Dev Mode):

```bash
./gradlew quarkusDev
```

Windows PowerShell:

```powershell
.\gradlew.bat quarkusDev
```

2. Сборка и запуск `quarkus-run.jar`:

```bash
./gradlew clean build -x test
java -jar build/quarkus-app/quarkus-run.jar
```

3. Запуск через `docker-compose.yml` репозитория (публикует `8888:8080`, режим `jasypt` по умолчанию):

```bash
docker compose up -d --build
```

4. Проверка готовности, конфигурации и метрик:

```bash
curl http://localhost:8888/q/health/ready
curl http://localhost:8888/q/metrics
curl http://localhost:8888/api/v1/config/app-generator/docker
curl -X POST http://localhost:8888/api/v1/config/refresh
```

Шифрование секрета через Jasypt:

```bash
curl -X POST http://localhost:8888/api/v1/config/encrypt \
  -H "Content-Type: text/plain" \
  -d "root"
```

## Тестирование

Требуется **JDK 25** и установленный `git` в `PATH` (`GitConfigServiceTest` инициализирует временный локальный Git-репозиторий).

Запуск тестов (`GitConfigServiceTest`, `JasyptSecretResolverTest`, `VaultTransitSecretResolverTest`):

```bash
./gradlew test
```

Windows PowerShell:

```powershell
.\gradlew.bat test
```
