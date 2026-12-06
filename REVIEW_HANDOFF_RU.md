# AuroLink — архивный отчёт внешнего ревью v1.1.0 (актуальная версия: v0.0.3-beta)

> **Примечание:** это исторический документ для раннего локального ревью сборки `1.1.0`. Актуальный репозиторий: `D:\AuroLink` / `https://github.com/ErmolinSA/AuroLink`, пакет `dev.aurolink.app`, версия **`v0.0.3-beta`** (`versionCode = 17`).

Дата архивного отчёта: **2026-11-27**  
Рабочее название приложения: **AuroLink** (`applicationId = "dev.caraalink"`, `versionName = "1.1.0"`, `versionCode = 3`, `minSdk = 29`, `targetSdk = 34`, JDK 17).  
Режим работы: **строго локальная личная сборка** (`git commit` и `git push` не выполнялись; все изменения в рабочем дереве `D:\CarAALink`).

---

## 1. Целевое железо и задача

- **Телефон:** Samsung Galaxy S24 Ultra (Android 15–17 / One UI).
- **Головное устройство (ГУ):** Jetour Dashing 2024 1.6 (190 л.с.), Android 9, широкоформатный Full HD экран, протокол CarbitLink / EasyConnection поверх USB-AOA.
- **Цель:** заменить внешний USB-адаптер CarbitLink нативным Android-приложением, которое:
  1. Сразу после подключения USB прозрачно запускает настоящий **Android Auto** (через локальный Head Unit Server на `127.0.0.1:5277`) без «двойного кодирования», когда экран совпадает с 16:9 (1080p/720p), и безопасно откатывается в кодировщик при изменении окна или несовместимости.
  2. Защищает Android 9 ГУ от зависаний, циклов крашей декодера и переполнения USB-очередей без потери плавности (60 к/с).
  3. Выглядит как нативный OLED-компаньон на русском языке (принудительная локаль `ru`) с удобной диагностикой и выгрузкой логов в **Telegram** или **MAX** после поездки.

---

## 2. Что именно реализовано (по подсистемам)

### 2.1. Нативный Android Auto и гибридный Direct H.264 Passthrough
Спецификация и план:
- `docs/superpowers/specs/2026-11-27-native-aa-hybrid-passthrough-design.md`
- `docs/superpowers/plans/2026-11-27-native-aa-hybrid-passthrough.md`

Ключевые изменения:
- **Точное выравнивание 1080p (`MirrorChannels.kt`):** `CaptureConfig.alignEncodeDim()` сохраняет `1080` (не обрезает до `1072`), чтобы 1920×1080 совпадало 1:1 с видеопрофилем AA.
- **Политика допуска passthrough (`aa/AaPassthroughPolicy.kt`):** разрешает прямой проброс H.264 только при выполнении всех условий: `aa_direct_h264 = true`, не в чёрном списке сессии, `aa_transparent_mode = true`, `debug_overlay = false`, точное совпадение `captureConfig` с `1920×1080` или `1280×720` и отсутствие принудительного `aa_fill_mode = FILL`/несовпадающих полей.
- **Согласование профиля AA (`aa/AaServiceDiscovery.kt`, `aa/AaFraming.kt`):**
  - В режиме Auto подбирается точное `1920×1080` или `1280×720` под экран авто.
  - Объявлены 3 аудиоканала: ch 4 `MEDIA` (AAC-LC 48 кГц стерео), ch 5 `GUIDANCE` (PCM 16 кГц моно), ch 6 `SYSTEM` (PCM 16 кГц моно).
  - В `InputSourceService` добавлены `SUPPORTED_KEYCODES` (`KEYCODE_BACK`, `KEYCODE_HOME`, `KEYCODE_MEDIA_*`, `KEYCODE_VOICE_ASSIST`, `KEYCODE_CALL`, `KEYCODE_ENDCALL`, `KEYCODE_SEARCH`).
  - Условный ch 7 `BluetoothService` объявляется только при наличии валидного MAC-адреса авто от PXC (`CarScreenInfo.bluetoothAddress`).
- **Оркестрация в `link/CarSession.kt`:**
  - Холодный старт USB напрямую в `AA_PASSTHROUGH` (при `aa_auto_launch = true` и доступном сервере/автозапуске).
  - Быстрый опрос порта `5277` (`150 мс` до `3000 мс`) и условная задержка перезапуска только при недавнем `stopActiveAaProbe()`.
  - При `onDataStreamOpen` в холодном старте (`framesSent == 0L`) выполняется replay кэшированного SPS/PPS + первого IDR (`AaSessionProbe.replayCachedRawVideoTo`), чтобы не срабатывал ложный таймаут Rule B.
  - **Rule A:** в `AA_PASSTHROUGH` отключён `starvationRunnable` (не подсовываются старые IDR при статичной картинке).
  - **Rule B:** при переполнении очереди (`MAX_PULL_QUEUE = 30`) или переоткрытии `tcp:10920` в середине сессии ждём натуральный IDR до `2500 мс`, иначе помечаем `passthroughBlacklistedForSession = true` и переключаемся в `ENCODER` **без разрыва живой сессии AA**.
  - **6-секундный cold-start fallback** откладывается, пока идёт запуск/восстановление сервера (`openingAa || aaRestartPending`), и при срабатывании вызывает `showAaSurface(allowPassthrough = false)` (исправлена петля повторного входа в passthrough).
  - **Mid-session resize (например, климат-бар 1920×1080 → 1920×960):** переключается в `ENCODER` с сохранением живого `AaSessionProbe` и использованием `probe.negotiatedConfig` (без рассинхрона координат касаний и обрезки).
  - Кнопки авто `KEY_BACK` / `KEY_HOME` в режиме AA пробрасываются в `AaSessionProbe.sendKeyEvent()`; неизвестные коды руля пишутся в лог для дальнейшего маппинга.

### 2.2. 3-канальный звук, безопасный AudioFocus и PXC Bluetooth MAC
- **`aa/AaPcmAudioPlayer.kt`:** воспроизведение ch 5 (`GUIDANCE`) и ch 6 (`SYSTEM`) на отдельном `guidanceExecutor`, доигрывание хвоста через `AudioTrack.stop()`, неблокирующий `refreshRouting()` (не держит `MainLooper`).
- **`aa/AaAudioPlayer.kt`:** поддержка локального приглушения `setDucked(0.25f / 1.0f)` с сохранением громкости при пересоздании `AudioTrack`, отслеживание `guidanceActive` даже до инициализации канала 4.
- **`aa/AaAudioFocusController.kt`:** точные протокольные константы `aasdk` (`GAIN_TRANSIENT_GUIDANCE_ONLY = 7`, `LOSS_TRANSIENT = 5`), **без вызова системного `requestAudioFocus(AUDIOFOCUS_GAIN)`** (чтобы не глушить собственную музыку на том же телефоне в loopback-схеме); отслеживание телефонных звонков через `AudioManager.OnModeChangedListener`.
- **`link/CarScreenInfo.kt` + `link/PxcChannel.kt`:** извлечение и строгая валидация Bluetooth MAC-адреса ГУ из `CLIENT_INFO (0x10010)` и `BT_INFO (0x10400)` с очисткой при `release()`.

### 2.3. Прямой multi-touch и прозрачный режим
- **`video/AaDirectTouchRouter.kt` + `link/MirrorChannels.kt`:**
  - `MirrorControlChannel` передаёт `slot` (`onTouch(action, x, y, slot)`).
  - Поддержка до нескольких пальцев (`0`/`5`/`6`/`1`), троттлинг `MOVE` `12 мс` (~83 Гц), расчёт координат под `FIT`/`FILL` и `widthMargin`/`heightMargin`, адаптивный `slop` по разрешению.
  - В прозрачном режиме (`aa_transparent_mode = true`) скрыта кнопка `⌂`, остаётся скрытый выход удержанием `2 с` в верхнем левом углу `72×72 px`.
  - В непрозрачном режиме hitbox `⌂` масштабируется по реальному DPI виртуального дисплея.
  - Защита от залипших касаний: восстановление при пропущенном `ACTION_UP` и синтетический `UP` при `configure()`.
- **`video/CarDisplay.kt` / `video/AaCarPresentation.kt` / `video/CarHomePresentation.kt`:** добавлены `detach()`, `setAaPassthroughMode()`, `attach(..., showImmediately = false)` (убирает вспышку домашнего экрана при переходе в `ENCODER`), асинхронное декодирование и кэширование фоновой картинки.

### 2.4. Пятиуровневая защита ГУ без потери производительности
- **`aa/HeadUnitVideoGuard.kt`:**
  - Hot path (O(1), 0 аллокаций): проверка Annex-B start code (`00 00 01` / `00 00 00 01`) и размера кадра `≤ 1.5 MiB`.
  - Однократный разбор SPS на сессию: разрешены только 8-bit профили (`profile_idc` ∈ `{66, 77, 88, 100}`) и `level_idc ≤ 42` (Level 4.2, потолок Android 9 декодеров). При нарушении — мгновенный безопасный откат в `ENCODER`.
  - `safeEncoderBitrate()`: потолок `≤ 12 Мбит/с` и `≤ max(carBitrate * 2, 10 Мбит/с)`.
- **`aa/PassthroughCircuitBreaker.kt`:**
  - Если USB падает с ошибкой в течение `15 с` после старта passthrough, следующее переподключение автоматически идёт в безопасный `ENCODER`.
  - При 2-м быстром падении подряд автоматически отключается `aa_direct_h264` в настройках и показывается русское уведомление.
  - Стабильная работа `≥ 30 с` или ручное включение тумблера сбрасывает счётчик.
- **`CarSession.kt`:** `PULL_MODE_FPS` снижен с 75 до 60.
- **`link/PxcChannel.kt`:** `shouldSendHeartbeat()` не накапливает heartbeat-пакеты при непустом `backlogBytes()`.
- **`link/AdbTransport.kt`:** ограничение очереди потока `MAX_STREAM_QUEUE_BYTES = 4 MiB` + best-effort отправка `CMD_CLSE` по открытым потокам при штатной остановке (`"stopped by user"`).

### 2.5. Интерфейс AuroLink, принудительный русский, цвета кузова и онбординг
- **`RussianLocale.kt`:** принудительная русская локаль `ru` в `CarAALinkApplication`, `UsbLinkForegroundService`, всех 6 `Activity` (`attachBaseContext` + `applyToActivity`) и всех 3 `Presentation` (`applyToResources`), независимо от языка ОС.
- **Полная вычитка `values-ru/strings.xml`:** убраны кальки вроде «Запустить сервер магнитолы» → «Запустить Android Auto», старые упоминания `CarAALink` → `AuroLink`, выровнены ключи и формат-спецификаторы `EN`/`RU` (`RussianLocalizationTest`).
- **`MainActivity.kt`:** редизайн под флагманский OLED (`#050608`, карточки `#14161B`):
  - Шапка `AuroLink / Jetour Dashing`, круглая кнопка консоли логов `>_` и кнопка настроек `⚙`.
  - 7 отдельных студийных рендеров кузова (`drawable-nodpi/img_jetour_hero*.jpg`: Графит, Чёрный, Белый жемчуг, Серебристый, Изумрудный, Тёмно-синий, Красный — ~57 КБ каждый, без `ColorMatrix`-фильтра, диски/фары/стёкла/фон чистые). Выбор по клику на машину, плашку цвета или в «Настройки → Оформление» (`AppSettings.car_body_color`).
  - Новая адаптивная иконка (`ic_aurolink_foreground.png` + `ic_aurolink_monochrome.xml`).
  - Живая карточка «Готовность» (Служба Android Auto, Bluetooth автомобиля, Фоновая работа и права — включая `BLUETOOTH_CONNECT` на API 31+).
- **`onboarding/OnboardingActivity.kt` + `accessibility/HeadUnitServerLauncher.kt`:**
  - OLED-оформление в едином стиле с главным экраном.
  - **Автоматическое закрытие чеклиста (`450 мс`)** после выдачи последнего недостающего разрешения (при повторном открытии уже выполненного чеклиста показывает кнопку «Готово — на главный экран» и не выкидывает сразу).
  - **Прямой deep-link для Samsung One UI:** `HeadUnitServerLauncher.buildAccessibilitySettingsIntent()` использует `com.samsung.accessibility.installed_service` (объявлен в `<queries>` манифеста) + `:settings:fragment_args_key` / `:settings:show_fragment_args` для прямого перехода к списку установленных служб и подсветки AuroLink (с каскадным fallback на `Settings.ACTION_ACCESSIBILITY_SETTINGS`).
  - Подсказка по «Ограниченным настройкам» Android 13+ объединена внутрь карточки «Специальные возможности» вместо отдельного вводящего в заблуждение чекбокса (т.к. Android ОС запрещает прямой Intent на этот системный тумблер, а пункт `⋮` появляется только после первой попытки нажать тумблер).

### 2.6. Режим отладки, телеметрия и экспорт отчёта в Telegram / MAX
- **`settings/AppSettings.kt` + `root_preferences.xml`:** новый тумблер `debug_mode` (по умолчанию `true` для тестовых поездок), синхронизированный между Настройками и консолью отладки.
- **`diagnostics/PerfStats.kt` + `link/CarSession.kt`:**
  - При включённом `debug_mode` на старте `CarSession` записывается полный снимок окружения/настроек, далее каждые `5 с` — компактная строка `[telemetry]` (режим видео, разрешение ГУ, FPS/Кбит/с, очередь, потери, USB RX/TX).
  - **Не отключает Direct H.264 passthrough** (в отличие от `debug_overlay`, который вынужденно переводит видео в `ENCODER`).
- **`diagnostics/DiagnosticLogger.kt`:**
  - Кольцевой in-memory буфер на 400 строк (`recentLines`) для мгновенного живого отображения без чтения диска.
  - `recordMarker()` — запись нумерованной метки `=== USER MARKER #N ===` со снимком состояния.
  - `buildDiagnosticSnapshot()` + `createFullReportFile()` — формирование единого сводного файла `aurolink-report-YYYYMMDD-HHmmss.txt` (шапка с устройством, версией, настройками, правами, Bluetooth, защитой ГУ + хронологически склеенные логи до `6 MiB`).
  - Прямой экспорт в **Telegram** (`org.telegram.messenger`, `org.telegram.messenger.web`, `org.thunderdog.challegram`) и **MAX** (`ru.oneme.app`) с `ClipData` + `FLAG_GRANT_READ_URI_PERMISSION`, `<queries>` в `AndroidManifest.xml` и безопасным fallback на системный chooser.
- **`diagnostics/DeveloperToolsActivity.kt`:** переработана в OLED-консоль «Журнал и отладка» (3 тумблера, живая телеметрия с кнопкой сброса защиты ГУ, кнопка «Поставить метку в журнале», кнопки «Отправить в Telegram» / «Отправить в MAX» / «Другое приложение…» / «Сохранить отчёт в «Загрузки»», живой журнал с фильтрами `Все` / `Ошибки` / `Сеанс AA` / `USB-канал` и кнопкой `Пауза`).

---

## 3. Проверка сборки и тестов

Последняя полная чистая проверка:
```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
Set-Location D:\CarAALink
.\gradlew.bat clean testDebugUnitTest lintDebug assembleDebug --console=plain
```

Результаты:
- **Gradle:** `BUILD SUCCESSFUL` (0 предупреждений компилятора Kotlin в `main` и `test`).
- **Юнит-тесты (JUnit + Robolectric):** **199/199 пройдено, 42 набора, 0 failures, 0 errors, 0 skipped**.
- **Android Lint:** **0 ошибок** (`lintDebug` пройден).
- **APK:**
  - `D:\CarAALink\AuroLink-1.1.0-debug.apk` (и синхронизированный `D:\CarAALink\CarAALink-1.1.0-debug.apk`)
  - **SHA-256:** `40317B1680CD0105460285F8EBC191F74F11A7B9F90D86CDDDFC777480394362`
  - **`apksigner verify`:** пройден (APK Signature Scheme v2, `CN=Android Debug, O=Android, C=US`).

---

## 4. На что обратить особое внимание при внешнем ревью

Рекомендуемые критические точки для аудита другой нейронкой:
1. **Гонки и жизненный цикл в `CarSession.kt`:**
   - Переходы `AA_PASSTHROUGH` ↔ `ENCODER` (`enterPassthroughLocked`, `switchToEncoderMode`, `onCaptureConfig`, `onDataStreamOpen`, `coldStartFallbackRunnable`, `passthroughIdrTimeoutRunnable`, `release()`).
   - Корректность `frameLock` / `lifecycleLock` (отсутствие deadlock и вложенных блокировок в разном порядке).
   - Работа `debugTelemetryTick` на `bitrateAdapt` Handler и отмена в `release()`.
2. **Прямой проброс видео и защита ГУ (`HeadUnitVideoGuard.kt`, `PassthroughCircuitBreaker.kt`, `AaSessionProbe.kt`):**
   - Парсинг SPS (`isSpsCompatible`) при наличии emulation prevention bytes (`0x00 0x00 0x03`) или нескольких NAL-юнитов в одном пакете `codecConfig`.
   - Поведение `PassthroughCircuitBreaker` при быстрых обрывах USB (не сбрасывает ли случайно флаг, не зацикливает ли переподключения).
3. **Аудио и фокус (`AaAudioPlayer.kt`, `AaPcmAudioPlayer.kt`, `AaAudioFocusController.kt`):**
   - Параллельная работа ch 4 (`MEDIA`) + ch 5 (`GUIDANCE`) + ch 6 (`SYSTEM`) на реальном Bluetooth A2DP / LE Audio, приглушение и восстановление громкости, переключение во время входящего звонка.
4. **Прямой multi-touch (`AaDirectTouchRouter.kt`):**
   - Совпадение координат при `FIT`/`FILL` + `widthMargin`/`heightMargin` и корректность мультитач-слотов (`ACTION_POINTER_DOWN` / `UP`).
5. **Экспорт логов и FileProvider (`DiagnosticLogger.kt`, `DeveloperToolsActivity.kt`, `AndroidManifest.xml`, `res/xml/file_paths.xml`):**
   - Безопасность потоков при одновременном `write()`, `createFullReportFile()` и `clearAll()`, права доступа `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData` при отправке в Telegram и MAX (`ru.oneme.app`) на Android 15–17.
6. **Онбординг и разрешения (`OnboardingActivity.kt`, `HeadUnitServerLauncher.kt`):**
   - Поведение `com.samsung.accessibility.installed_service` на One UI 7/8/9 и отсутствие утечек/крашей при быстром автозакрытии (`autoFinishRunnable`).

---

## 5. Что НЕ доказано юнит-тестами (требует живого теста в машине)

- Реальный USB-AOA handshake и длительный поток видео (30+ мин) на **Jetour Dashing 2024 (Android 9)** в режиме `AA_PASSTHROUGH` 1080p/60 и при появлении климат-бара.
- Реальная работа 3 аудиопотоков (музыка + подсказки навигатора + системные звуки + микрофон/звонок) через Bluetooth Jetour Dashing.
- Поведение фоновой службы, частичного WakeLock и отключения экрана на реальном **Samsung Galaxy S24 Ultra (One UI)**, а также фактический deep-link `com.samsung.accessibility.installed_service` на конкретной версии One UI.
- Реальная передача файла отчёта в установленные приложения **Telegram** и **MAX** на телефоне.

---

## 6. Повторное ревью и закрытие найденных дефектов

После внешнего аудита исправлены не только UI, но и найденные потоковые/протокольные ошибки:

- AV ACK теперь отправляется после обработки media-задачи, поэтому окна Gearhead действительно ограничивают очередь.
- `MirrorStream.write()` сообщает об отказе; dropped H.264 больше не считается отправленным, а смена codec config очищает старые cached/queued кадры.
- Passthrough использует живой `negotiatedConfig`, не перезапускается на законно статичном экране и защищён от ранних/поздних callbacks кодера через generation token.
- Закрытые потоки после release не публикуют `STREAMING`; потерянные touch slots получают synthetic UP; MediaProjection consent single-flight.
- Исправлены владение микрофонным communication-маршрутом, AAC flush, PCM SYSTEM в `PHONE_DIRECT`, legacy-звонки, ошибка guidance track и восстановление после `ERROR_DEAD_OBJECT`.
- Большие AA-сообщения фрагментируются, orphan frames отбрасываются, reassembly ограничен, pairing отражает bonded state, SPS проверяются все.
- Отчёты атомарны и уникальны, очистка не сообщает ложный успех, delayed BACK не уходит в чужое приложение, кнопка Telegram не обрезана.
- Обновление восстанавливается по сохранённому ID/path после смерти процесса и продолжается из foreground даже при запрещённых уведомлениях.
- State callbacks сериализованы через FIFO-очередь; одноразовый `SKIP_NEXT_RECONNECT` действительно потребляется одним безопасным сеансом.
- Холодный codec config больше не взводит Rule B: таймер работает только при активном потоке с уже отправленными кадрами, поэтому ранние SPS/PPS не добавляют passthrough в чёрный список.
- `ConnectionStateHolder.update`, открытие лога и replay видео вынесены из `lifecycleLock`, поэтому внешние слушатели/probe не создают lock inversion.

Полный актуальный перечень находится в `PROJECT_STATUS_RU.md`. Финальная чистая сборка и **199 тестов / 42 набора** прошли. Текущий APK установлен на Android 37.1 AVD, холодный запуск около 1,1 с, русские UI-экраны и исправленная кнопка Telegram проверены фактически, без новых `AndroidRuntime`-ошибок.

Это по-прежнему **не является подтверждением полевой готовности**: реальные S24 Ultra / One UI 9, Jetour CarbitLink USB, Bluetooth A2DP/SCO/LE Audio, микрофон и длительная поездка остаются обязательной аппаратной проверкой. Коды кнопок руля и media/call, кроме BACK/HOME, нуждаются в захвате фактических значений; неизвестные коды логируются.
