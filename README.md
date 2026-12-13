# Bookio Backend

Сервер приложения школьной библиотеки Bookio. Для работы нужны Java 21 и Docker с Compose.

## Стек и архитектура

Kotlin, Ktor, PostgreSQL, Exposed, HikariCP и Flyway. Для сборки используется Gradle, для локальной базы данных — Docker Compose.

Код разделён на слои: `domain` содержит модели и правила предметной области, `application` — сценарии использования, `infrastructure` — работу с базой данных и другие реализации, `presentation` — HTTP-маршруты и DTO. Зависимости собираются в `bootstrap`.

## Локальный запуск

Скопируйте `.env.example` в `.env` и при необходимости измените локальные параметры. Запустите PostgreSQL:

```sh
docker compose up -d
```

Перед запуском приложения загрузите переменные из `.env` в окружение текущей оболочки. Например, в PowerShell:

```powershell
Get-Content .env | Where-Object { $_ -match '^([^#=]+)=(.*)$' } | ForEach-Object { [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process') }
.\gradlew.bat run
```

Проверить запуск можно запросом `GET http://localhost:8080/health`. Порт задаётся переменной `PORT`. При запуске приложение подключается к PostgreSQL и выполняет миграции Flyway из `src/main/resources/db/migration`.

`PUBLIC_ORIGIN` задаёт адрес для публичных ссылок на обложки. `COVER_STORAGE_PATH` задаёт каталог для WebP. Если у вас уже есть локальный `.env`, добавьте в него эти две переменные из `.env.example`.

### Создание библиотекаря

При запущенной PostgreSQL и загруженных в окружение переменных из `.env` соберите дистрибутив и запустите команду создания библиотекаря. В PowerShell:

```powershell
.\gradlew.bat installDist
.\build\install\Bookio-Backend\bin\Bookio-Backend.bat create-librarian
```

В Linux или macOS:

```sh
./gradlew installDist
./build/install/Bookio-Backend/bin/Bookio-Backend create-librarian
```

Команда запросит логин, ФИО и пароль. После создания библиотекарь может войти в приложение с этими данными.

## API

Базовый путь API — `/api/v1`. Контракт запросов и ответов описан в [OpenAPI](docs/openapi.yaml). Проверка доступности сервера: `GET /health`.

## Сборка и тесты

```sh
./gradlew build
./gradlew test
```

Для интеграционного теста требуется запущенный Docker. Данные PostgreSQL сохраняются в именованном volume Docker.
