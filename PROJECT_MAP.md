# NullSpace — карта проекта

Клиент написан на **Kotlin** для **Android 10 и новее** (API 29+). Интерфейс сделан на **Jetpack Compose** с компонентами Material 3. Настройки сборки и зависимости находятся в `app/build.gradle.kts`.

Пути к файлам Kotlin ниже указаны от `app/src/main/java/com/mirage/vpn/`. Пути, начинающиеся с `app/`, идут от корня проекта.

## Запуск Xray и Hysteria 2

Служба `vpn/CoreVpnService.kt` выбирает ядро по профилю и настройкам, затем вызывает `engine.start()`.

- **Xray** — `core/XrayCoreEngine.kt` вызывает `runXray` из библиотеки `app/libs/libXray.aar`.
- **Hysteria 2** — `core/Hysteria2Engine.kt` запускает клиент через обязательный `libhy2guard.so`. После авторизации SOCKS5 метод `awaitReady` удаляет `hy2-vpn/active-*.json` до завершения запуска. Контроллер следит за каналом stdin, завершает клиент при смерти родителя и повторяет удаление при выходе. При создании служба под блокировкой туннеля удаляет оставшиеся файлы, включая старый `active.json`. Программа лежит в `app/src/main/jniLibs/arm64-v8a/libhysteria2.so`.
- Если включён режим `hy2ViaXray`, файл `core/Hysteria2XrayConverter.kt` преобразует настройки Hysteria 2 для Xray. Если подготовка конфигурации не удалась, служба переходит на отдельный процесс Hysteria 2.

## Как поднимается VPN-туннель (TUN)

1. При подключении из приложения `MainActivity.kt` проверяет разрешение на VPN через `VpnService.prepare()` и при необходимости запрашивает его у пользователя.
2. `vpn/CoreVpnService.kt` запускает выбранное ядро и ждёт, пока его локальный прокси SOCKS5 начнёт принимать подключения.
3. Служба задаёт адреса, маршруты и DNS через `VpnService.Builder`. Вызов `establish()` создаёт виртуальный сетевой интерфейс TUN.
4. `core/HevConfigGenerator.kt` готовит настройки моста, а `core/HevTunnelBridge.kt` запускает его с доступом к TUN. Мост передаёт трафик из TUN через SOCKS5 выбранному ядру, которое отправляет его на сервер.

## Контроль соединения

`CoreVpnService.startConnectionMonitor()` объединяет периодические HTTPS-проверки, сигналы зависания и проверку после смены сети. `core/LatencyTester.kt` выполняет запросы через SOCKS5 работающего ядра. `vpn/ConnectionMonitor.kt` определяет состояние сети и хранит попытки переключения до подтверждения связи. `vpn/FailoverSelector.kt` выбирает резервный профиль.

Состояние передаётся в `VpnStatusSnapshot.health` через `data/VpnIpc.kt` и `data/NullSpaceStorage.kt`. За отдельный канал предупреждений и действия отвечает `vpn/ConnectionAlerts.kt`. По умолчанию проверки выполняются каждые 15 секунд. После первого неудачного раунда проверка повторяется через 3 секунды.

В настройках можно включить адаптивный интервал. После успешной HTTPS-проверки
`vpn/MonitorSchedule.kt` может отложить следующий плановый раунд с учётом
двустороннего трафика HEV, состояния экрана и Doze (`60 с` при выключенном
экране, `180 с` в Doze без 15-секундных перепроверок). При длительном сбое
`outageRetryBackoffMs` достигает `300 с` при выключенном экране и в Doze.
`shouldTreatScreenOnAsUrgent` защищает от шторма проб при быстром мигании
экрана, сохраняя срочное пробуждение при сбое или после сна не короче
базового интервала. Смена сети и сигналы сбоя сохраняют приоритет.
Снимки HEV влияют только на расписание.

Единая политика выбора цели подключения задаётся в
`vpn/ServerSelectionPolicy.kt`: запоминаемый режим «Авто» выбирает сервер
без скрытой подмены отсутствующего ручного выбора первым профилем и не
нарушает границы выбранной группы. Плитка и `vpn/BootCompletedReceiver.kt`
используют свежие замеры для текущей сети. Без подходящего профиля
фоновый запуск пропускается. `SelectionScope` сохраняет режим и группу
на момент старта. `SessionReserve` и `AdaptivePolicySnapshot` используют
этот снимок для проверки перед сохранением резерва. В Release `vpn/VpnObservability.kt`
использует `NoOpVpnObservabilitySink` без лишнего логирования и аллокаций.

В BASE планировщик различает проверку текущего туннеля и проверку с правом
адаптивного поиска. Если маршрут UID пока неизвестен, включённый монитор
может подтвердить доступ через действующий SOCKS после проверки моста.
Это не разрешает запуск резерва или продвижение профиля. Когда Android
возвращает в default callback собственный VPN, трекер сверяет полное
наблюдение NOT_VPN и блокировку UID с живой сетью приложения и физической
сетью монитора. Потеря согласованности отзывает допуск. Смена режима или
эпохи сети разделяет серии ошибок. После Doze причина ожидания обновляется.

На доступной физической сети монитор выполняет HTTPS-проверку и при
отсутствии валидации Android. Автоматический failover по транспортному
сбою разрешён только на валидированной сети.

Если основная HTTPS-цель ещё не ответила через 750 мс, дополнительная
проверяется параллельно. При быстрой ошибке удалённой цели второй запрос
начинается сразу. При локальном отказе до запуска второй пробы раунд
завершается сразу. Когда идут обе пробы, достаточно одного HTTP 204
от исходной цели. Монитор не следует за редиректом и не ждёт закрытия
соединения после заголовков 204.

Повторные сигналы зависания, выход из Doze и изменение настроек не сокращают
паузу в 3 секунды до подтверждения сбоя. Смена сети сбрасывает предыдущую
попытку. Локальная диагностика может начаться сразу. При чередовании
разных ошибок после двух неудачных раундов приложение показывает, что
проверить доступ не удалось. Для смены сервера нужны два последовательных
раунда на одной ревизии валидированной сети, в каждом из которых обе цели
завершились транспортной ошибкой.

Команда «Подключить самый быстрый» сравнивает успешные замеры моложе
30 минут для текущего типа сети с учётом режима Hy2. Если таких замеров
нет, выполняется один цикл проверки. При неизвестном типе сети учитываются
только результаты этого цикла. Возраст замера и сеть видны в меню сервера.

При выборе резерва свежий успешный пинг на текущем типе сети имеет приоритет
над результатами с других сетей. Пинг считается свежим в течение 30 минут.
Старый успешный пинг остаётся запасным ориентиром. Свежий результат «Доступ не подтверждён» на текущем типе сети допускает
профиль к выбору после непроверенных. Результат с другой сети, без времени
или старше 30 минут равен непроверенному. Ошибка конфигурации исключает
профиль из резерва. Изменение конфигурации сбрасывает сохранённый пинг.
Для URL-теста и ручной проверки через SOCKS действуют одинаковые правила
свежести и типа сети. При автоматическом выборе служба сохраняет резерв после подтверждения связи,
если пользователь за это время не выбрал другой профиль. При ручном запуске
переход на резерв не меняет сохранённый выбор пользователя.

С активным наблюдателем интерфейса служба опрашивает счётчики HEV раз в секунду.
Без наблюдателя `statsPollIntervalMs` выбирает 2,5 или 5 секунд при включённом
экране (5 с при простое в адаптивном режиме), 15 или 30 секунд при выключенном
экране (30 с при простое в адаптивном режиме) и 30 секунд в Doze. При выключенном экране
и в Doze уведомление переходит на статический текст. Отдельная подписка
`EXTRA_LOGS_OBSERVER` включает передачу строк открытого журнала.
Запросы интерфейса и плитки получают актуальное состояние через IPC.
Снимок на диске обновляется при изменении состояния или его полей.
Служба объединяет запросы актуального состояния и дожидается освобождения
блокировки туннеля. Для устаревшего снимка открытая плитка повторяет запрос
до трёх раз. До ответа состояние связи остаётся неподтверждённым.

На Android 10 (API 29) трекер не определяет владельца VPN по UID.
Если Android возвращает собственный VPN вместо физической сети, поиск
резерва ждёт подтверждения маршрута. Обычный монитор может проверить
существующий туннель через SOCKS. Для адаптивного поиска требуется подтверждение физического маршрута.

Опциональная диагностика качества сохраняет локальную историю подтверждений,
транспортных сбоев и восстановлений по профилю, сети и ядру. Её признаки
деградации отображаются в журнале. Условия и формат описаны в
[`docs/VPN_TIMING.md`](docs/VPN_TIMING.md#диагностика-качества).

При сбое локального SOCKS5, ядра или HEV служба пытается восстановить тот же профиль. Ошибки ответа HTTP и проверки TLS сами по себе не запускают смену сервера. Для двух неуспешных транспортных проверок обеих целей в подтверждённой сети допускается одна автоматическая смена профиля до подтверждения связи. При временной остановке ядра с сохранённым TUN `vpn/HeldTunRecovery.kt` в обычном режиме допускает до трёх попыток на подтверждённой сети с увеличением паузы. После смены сети бюджет обновляется. Ручная остановка отменяет ожидание.

Если запрос состояния Xray завершается исключением, служба дополнительно
проверяет авторизацию SOCKS. Успешный запуск ядра или HEV после ремонта
переводит соединение в состояние проверки. Статус «Соединение восстановлено»
и запись о восстановлении появляются после успешного HTTPS-ответа.

## Подписки и маршрутизация

`data/ProfileConfigCache.kt` хранит результаты для пары из протокола и точного текста JSON. Слабые ссылки на строки позволяют удалить конфигурацию из памяти вместе с профилем. `parser/ProfileConfigValidator.kt` запоминает успешные структурные проверки, а `ui/ProtocolLabel.kt` повторно использует оформленные подписи из разрешённых значений. Изменённый JSON проходит проверку заново. `data/SubscriptionManager.kt` строит дополнительные индексы для сопоставления профилей только при отсутствии прямого совпадения ID.

`parser/SubscriptionMetadata.kt` разбирает заголовки прямого и туннельного ответа и комментарии списка URI. `ProviderDetails` хранится в группе через `LibraryJsonCodec`. Карточка использует `ui/ProviderPanel.kt` и `ui/SubscriptionUsage.kt`. Правила и ограничения описаны в [схеме подписки](docs/SUBSCRIPTION_SCHEMA.md).

`parser/SubscriptionRoute.kt` выбирает путь загрузки на весь цикл обновления подписки, включая повторы с другим User-Agent. При активном VPN запросы идут через SOCKS5 текущей сессии. Пока идёт переключение или трафик заблокирован, обновление откладывается. Прямой запрос допустим только при выключенном VPN без ожидающей команды запуска.

Устаревший флаг `bypassRu` удаляется при чтении настроек и игнорируется при восстановлении копии. `parser/XrayConfigSanitizer.kt` не создаёт для этих доменов отдельных маршрутов или DNS.

Команды в `vpn.command` хранят тип, порядковый номер, BOOT_COUNT и время
в наносекундах с момента загрузки. Под файловой блокировкой номер растёт
относительно предыдущей команды. Старые записи из двух полей читаются
как время с момента загрузки. Если процесс VPN отсутствует, нет данных
авторизации SOCKS и состояние отсутствует или STOPPED без удержания трафика,
неподтверждённый START блокирует импорт до 30 секунд в пределах одной загрузки.

## Интерфейс

`MainActivity.kt` отображает интерфейс и переключает вкладки «Главная» и «Настройки». Выбор профиля и логи открываются как вложенные экраны. Старые маршруты LIBRARY и SERVERS ведут на главную, где под кнопкой подключения отображаются подписки. Код экранов лежит в `ui/`.

- `HomeScreen.kt` — главная страница, выбор профиля и управление подписками. `SubscriptionCard.kt` показывает расход, данные провайдера и панель действий.
  Из меню профиля с неподтверждённым доступом можно запустить проверку
  через временный Xray в процессе интерфейса. Она использует обычную
  конфигурацию подключения, отдельный SOCKS и две HTTPS-цели.
  Политика TUN исключает UID NullSpace из собственного VPN. Для проверки
  нужна доступная приложению сеть вне VPN.
- `ProfileChoice.kt`, `ProfileSearch.kt` — представление выбранного и текущего профиля, поиск и фильтры. `ProfileRows.kt` и `ProfileHeaders.kt` содержат общие стили, строки профилей и заголовки групп для главной, выбора профиля и подписок. Синтетические превью находятся в `app/src/debug/java/com/mirage/vpn/ui/ProfilePreviews.kt`.
- `ConnectionPanel.kt` — состояния VPN, предупреждения и детали подключения.
- `Orbit.kt` — кнопка подключения, анимация орбиты, тумблеры и нижняя навигация. `OrbitArtwork.kt` рисует кнопку и спутник для приложения и превью. `HomeActions.kt` отображает скорости, сводку подписок и строку деталей подключения.
- `SettingsScreen.kt` — настройки.
- `LogsScreen.kt` — журнал работы, фильтры и подготовка TXT. Системный выбор файла и запись находятся в `MainActivity.kt`.
- `MainViewModel.kt` — состояние экранов и обработка действий пользователя.
- `NullSpaceTheme.kt` — оформление приложения.

## Адаптивное восстановление VPN

С версии 1.1.0 в Release и Debug доступен BASE с одним процессом `:adaptive0`. Параметр `adaptiveRecovery` по умолчанию выключен. Для автоматической смены сервера нужен также `autoFailoverEnabled`. [Настройки пользователя](docs/UI_NAVIGATION.md#восстановление-vpn) описывают расход трафика, поиск в других группах и локальную историю.

Политику определяют `data/AdaptiveModels.kt` и `vpn/adaptive/AdaptiveFeatures.kt`. В Release сохранённые согласия Debug не открывают второй слот, автоматический нативный Hy2 и эксперименты. При восстановлении резервной копии экспериментальные допуски сбрасываются. Проверки находятся в `ReleasePolicyTest` и `AdaptiveReleaseReadinessRegressionTest`.

При включённом запоминании `StrategyHistoryStore` сохраняет JSON в каталоге `noBackupFilesDir`. Для сети, профиля и политики используются идентификаторы HMAC-SHA256 с ключом Android Keystore. Метаданные, включая стратегию, время и счётчики, записываются открыто. Файл целиком не шифруется.

### Реализация и история внедрения

- `core/ActiveProbe.kt`, `core/LatencyTester.kt` (`probeRound`, `probeEndpointsRound`) и `vpn/adaptive/RoundEvidence.kt` сохраняют отдельные типизированные исходы обеих HTTPS-целей (стадия, вердикт, признак тайм-аута и отмены, монотонная длительность) без изменения правил существующего монитора и `VpnTiming`.
- `core/adaptive/ProfileCapabilities.kt`, `core/adaptive/StrategyProjector.kt` и `core/adaptive/AdaptivePlan.kt` выполняют отбор совместимых профилей по повторному разбору `rawUri` и статическим диапазонам IANA IPv4/IPv6, неизменяемую проекцию `BASE` и опциональную изоляцию контрольных доменов в `parser/XrayConfigSanitizer.kt` (`isolateControlTargets = false` по умолчанию).
- `data/Models.kt`, `data/AdaptiveModels.kt`, `data/LibraryJsonCodec.kt`, `data/BackupManager.kt`, `data/NullSpaceStorage.kt`, `data/AdaptiveLibraryStamp.kt`, `data/VpnIpc.kt` и `vpn/VpnStateSync.kt` поддерживают совместимую сериализацию адаптивных настроек и полей статуса VPN, сброс адаптивных полей при восстановлении копии/смене PID и случайную метку изменений библиотеки в `noBackupFilesDir`.
- `vpn/adaptive/AdaptiveLinkTracker.kt` и `vpn/adaptive/AttemptToken.kt` отслеживают фактическую сеть исключённого UID с эпохами `registrationEpoch`/`linkEpoch`, проверяют допуск на невалидированной сети (с отказом при портале, VPN или смене маршрута) и связывают токен попытки с идентичностью `RecoveryCoordinator`, не меняя `PhysicalLink.ready`.
- `vpn/adaptive/AdaptiveController.kt`, `vpn/adaptive/CandidatePlanner.kt`, `vpn/adaptive/SearchLedger.kt` и `vpn/FailoverSelector.kt` (`orderedForFailover`) реализуют чистый автомат переходов `reduce`, ленивый выбор кандидатов с разнообразием входов/групп и скользящие бюджеты/паузы (пока вне службы, за закрытым флагом).
- `vpn/adaptive/AdaptiveProbeService.kt` (`AdaptiveProbeService0` в `:adaptive0`), `vpn/adaptive/ProbeMessenger.kt`, `vpn/adaptive/CandidateProbePool.kt`, `core/ProbeAdmission.kt` и `core/DeepProfileProbe.kt` (`runTyped`) реализуют временную проверку Xray в отдельном процессе с общим файловым арбитражем с ручными проверками (`LatencyTester.testProfiles`/`testProfileDeep`), сторожевым таймером JNI и запретом запуска при неподтверждённой очистке (один слот, за закрытым флагом).
- `core/NativeCandidateProbe.kt`, `core/Hy2Process.kt` (`createHy2ProbeConfigFile`, `buildHy2ProbeCommand`, `sweepStaleHy2ProbeFiles`), `core/ProxyCoreEngine.kt` (`terminateProcess`, `closeProcessStreams`), `app/src/main/cpp/hy2_guard.c` (`libhy2guard.so`), `core/LatencyTester.kt` (`testHysteria2Profile`), `vpn/adaptive/AdaptiveNativeBasePolicy.kt`, `vpn/adaptive/CandidateProbePool.kt`, `vpn/adaptive/SearchLedger.kt`, `vpn/adaptive/CandidatePlanner.kt`, `vpn/adaptive/AdaptiveController.kt`, `vpn/adaptive/AdaptiveRuntime.kt`, `core/DeepProfileProbe.kt` и `vpn/CoreVpnService.kt` подключают единый process-wide `NativeCandidateProbe` в `:vpn` с сохранением `pendingProbeStops`/`UNCONFIRMED_CLEANUP` при пересоздании пула, отдельными PID-помеченными файлами в `hy2-probes/`, нативным ARM64-супервизором `libhy2guard.so` (`PR_SET_PDEATHSIG(SIGKILL)` + `POLLHUP` + удаление конфига без `finally`), fail-closed при отсутствии guard или неподтверждённой очистке; `native-only` BASE и `NEEDS_NATIVE` после подтверждённой очистки Xray требуют отдельной проверенной попытки, прав (`automaticNativeHy2Enabled` + согласие), действующей сети UID и бюджета проб (`X+H` допустим, `H+H` запрещён в планировщике и пуле), тайм-аут сети / грязная остановка / исчерпание бюджета / непроверенный основной fallback в адаптивных путях исключены, ручная Hy2 в `OFF` сохранена; `D6–D7` (`AdaptiveCoreContractTest`, `AdaptiveWorkerInstrumentedTest`, `AdaptiveParallelTest`, `AdaptiveNativeProbeInstrumentedTest`) подтверждены на ARM64 API 37, `AdaptiveFeatures.automaticNativeHy2Enabled = false` остаётся закрытым по умолчанию.
- `vpn/adaptive/AdaptiveFeatures.kt`, `vpn/adaptive/AdaptiveSession.kt`, `vpn/adaptive/AdaptiveRuntime.kt`, `vpn/adaptive/AdaptiveController.kt` (`WouldSwitch`), `vpn/ConnectionMonitor.kt`, `vpn/VpnTiming.kt` и `vpn/CoreVpnService.kt` встраивают единый цикл поиска с очередью завершений буфера 8 в `startConnectionMonitor` за закрытым пользовательским флагом и debug-переключателем сухого прогона (`WouldSwitch` без смены ядра, TUN и HEV, один слот `:adaptive0`, подавление одновременного legacy failover, учёт `AdaptiveFeatures.automaticNativeHy2Enabled = false`).
- `vpn/adaptive/AdaptiveDecision.kt`, `vpn/TunPolicy.kt` (`TunOwner.matchesCurrent`), `vpn/adaptive/AdaptiveFeatures.kt` (`isTestSwitchEnabled`), `vpn/adaptive/AdaptiveSession.kt`, `vpn/adaptive/AdaptiveRuntime.kt`, `vpn/adaptive/AdaptiveController.kt` (`AdmitRejected`), `vpn/VpnTiming.kt` и `vpn/CoreVpnService.kt` (`startRequestedProfile`, `connectLocked`, `prepareEngineAndConfig`, `ensureAdaptiveReady`, `holdOrStop`) реализуют принятие проверенного кандидата через `TunnelCommands.adopt` для debug-тестовой сессии с повторной сверкой токена/сети/библиотеки/политики TUN/очистки до принятия, сохранением действующего fd TUN, изоляцией контрольных доменов, подтверждением через основной SOCKS (`VERIFY -> WATCH`) и безопасным удержанием без каскада `Outage.next` и `HeldTunRecovery.claim` при ошибке после принятия (на этапе внедрения `AdaptiveFeatures.enabled = false`).
- `vpn/adaptive/HeldSearch.kt` (`HeldReason`, `RecoveryOwnerGate`, `HeldSearch`), `vpn/adaptive/AdaptiveDecision.kt` (`fromHeld`), `vpn/adaptive/AdaptiveSession.kt` (`markSwitchFailed`, `markRepairHeld`), `vpn/adaptive/AdaptiveController.kt` (`AdmitRejected` с повторным пробуждением в `HELD`), `vpn/adaptive/AdaptiveRuntime.kt` (`triggerTimerWake`), `parser/SubscriptionRoute.kt` (запрет прямой загрузки при `trafficHeld`) и `vpn/CoreVpnService.kt` (`holdOrStop`, `stopInternalLocked`, `repair`, `startConnectionMonitor`, `startHeldSearch`) реализуют единственного владельца восстановления на операцию и поиск при удержании TUN (`socksPort=0`, `trafficHeld=true`, очищенный SOCKS auth, возврат сети без `VALIDATED`, разделение живого ядра, чистого удержания TUN и неподтверждённой остановки `BLOCKED_LOCAL`, без смешивания с `HeldTunRecovery`; на этапе внедрения `AdaptiveFeatures.enabled = false`).
- `vpn/adaptive/HistoryKeyProvider.kt` (HMAC-SHA256 в Android Keystore `nullspace.adaptive.history.v1`, ленивое создание только при `adaptiveRemember=true`, безопасный отказ без дисковой памяти), `vpn/adaptive/NetworkHint.kt` (общая подсказка сети + опциональный MCC+MNC единственной активной SIM без новых разрешений), `vpn/adaptive/StrategyHistory.kt` (`StrategyHistory`, `StrategyHistoryStore`, `StrategyHistoryWriter`, `StableConfirmationTracker`, `AdaptiveProfilePromoter`), `vpn/adaptive/CandidatePlanner.kt`, `vpn/adaptive/AdaptiveRuntime.kt`, `data/NullSpaceStorage.kt` (`resetAdaptiveHistory`) и `vpn/CoreVpnService.kt` реализуют локальную память стратегий в `noBackupFilesDir/adaptive-history-v1.json` с межпроцессной блокировкой и служебным `minResetGeneration`, записью только после двух подтверждений основного пути с интервалом >= 10 с и безопасным сохранением выбранного резерва без перезаписи ручного выбора пользователя.
- `data/AdaptiveModels.kt`, `vpn/adaptive/AdaptiveFeatures.kt`, `data/ConnectionPresentation.kt`, `vpn/VpnStateSync.kt`, `vpn/NullSpaceTileService.kt`, `vpn/ConnectionAlerts.kt`, `ui/ConnectionPanel.kt`, `ui/SettingsScreen.kt`, `ui/HomeScreen.kt`, `ui/MainViewModel.kt`, `MainActivity.kt`, `data/NullSpaceLogger.kt`, `ui/LogsScreen.kt` и `core/Hysteria2Engine.kt` подключают пользовательское управление адаптивным восстановлением (с версии 1.1.0 в Release и Debug, 1 слот, только `BASE`, по умолчанию выключено), отображение фаз поиска/удержания/таймера/переподключения и возврата на `BASE`, запрет показа успеха на плитке при `trafficHeld`, уважение настроек уведомлений, а также очистку синтетических секретов, 64-hex хешей и сырого вывода процесса Hysteria 2 в логах и экспорте.
- `AndroidManifest.xml`, `vpn/adaptive/AdaptiveProbeService.kt` (`AdaptiveProbeService1` в `:adaptive1`), `vpn/adaptive/CandidateProbePool.kt`, `vpn/adaptive/CandidatePlanner.kt`, `vpn/adaptive/SearchLedger.kt` (`remainingProbeBudget`), `vpn/adaptive/AdaptiveController.kt`, `vpn/adaptive/AdaptiveRuntime.kt`, `vpn/adaptive/AdaptiveFeatures.kt` и `vpn/CoreVpnService.kt` реализуют второй пробный слот Xray с единым общим лимитом для `X+X` и `X+H`, общим `ProbeAdmission` на волну, ранним стартом при быстрой неудаче первого кандидата, отменой при готовом успехе и отключением второго слота при low-RAM, давлении памяти, погашенном экране, энергосбережении и Doze; из-за отсутствия полевых/стендовых замеров PSS и 30 пар на устройстве зафиксировано `AdaptiveFeatures.maxProbeSlots = 1`.
- Приёмка базового режима (карточка 12, `docs/VPN_EXPERIMENTS.md`, `docs/VPN_TIMING.md`, `AdaptiveAcceptanceTest`): лабораторное сравнение `0.4.0` vs текущая `OFF` vs `BASE` подтвердило отсутствие регрессий `OFF` и 30/30 восстановлений через 3-й вход при 0 ложных смен; из-за невыполненных `D+P` (MIUI `INSTALL_FAILED_USER_RESTRICTED`, нет стенда/Wi-Fi) на этом этапе **BASE был ограничен Debug**, **второй слот закрыт (`maxProbeSlots = 1`)**, **автоматический `NATIVE_HY2` закрыт (`automaticNativeHy2Enabled = false`)**.
- Экспериментальные проекции (раздел 13, закрыты отдельными `DEBUG`-флагами в `vpn/adaptive/AdaptiveFeatures.kt`, `approvedExperiments = emptySet()`):
  - `E1` (`TLS_RECORD_1`): `core/adaptive/TlsFragmentProjection.kt`, `ProfileCapabilities.kt`, `StrategyProjector.kt`, `AdaptivePlan.kt`, `AdaptiveTlsRecordTest` (`LocalTlsStand`).
  - `E1R` (REALITY + Vision): только лабораторный `AdaptiveRealityTest` (рабочая матрица сохраняет `BASE` до стендового подтверждения `E1` и собственного REALITY-стенда).
  - `E2` (`TCP_WRITE_1`): `TlsFragmentProjection.kt`, `ProfileCapabilities.kt`, `StrategyProjector.kt`, `AdaptivePlan.kt`, `AdaptiveTcpWriteTest`.
  - `E3` (`TLS_FP_FIREFOX`): `ProfileCapabilities.kt`, `StrategyProjector.kt`, `AdaptivePlan.kt`, `AdaptiveFingerprintTest`.
  - `E4` (`DNS_V4`/`DNS_V6`): `core/adaptive/EndpointProjection.kt`, `vpn/adaptive/EndpointResolver.kt`, `ProfileCapabilities.kt`, `StrategyProjector.kt`, `AdaptivePlan.kt`, `AdaptiveAddressTest` (флаг `allowEndpointDns = false` по умолчанию).
  - `E4b` (Xray Happy Eyeballs): только лабораторный `AdaptiveHappyEyeballsTest` за отдельным `DEBUG`-флагом `isHappyEyeballsLabEnabled` (не входит в общий список стратегий и не смешивается с `E4`).
  - `E5` (`GECKO_XRAY`): `core/Hysteria2XrayConverter.kt` (`allowGecko = false` по умолчанию, `packetSize = "512-1200"`), `core/EnginePlan.kt`, `ProfileCapabilities.kt`, `StrategyProjector.kt`, `AdaptivePlan.kt`, `Hy2PlanTest`, `AdaptiveGeckoTest` (за отдельным `DEBUG`-флагом `isGeckoXrayEnabled = false`, без влияния на Salamander, `mport` и штатный native fallback).
  - `E5b` (`HY2_NO_PARROT`): `core/Hysteria2XrayConverter.kt` (`disableChromeParrot = false` по умолчанию), `core/EnginePlan.kt`, `ProfileCapabilities.kt`, `StrategyProjector.kt`, `AdaptivePlan.kt`, `Hy2PlanTest`, `AdaptiveQuicParrotTest` (раздельно для native `quic.disableChromeParrot` и XH `quicParams.disableChromeParrot` за `DEBUG`-флагом `isHy2NoParrotEnabled = false`).
  - `E6` (проверка тела 64 КиБ): `core/Socks5Client.kt` (`httpGet(..., followRedirects = true)`), `Socks5PayloadProbeTest`, `AdaptivePayloadTest` (за отдельным `DEBUG`-флагом `isPayloadProbeLabEnabled = false`, без публичной цели по умолчанию и без автопереключения).
  - `E7` (`CHAIN_LAB`, цепочка Xray A→B): только тестовые `androidTest/.../adaptive/ChainProjection.kt` и `AdaptiveChainTest.kt` + `ChainSanitizeOrderTest` за отдельным `DEBUG`-флагом `isChainLabEnabled = false` (не входит в общий список стратегий и не строится автоматически на подписках).
