# CarAALink — итоги ревью и выполненных доработок

Дата: 2026-11-27  
Область: локальная рабочая копия `D:\CarAALink` (личное использование, без `git commit` и `git push`).

---

## 1. Android Auto: приёмник, TLS, аудио, микрофон и видеодекодер

- **Многоканальная сборка кадров AA (`AaTlsChannel.kt`):**
  - Введена поканальная буферизация `inFlight` по `channelId` при сохранении строгого порядка `SSLEngine.unwrap()`. Перемешанные кадры разных каналов (например, `PING_REQUEST` или AAC-аудио посреди многокадрового видео-IDR) больше не склеиваются и не обрывают видеокадр.
  - Синхронизирован `sendControlPlain`, разделены `sslLock` и `writeLock`, логирование вынесено за пределы блокировок.
  - Цикл `wrap()` теперь дорабатывает весь `plainBuf`, а `Status.CLOSED` без расшифрованных байт корректно бросает `EOFException` вместо пустого массива.
- **Аудиоплеер AA (`AaAudioPlayer.kt`):**
  - Устранён deadlock `AudioTrack.write()` до `t.play()`: размер буфера увеличен до `maxOf(minBuf * 2, prebufferTargetBytes * 2)` (≥ 46 КБ при 48 кГц стерео), а начальное заполнение пребуфера выполняется через `WRITE_NON_BLOCKING` с запуском `play()` до записи остатка.
  - Добавлен флаг `released` — поздние задачи в `audioExecutor` после `stop()` больше не поднимают утёкшие `MediaCodec`/`AudioTrack`.
  - Добавлен `AudioDeviceCallback` для динамического переключения маршрута звука при подключении/отключении Bluetooth A2DP и LE Audio (`TYPE_BLE_HEADSET`, `TYPE_BLE_SPEAKER` на API 31+).
  - Добавлена обработка `INFO_OUTPUT_FORMAT_CHANGED`, смещения `bufferInfo.offset`, ошибок `t.write() < 0`, метода `pauseAndReset()` для `MSG_MEDIA_STOP` и освобождение `MediaCodec` при сбое создания `AudioTrack`.
- **Микрофон AA (`AaMicCapture.kt`, `AaSessionProbe.kt`):**
  - `AaMicCapture.start()` теперь проверяет `RECORD_AUDIO`, перехватывает ошибки запуска и возвращает `Boolean`. В `AaSessionProbe` ответ `MicrophoneResponse` отправляется только после попытки запуска (при отказе возвращается статус ошибки `-1`, а вся сессия AA больше не падает).
  - Освобождение `AudioRecord.release()` перенесено в `finally` потока захвата (нет гонки с JNI `read()`), при `read() < 0` цикл завершается вместо 100% загрузки CPU, добавлена поддержка `TYPE_BLE_HEADSET` на API 31+.
- **Видеодекодер AA (`AaVideoDecoder.kt`):**
  - В `start()` добавлен `try/catch` с освобождением `MediaCodec` и завершением `HandlerThread` при ошибке инициализации.
  - В `feed()` проверяется `nal.size <= buffer.remaining()` с возвратом неиспользованного индекса в `freeInputs` (устранена утечка входных буферов); счётчик отрисованных кадров инкрементируется только при успешном `releaseOutputBuffer()`.
  - Добавлен колбэк `onFatalError` — `CarSession` и `AaPreviewActivity` пересоздают декодер и повторно подают кэшированные SPS/PPS + IDR вместо вечного зависания картинки.
- **Стабильность `AaSessionProbe.kt`, `AaProtobuf.kt`, `AaIdentity.kt`, `NightMode.kt`, `AaPreviewActivity.kt`:**
  - Убраны преждевременные `shutdownNow()` из `stop()` (executor'ы закрываются в `finally` после выхода цикла чтения) и добавлена защита `executeSafe(...)` от `RejectedExecutionException` при касаниях во время остановки.
  - Таймеры `lastVideoFrameAt` и `lastPingSentAt` переведены на монотонный `SystemClock.elapsedRealtime()` (устойчивость к скачкам системного времени); на каждой попытке сбрасываются `hasReceivedVideo`, `videoFocusMode` и `avAckSession`; исправлена гонка флага `draining` в `stop()` и NPE при старте потока `worker`.
  - `activeChannel` публикуется только после отправки `AUTH_COMPLETE`; защищены `copyOfRange(2, ...)` и `VERSION_RESPONSE`; все вызовы `AaProtobuf.parse()` в цикле чтения обёрнуты в `runCatching`; добавлена обработка `MSG_MEDIA_STOP` на аудиоканале и сборка фрагментированных `MSG_ENCAPSULATED_SSL` при рукопожатии; `attachVideoSink()` выполняется атомарно на `mediaExecutor`; удалён неиспользуемый мёртвый код (`decodeServiceDiscovery`/`serviceName`).
  - В `AaProtobuf.parse()` исправлено возможное переполнение `Int` при проверке длины и добавлены проверки границ `WIRE_FIXED64`/`WIRE_FIXED32`.
  - В `AaIdentity` сертификат и ключ загружаются атомарно из одного источника (исключено смешивание внешнего файла с ресурсом из `assets`), исправлен вывод битности RSA-ключа и комментарий о loopback-проверке.
  - В `NightMode` аргумент `asin()` ограничен диапазоном `-1.0..1.0` (исключён `NaN` в полярных широтах).
  - В `AaPreviewActivity` исправлен мультитач (`ACTION_POINTER_DOWN -> 5`, `ACTION_POINTER_UP -> 6`, обработка `ACTION_CANCEL`), добавлена проверка `view.width/height > 0` и запрет перехвата/остановки живой автомобильной сессии `CarSession`.

---

## 2. USB/AOA, транспорт CarbitLink, `CarSession` и Foreground Service

- **Транспорт `AdbTransport.kt`:**
  - `Stream.clearBacklog()` переведён на поочерёдную очередь целых сообщений (`pendingMessages` + активное сообщение `activeMessage`/`activeOffset`): сброс буфера больше никогда не обрезает хвост уже начатого кадра на линии `tcp:10920`.
  - В `readLoop()` и `headerValid()` добавлена проверка известных команд ADB и диапазона длины `0..MAX_ADB_PAYLOAD` с защитой от переполнения `24 + len` и пошаговым ресинхронизирующим сдвигом вместо вечного накопления буфера до OOM; `maxData` из `CNXN` ограничен диапазоном `4096..MAX_ADB_PAYLOAD`.
  - Состояние закрытия `Stream` переведено на `AtomicBoolean` с очисткой очереди; защищён `handler.onOpen()` и отключён запуск потоков ошибок после `running == false`.
- **Каналы `PxcChannel.kt` и `MirrorChannels.kt`:**
  - Устранены гонки `HashMap` между `readLoop()` и `stop()` (синхронизация и `ConcurrentHashMap`); в `PxcChannel` добавлен лимит размера пакета `1 МиБ` и проверка идентичности `p2cStream === stream` при остановке heartbeat.
  - В `CaptureConfig.parse()` добавлена проверка длины `>= 24` байт и размеров `>= 16×16` с возвратом `RLY_INIT_FAILED` при некорректном пакете.
- **Сессия `CarSession.kt`:**
  - Переделан таймер голодания pull-режима: вместо ~75 неотменяемых замыканий в секунду используется один `starvationRunnable`, который отменяется при отправке реального кадра и в `release()`, проверяет фактический возраст `oldestPendingAtMs`, запрашивает keyframe только при реальном простое и повторяет только `lastKeyFrame` с установкой `discardingUntilKeyframe = true` (больше не отправляет сырой P-кадр с дублирующимся `frame_num`).
  - Добавлен флаг `aaRestartPending`, а 7-секундный таймер восстановления сервера AA перенесён на `aaWatchdog`: 5-секундный watchdog больше не сбрасывает экран на Home во время восстановления. После стабильной работы AA сбрасывается `aaServerRecoveryRequested`.
  - Синхронизированы `onCaptureConfig()` и `release()` через `lifecycleLock`; при пересборке кодера сбрасывается H.264-состояние, освобождается неудавшийся кодек и не остаётся утечек; при неудачном `start()` вызывается `release()`.
  - Исправлен `showAaSurface()`: каждый экземпляр презентации закрывает только собственный `aaDecoder`, а ошибки декодера вызывают пересоздание вместо чёрного экрана; `release()` останавливает только принадлежащие этой сессии `AaSessionProbe` и колбэк `AaReconnectBus`.
  - В `CarFeatures.kt` `SecurityException`/`IllegalArgumentException` перехватываются отдельно по каждому провайдеру геолокации (устранена утечка 1 Гц `LocationListener` при приблизительной геолокации), координаты проверяются на `isFinite()`, а проверка сети требует `NET_CAPABILITY_VALIDATED`.
- **Состояние и сервис (`ConnectionState.kt`, `UsbLinkForegroundService.kt`, `ProjectionRequestActivity.kt`):**
  - `ConnectionStateHolder.update()` копирует слушателей под блокировкой и вызывает их вне блокировки.
  - В `UsbLinkForegroundService` `stateListener` безопасно переводится на главный поток и игнорирует обновления после `stopping = true` (нет «зомби»-уведомления).
  - В `startForegroundWithMic()` и `handleStart()` добавлен перехват `IllegalStateException` (`ForegroundServiceStartNotAllowedException` на Android 14–17) с откатом на запуск без типа `MICROPHONE`; закрыты ранние `return` без `startForeground()`.
  - `beginSniffing()`/`beginAdbProbe()` теперь останавливают активную `CarSession`; `ProjectionRequestActivity` уведомляет сервис при отмене диалога записи экрана (`ACTION_PROJECTION_DENIED`), сбрасывая `mirrorWanted` и статус.

---

## 3. Видеокодер, виртуальный дисплей, экран автомобиля, касания и виджеты

- **`CarVideoEncoder.kt`:**
  - Инициализация `MediaCodec`/`HandlerThread` перенесена в `start()` с полным освобождением при ошибке; добавлен колбэк `onError`.
  - В `onOutputBufferAvailable()` байты копируются в `try/finally { releaseOutputBuffer() }`, и только после освобождения буфера вызывается `onFrame()` — устранены утечки выходных буферов и гонка `ByteBuffer` с `release()`.
  - Задан `KEY_MAX_B_FRAMES = 0`, резервный `configure()` сначала снимает только `profile/level`, сохраняя low-latency; в `onOutputFormatChanged` извлекаются `csd-0`/`csd-1`, если кодек не прислал `BUFFER_FLAG_CODEC_CONFIG`.
- **`CarDisplay.kt`:**
  - `MediaProjection.registerCallback()` теперь вызывается **до** `showCurrent()` и `createVirtualDisplay()` (требование Android 14+); `createVirtualDisplay()` обёрнут в `try/catch`; поддержан `onCapturedContentResize()` (режим «одно приложение» на Android 14–17).
  - При переходе `Mirror -> AA` останавливается `MediaProjection`; добавлен флаг `released` и отмена отложенных задач в `release()`; колбэки `aaOnSurface`/`aaOnTouch` захватываются на уровне конкретной презентации; `DisplayListener` регистрируется лениво при `attach()`.
- **Касания и презентации (`AaCarPresentation.kt`, `AaTouchSlop.kt`, `MirrorPresentation.kt`, `CarHomePresentation.kt`, `CarFramePulse.kt`):**
  - В `AaCarPresentation` и `AaTouchSlop` исправлены протокольные коды мультитача (`ACTION_POINTER_DOWN -> 5`, `ACTION_POINTER_UP -> 6`), корректно обрабатывается `ACTION_CANCEL` и очищаются устаревшие пальцы при новом нажатии; добавлена защита от `v.width/height <= 0`; диагностическое логирование касаний переведено под флаг `verboseLogging`.
  - В `MirrorPresentation` добавлена проверка `v.width/height > 0` и `isFinite()` (устранён `NaN`-краш в `dispatchStroke`), а также флаг `tracking`, исключающий ложный свайп на 1500 мс от `(0, 0)` при одиночном `ACTION_UP`.
  - В `CarHomePresentation` текст статуса и виджетов сдвинут правее кнопки возврата `‹` (устранено наложение).
  - `CarFramePulse` переведён с `ValueAnimator.ofInt(0, 1)` (который почти не менял цвет из-за целочисленного усечения и останавливался при `ANIMATOR_DURATION_SCALE = 0`) на `postOnAnimationDelayed` с явным переключением цвета.
- **Адаптивный битрейт, погода и «Сейчас играет» (`AdaptiveBitrateController.kt`, `WeatherProvider.kt`, `MediaListenerService.kt`, `NowPlayingInfo.kt`):**
  - В `AdaptiveBitrateController` исправлена инверсия при `ceiling < floor`, отфильтрованы отрицательные дельты и слишком короткие окна (`< 10` кадров).
  - В `WeatherProvider` `SecurityException` ловится отдельно для каждого провайдера (работает при приблизительной геолокации), `conn.disconnect()` перенесён в `finally`, добавлена проверка `HTTP 200` и ограничение размера ответа.
  - В `MediaListenerService` снимается `sessionsListener` в `onListenerDisconnected()` и `onDestroy()`, сравнение контроллеров переведено на `sessionToken`, добавлен fallback при `onSessionDestroyed()`. В `NowPlayingInfo` введён атомарный `Snapshot` с фильтрацией пустых строк.

---

## 4. UI, тема, Accessibility, обновления, логи и локализация

- **Тема (`values/themes.xml`):** родитель сменён с `Theme.MaterialComponents.DayNight.NoActionBar` на тёмную `Theme.MaterialComponents.NoActionBar` — диалоги больше не становятся «белый текст на белом фоне» днём в светлой теме One UI.
- **Accessibility (`HeadUnitServerAccessibilityService.kt`, `HeadUnitServerLauncher.kt`):**
  - `arm()`/`disarm()` сбрасывают `overflowOpened` и отменяют отложенные колбэки `handler`.
  - Проверяется `root.packageName == "com.google.android.projection.gearhead"` и в `onAccessibilityEvent()`, и в `reopenMenuForRecovery()` (исключены клики в чужих приложениях).
  - Если сервер уже запущен, отправляются два нажатия `BACK` (закрыть меню и выйти из настроек AA).
  - Из `launchAndroidAutoSettings()` убран `ACTION_APPLICATION_DETAILS_SETTINGS`, чтобы при ошибке действительно срабатывал `disarm()` и подсказка пользователю; `isAccessibilityServiceEnabled()` дополнительно проверяет глобальный `ACCESSIBILITY_ENABLED`.
  - Добавлена нормализация `ё -> е` и дополнительные русские метки (`"Еще"`, `"Дополнительные функции"`, `"Другие настройки"`, `"сервер медиасистемы"`); промежуточные `AccessibilityNodeInfo` освобождаются через `recycle()`; в `dispatchStroke()` проверяются конечные координаты и `durationMs.coerceIn(1L, 60_000L)`.
- **Обновления (`UpdateChecker.kt`, `MainActivity.kt`):**
  - `BroadcastReceiver` регистрируется на `applicationContext`, проверяется `DownloadManager.COLUMN_STATUS == STATUS_SUCCESSFUL` и `canRequestPackageInstalls()` (с переходом в системные настройки при отсутствии разрешения), всегда публикуется уведомление «Обновление загружено — нажмите, чтобы установить» (обход блокировки BAL на Android 10–17).
  - Уведомление об обновлении явно открывает `MainActivity` с `EXTRA_CHECK_UPDATE` (обрабатывается и в `onCreate`, и в `onNewIntent`). Добавлены заголовок `User-Agent`, 6-часовой интервал автопроверки, проверка `https://` и защита от `null` в тексте ошибки.
- **Логгер и `CrashMarker` (`DiagnosticLogger.kt`, `CarAALinkApplication.kt`, `CrashMarker.kt`, `DeveloperToolsActivity.kt`, `file_paths.xml`):**
  - Введена ротация с хранением максимум 5 файлов, уникальные имена с миллисекундами и счётчиком, ограниченная очередь (`4096`, `DiscardOldestPolicy`), учёт UTF-8 байт, хранение в приватном `filesDir/logs` (с поддержкой `FileProvider`), перенос `saveLogToDownloads` в фоновый поток с удалением пустой записи MediaStore при ошибке, защита от самоблокировки потока `DiagnosticLogger` и `.commit()` в `CrashMarker.recordCrash()`.
- **Экраны, настройки и локализация (`MainActivity.kt`, `OnboardingActivity.kt`, `SettingsActivity.kt`, `CarProfiles.kt`, `AppSettings.kt`, `PerfStats.kt`, `strings.xml`):**
  - `MainActivity` обёрнут в `ScrollView` + `fitsSystemWindows` (исправлено обрезание кнопок в альбомной ориентации), в `onResume()` обновляется только текст статуса без пересоздания всех `View`, убран конфликт первого запуска `OnboardingActivity` и запроса геолокации.
  - В `OnboardingActivity` добавлен переход в сведения о приложении при постоянном отказе разрешений и карточка подсказки «Ограниченные настройки (Android 13+)» для sideloaded APK.
  - В `SettingsActivity`/`CarProfiles`/`AppSettings`: цифровая клавиатура для числовых `EditTextPreference`, ограничение диапазонов значений, защита `isAdded` в `pickBackground`, корректное отображение ручного DPI, загрузка профиля очищает неустановленные ключи, обновляет экран настроек и делает одно переподключение AA вместо серии, добавлены ключи `aa_auto_crop`, `video_downscale_720p`, `aa_auto_launch`.
  - Локализована строка `hud_aa` в `PerfStats`, актуализированы описания `pref_dpi_auto_summary` и `pref_update_channel_summary`, исправлены шероховатости в русских строках.

---

## 5. Что намеренно не менялось

- `app/debug.keystore` оставлен без изменений для совместимости локальной debug-установки поверх прежней сборки. Для долгосрочного личного использования на основном телефоне можно позже создать свой локальный release-ключ.
- Протокольные байты CarbitLink и Android Auto не придумывались и не переводились.

---

## 6. Проверка и сборка

Выполнена полная команда проверки:

```bash
.\gradlew.bat clean testDebugUnitTest lintDebug assembleDebug --console=plain
```

Фактический результат:
- **BUILD SUCCESSFUL** (0 предупреждений компилятора Kotlin, 0 ошибок Lint).
- **112 unit/Robolectric-тестов: 0 ошибок, 0 failures, 0 skipped** (добавлен набор регрессионных тестов в `ReviewFixesRegressionTest.kt`, расширены `CarFramePulseTest.kt`, `AaTouchSlopTest.kt`, `AdaptiveBitrateControllerTest.kt`, `HeadUnitServerAccessibilityServiceTest.kt`, `RussianLocalizationTest.kt`).
- Обновлён APK: `D:\CarAALink\CarAALink-1.1.0-debug.apk` (идентичен `app/build/outputs/apk/debug/app-debug.apk`).
- SHA-256: `9d0e097f7b63a1ada3fa96c8fef93c133b2c474632967fd4bd5d1388b36e7cfe`.
- Проверка подписи `apksigner verify --verbose --print-certs`: **Verifies** (APK Signature Scheme v2, 1 подписант `Android Debug`).

### Что по-прежнему требует живой проверки на железе
- Подключение реального **Samsung S24 Ultra (One UI 9)** по USB к живой **CarbitLink-магнитоле** (видео, мультитач, Bluetooth A2DP / LE Audio, микрофон, переподключения, длительная поездка ≥ 30 мин).
