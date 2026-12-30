# NullSpace

**[Скачать APK для Android ARM64](https://github.com/Enershinedev/NullSpace/releases/latest/download/NullSpace-arm64.apk)** · [Последний релиз и SHA-256](https://github.com/Enershinedev/NullSpace/releases/latest) · [Все версии](https://github.com/Enershinedev/NullSpace/releases)

VPN-клиент для Android 10 и новее на Kotlin и Jetpack Compose. В проект включены нативные библиотеки для **arm64-v8a**. Для подключения нужен собственный профиль или подписка.

## Возможности

- VLESS, VMess, Trojan и Shadowsocks через Xray-core. Hysteria 2 через Xray или нативное ядро.
- Импорт профилей, подписки, избранное и проверка задержки.
- Раздельное туннелирование, настройки DNS, IPv6 и MTU.
- Фоновые проверки доступности через VPN, уведомления и переключение на резервный сервер.

На главной выберите сервер в списке под кнопкой подключения. При работающем VPN подтвердите переключение на другой профиль. В разделе [«Подписки»](docs/UI_NAVIGATION.md) можно добавить подписку или ключ, управлять группами и проверить задержку. В разделе «Настройки → Проверка соединения» можно включить автопереключение серверов.

В версии 1.1.0 [восстановление VPN](docs/UI_NAVIGATION.md#восстановление-vpn) доступно и в Release. «Поиск при сбое» по умолчанию выключен. Проверка резерва расходует трафик и может временно занять дополнительное подключение по подписке.

Чтобы сохранить журнал, откройте «Настройки → Журнал событий → Сохранить TXT». Можно выгрузить до 400 последних строк или отфильтрованные записи. Перед передачей файла проверьте его содержимое на наличие личных данных.

## Сборка

Для разработки нужны JDK с поддержкой Java 21, Android SDK Platform 36 и Android SDK Build Tools 36.0.0. Gradle запускается через wrapper из репозитория. Путь к SDK можно указать в локальном файле `local.properties`.

На Windows из корня проекта выполните

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

Для Linux и macOS используйте `./gradlew` с теми же задачами. APK появится в `app/build/outputs/apk/debug/app-debug.apk`. Для установки на подключённое устройство с включённой отладкой по USB выполните

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Обновление поверх установленной версии требует совместимой подписи. Учитывайте это при переходе между debug и release. Не удаляйте приложение без резервной копии профилей.

## Версии и документация

Номер приложения и код сборки хранятся в [version.properties](version.properties). Список изменений доступен в [CHANGELOG.md](CHANGELOG.md).

- [Как выпустить новую версию](docs/RELEASING.md)
- [Правила работы с GitHub для агентов](AGENTS.md)
- [Карта проекта](PROJECT_MAP.md)
- [Контракты нативных библиотек](docs/CORE_API.md)
- [Формат подписок](docs/SUBSCRIPTION_SCHEMA.md)
- [Проверка обновлений и нативные компоненты](docs/UPDATE_CHECKS.md)

Сторонние компоненты проекта включают [libXray](https://github.com/XTLS/libXray), [Hysteria](https://github.com/apernet/hysteria) и [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel). Для них действуют условия соответствующих проектов.

Не прикладывайте к публичным отчётам об ошибках ссылки подписок, конфигурации серверов, ключи или полные журналы устройства.
