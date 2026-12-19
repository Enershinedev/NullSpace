# NullSpace — карта проекта

Клиент написан на **Kotlin** для **Android 10 и новее** (API 29+). Интерфейс сделан на **Jetpack Compose** с компонентами Material 3. Настройки сборки и зависимости находятся в `app/build.gradle.kts`.

Пути к файлам Kotlin ниже указаны от `app/src/main/java/com/mirage/vpn/`. Пути, начинающиеся с `app/`, идут от корня проекта.

## Запуск Xray и Hysteria 2

Служба `vpn/CoreVpnService.kt` выбирает ядро по профилю и настройкам, затем вызывает `engine.start()`.

- **Xray** — `core/XrayCoreEngine.kt` вызывает `runXray` из библиотеки `app/libs/libXray.aar`.
- **Hysteria 2** — `core/Hysteria2Engine.kt` запускает отдельный процесс через `ProcessBuilder`. Программа лежит в `app/src/main/jniLibs/arm64-v8a/libhysteria2.so`.
- Если включён режим `hy2ViaXray`, файл `core/Hysteria2XrayConverter.kt` преобразует настройки Hysteria 2 для Xray. Если подготовка конфигурации не удалась, служба переходит на отдельный процесс Hysteria 2.

## Как поднимается VPN-туннель (TUN)

1. При подключении из приложения `MainActivity.kt` проверяет разрешение на VPN через `VpnService.prepare()` и при необходимости запрашивает его у пользователя.
2. `vpn/CoreVpnService.kt` запускает выбранное ядро и ждёт, пока его локальный прокси SOCKS5 начнёт принимать подключения.
3. Служба задаёт адреса, маршруты и DNS через `VpnService.Builder`. Вызов `establish()` создаёт виртуальный сетевой интерфейс TUN.
4. `core/HevConfigGenerator.kt` готовит настройки моста, а `core/HevTunnelBridge.kt` запускает его с доступом к TUN. Мост передаёт трафик из TUN через SOCKS5 выбранному ядру, которое отправляет его на сервер.

## Контроль соединения

`CoreVpnService.startConnectionMonitor()` объединяет периодические HTTPS-проверки, сигналы зависания и проверку после смены сети. `core/LatencyTester.kt` выполняет запросы через SOCKS5 работающего ядра. `vpn/ConnectionMonitor.kt` определяет состояние сети и хранит попытки переключения до подтверждения связи. `vpn/FailoverSelector.kt` выбирает резервный профиль.

Состояние передаётся в `VpnStatusSnapshot.health` через `data/VpnIpc.kt` и `data/MirageStorage.kt`. За отдельный канал предупреждений и действия отвечает `vpn/ConnectionAlerts.kt`. По умолчанию проверки выполняются каждые 15 секунд. После первого неудачного раунда проверка повторяется через 3 секунды.

## Интерфейс

`MainActivity.kt` отображает интерфейс и переключает вкладки. Код экранов лежит в `ui/`.

- `HomeScreen.kt` — главная страница, список серверов, подписки и пинг.
- `ConnectionPanel.kt` — состояния VPN, предупреждения и детали подключения.
- `Orbit.kt` — круглая кнопка подключения и нижняя навигация.
- `SettingsScreen.kt` — настройки.
- `LogsScreen.kt` — журнал работы, фильтры и подготовка TXT. Системный выбор файла и запись находятся в `MainActivity.kt`.
- `MainViewModel.kt` — состояние экранов и обработка действий пользователя.
- `MirageTheme.kt` — оформление приложения.
