# BetterGBoard

Автообновляемый источник патчей **Morphe Manager** поверх [`jasonwu1994/Gboard-patches`](https://github.com/jasonwu1994/Gboard-patches) с добавленным патчем **Yandex T9 Prediction** — офлайн C++ движком предикта, автозамены, свайп-ввода и `multi_autocc` (RU + EN без переключения раскладки) из Яндекс Клавиатуры + опциональным локальным нейрокорректором пунктуации и грамматики (`neurocorrect` на `llama.cpp` + GGUF 90M).

---

## Быстрое подключение в Morphe Manager

После публикации первого релиза (см. настройку токена ниже) замените `<OWNER>` на свой GitHub-логин и откройте ссылку на телефоне:

- **Добавить источник в 1 клик:**
  `https://morphe.software/add-source?github=<OWNER>/BetterGBoard`

Либо добавьте репозиторий `<OWNER>/BetterGBoard` вручную в настройках источников **Morphe Manager**.

---

## Настройка автосборки в GitHub Actions (3 шага)

Апстрим `jasonwu1994/Gboard-patches` загружает Gradle-плагин `app.morphe.patches` из реестра GitHub Packages (`https://maven.pkg.github.com/MorpheApp/registry`). GitHub Packages требует аутентификации с правом `read:packages` (стандартного `GITHUB_TOKEN` недостаточно для пакетов чужой организации).

1. **Создайте Classic PAT токен на GitHub:**
   Откройте **GitHub → Settings → Developer settings → Personal access tokens → Tokens (classic) → Generate new token (classic)** и выберите **только один** скоуп: `read:packages`.
2. **Сохраните секрет в репозитории:**
   Откройте в вашем репозитории **Settings → Secrets and variables → Actions → New repository secret**:
   - **Name:** `MORPHE_PACKAGES_TOKEN`
   - **Secret:** вставленный токен из шага 1.
3. **Запустите первую сборку:**
   Откройте вкладку **Actions → Sync & Release → Run workflow** (или просто дождитесь планового запуска каждые 6 часов). Workflow автоматически:
   - проверит последний релиз `jasonwu1994/Gboard-patches`,
   - применит оверлей `BetterGBoard` и прогонит все тесты (`./gradlew test :patches:buildAndroid generatePatchesList`),
   - опубликует `.mpp`-бандл в **GitHub Releases**,
   - обновит `patches-bundle.json`, `patches-list.json` и `.upstream-state.json` в ветке `main`.

> Если `MORPHE_PACKAGES_TOKEN` не задан, workflow сразу остановится на проверке секрета с понятной подсказкой.

---

## Как устроена архитектура (Overlay без merge-конфликтов)

Вместо хрупкого git-форка с постоянными merge-конфликтами `BetterGBoard` хранит только изолированный оверлей:

- `overlay/extensions/yandex-t9/` — автономный Android-модуль (`extensions/gboard-yandex-t9.rve`, `minSdk = 26`, нулевые зависимости от `:extensions:extension`): JNI-мосты (`Native`, `NativeBridge`), легковесный Protobuf wire-кодек `YandexProtoWire`, менеджер офлайн-ассетов, движок T9/свайпов, панель кандидатов и экран настроек/загрузки словарей.
- `overlay/extensions/extension/` — тонкая карточка `GboardYandexT9SettingsFeature` для раздела **Настройки Gboard → Patches**.
- `overlay/patches/` — Kotlin/Smali-патчи (`GboardYandexT9LifecyclePatch`, `GboardYandexT9ManifestPatch`, `GboardYandexT9FeatureMarkerPatch`, `GboardYandexT9ExtensionPatch`). В коде патча **нет захардкоженных обфусцированных имён Gboard**: все цели берутся из автогенерируемого апстримом `GboardVersionBindings` и необфусцированных `SoftKeyboardView` / `SoftKeyView` / `InputView`.
- `scripts/apply_overlay.py` — детерминированный, идемпотентный интегратор, который накатывает `overlay/` на любой релизный тег `jasonwu1994/Gboard-patches`, синхронизирует `RuntimeAbi.kt`, `GboardPatchRegistry.kt`, `gboard-port-product-catalog.json` + его `SHA-256`, `GboardPatchesSettingsFeatureRegistry.java` и `patches-bundle.json`.
- `.github/workflows/sync-release.yml` — синхронизация каждые 6 часов (`cron: '17 */6 * * *'`), при изменениях в `overlay/**` или `scripts/**`, и по `workflow_dispatch`.
  - **Схема версий:** первый билд для тега апстрима `vX.Y.Z` получает версию `X.Y.Z` (тег `vX.Y.Z`); обновление оверлея на том же теге апстрима получает версию `X.Y.Z.<rev>` (тег `vX.Y.Z.<rev>`), чтобы Morphe Manager всегда воспринимал его как более новую стабильную версию.
  - Если ни тег апстрима, ни оверлей не менялись, cron-запуск завершается за ~10 секунд без пересборки.

---

## Офлайн-загрузка на устройстве и `neurocorrect`

В репозитории и в собранном `.mpp` **нет** проприетарных бинарников `.so`, словарей или `.gguf` — всё скачивается один раз прямо на устройстве с зеркала [`huecoder/YuriKeyboard`](https://github.com/huecoder/YuriKeyboard/releases) и дальше работает **100% офлайн**:

1. **Первый запуск:**
   После установки пропатченного Gboard нажмите баннер **«Скачать Yandex T9 (RU + EN)»** на панели кандидатов или откройте **Настройки Gboard → Patches → Yandex T9 Prediction**.
2. **Быстрый старт (`RU + EN + multi_autocc`):**
   - Потоково извлекает только `lib/arm64-v8a/libjni_ykeyboard3.so` (~9,1 МБ) из `Yuri_Keyboard_122.6_v9.apk` через `ZipInputStream` без сохранения 40 МБ APK на диск, проверяет **SHA-256** и переводит `.so` в режим read-only (`setReadOnly()`) в приватной директории приложения (совместимость с Android 14+ Dynamic Code Loading).
   - Скачивает словари `ru`, `en` и модель `multi_autocc` (понимание слов в неверной раскладке и смешанного RU/EN ввода) с проверкой **MD5**.
   - Через встроенный менеджер можно догрузить или удалить любой из **85+ словарей** из каталога `assets-catalog.json`.
3. **Прозрачный фоллбэк на штатный Gboard:**
   Если для текущей раскладки словарь не скачан, а также в полях паролей, телефонов и чисел, патч не вмешивается и передаёт ввод штатному движку Gboard. Удержание клавиш (long-press) и трекпад курсора по пробелу также работают штатно.
4. **Нейрокорректор пунктуации и грамматики (`neurocorrect`, опционально):**
   - Выключен по умолчанию.
   - При включении в настройках скачивает модель `90M_rc_v3_punct-Space-92M-90M_rc_v3_punct-space-Q8_0.gguf` (~94 МБ) и 5 библиотек `llama.cpp` (`libggml-base.so`, `libggml-cpu.so`, `libggml.so`, `libllama.so`, `libnative-lib.so`, загружаемых в строгом топологическом порядке зависимостей).
   - Работает в отдельном фоновом потоке после проверки свободной ОЗУ, никогда не тормозит основной C++ T9 и предлагает правку предложения по нажатию на чип `✨` на панели кандидатов.

---

## Локальная проверка и сборка

Прогнать Python-тесты каталога ассетов и идемпотентности `apply_overlay.py`:

```bash
python3 -m unittest discover -s tests -v
```

Собрать `.mpp` локально (требуется Java 21, Android SDK и `GITHUB_ACTOR` / `GITHUB_TOKEN` с правом `read:packages`):

```bash
export GITHUB_ACTOR="<your-github-username>"
export GITHUB_TOKEN="<your-read-packages-pat>"
bash scripts/build_with_upstream.sh \
  --upstream-tag v5.1.1 \
  --repo-slug "<OWNER>/BetterGBoard"
```

Собранные `patches-<version>.mpp`, `patches-bundle.json` и `patches-list.json` появятся в `build/dist/`.
