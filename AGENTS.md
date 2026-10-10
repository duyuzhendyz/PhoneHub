# AGENTS.md — PhoneHub

## Project Overview

PhoneHub is a phone-PC management suite with two components:
- **Android App** (`app/`): Kotlin source in `app/src/main/java/com/phonehub/`. Package `com.phonehub`. AGP 8.5.2, compile/target SDK 36, min SDK 24, JDK 17.
- **Desktop App** (`desktop/`): Python 3.8+ with PyQt5. Widgets are **native Qt** (the theme layer lives in
  `desktop/ui/`: global QSS + `ui/compat.py` shims the qfluentwidgets names onto native widgets).
  Flask + waitress HTTP backend on port **58627**. qfluentwidgets is still a runtime dep, but only for its
  `FluentIcon` icon engine.

The project bundles its own JDK 17 (`jdk17/`), Android SDK (`android-sdk/`), and Gradle 8.9 (`gradle-dist/`). No external toolchain needed.

History of changes: `HISTORY.md`. Working notes and pitfalls: `.workbuddy/memory/`.

---

## ⚠️ There Are TWO Desktop Versions — change BOTH

| Version | Path | UI layer |
|---|---|---|
| **Main project** | `F:\PhoneHub\desktop` | Native Qt widgets + the self-written `ui/` theme layer (`ui/palette.py` QSS template, `ui/compat.py` forwarding to the real qfluentwidgets controls, `ui/window_shell.py` hand-drawn sidebar) + `control_panel.py` three-pane panel |
| **Legacy copy** | `F:\PhoneHub_backups\PhoneHub_legacy\desktop` | **Plain qfluentwidgets**, no `ui/` directory. Comes from the 2026-10-04 20:32 backup (git HEAD `0d040d9`). See its `README_移植说明.md` for which commit each port came from |

The 2026-10-04 rewrite of the main project's UI layer was not what the user wanted, so the original UI was kept side by side. **Rules:**

- **Any desktop logic / bug fix must be applied to BOTH copies.** Fixing only the main project means "the bug is still there" when the user switches — that's on me, not the user.
- **Verify by launching both** (`main.py` in each dir; check the logs for exceptions).
- **Port logic only — never the UI layer.** Do not copy `ui/` or `control_panel.py` into the legacy copy; it uses qfluentwidgets natively and must not have them.
- Shared modules (`media_library.py`, `win_priority.py`) → just copy the file to both.
- The legacy version has no permissive constructor signatures (`PushButton(text='', parent)` doesn't exist there). Any `super().__init__("", parent)` must become `super().__init__(parent)`.
- **The two `main.py` files cannot run at the same time** — they bind the same ports (58627 / 5423 / 5678). Exit the current one from the tray first.

`desktop/_port_to_legacy.py` is the reusable porting script: `patch()` does old→new snippet replacement, tags each hunk with its source commit, and **reports anything that doesn't match instead of skipping silently**.

---

## Build & Run Commands

### Android App

```batch
:: Full build (uses bundled gradle + JDK, offline mode)
run_gradlew.bat
:: or equivalently (use the F: path — see the note below):
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" assembleDebug --no-daemon --console=plain --offline

:: Build output: app\build\outputs\apk\debug\app-debug.apk

:: Open APK output directory
start.bat
```

**Note:** `gradlew.bat` is a wrapper stub. Always use `run_gradlew.bat` or the bundled Gradle directly. Standard AGP compile/kotlin tasks are available. APK is signed with `jarsigner` using `phonehub.keystore` (password: `phonehub123`).

**⚠️ Run Gradle from `F:\PhoneHub`, not `C:\PhoneHub`.** `C:\PhoneHub` is a directory junction to
`F:\PhoneHub`; building through the C: path makes the incremental cache's root path mismatch and fails with
`Task 'assembleDebug' not found`.

**⚠️ If you add/remove an id in `public.xml`, you MUST `clean assembleDebug`.** Incremental compilation caches
the `R` class, so without a clean the app crashes at runtime with `NoSuchFieldError`. New ids must be appended
after the *actual* last id and keep both alphabetical and numeric ordering continuous — see the memory notes
in `.workbuddy/memory/` before touching that file.

### Desktop App (Python)

```batch
:: Install dependencies (venv recommended)
pip install -r desktop\requirements.txt

:: Run the desktop app
python desktop\main.py
```

**⚠️ PyQt5 lives only in `F:/Program Files/python38/python.exe` — and the interpreter a bare `python`
resolves to depends on *whose* shell you are in** (corrected 2026-10-07 after the user pushed back):
- **In the user's own cmd / PowerShell**, a bare `python` **is** that 3.8 install (it's registered in
  `HKLM\SOFTWARE\Python\PythonCore\3.8\InstallPath`). `python desktop\main.py` just works — write
  user-facing instructions that way, don't litter them with absolute paths.
- **In an agent sandbox**, the managed runtime is prepended to `PATH`, so a bare `python` resolves to a
  3.13 build with no PyQt5 → GUI self-checks die with `ModuleNotFoundError: No module named 'PyQt5'`.
  **When you run scripts yourself, always use the absolute path.**

Also note the desktop app must be **restarted** for code changes to take effect, and its embedded web
views target **Chromium 83** — avoid `inset:0` (87+) and `flex gap` (84+).

### Tests

**Android** — 15 pure-JVM unit tests (JUnit 4.13.2 + Robolectric 4.16) in `app/src/test/java/com/phonehub/`:
`PublicXmlTest` (8), `ThemeColorTest` (5), `SmokeTest` (2). They cover the `public.xml` fixed-ID table
and dark-theme color values. `DemoShotTest` renders real screens to PNG for docs/videos — it is **not** a
regression test and is excluded by `filter { excludeTestsMatching("*DemoShotTest*") }` in `app/build.gradle.kts`.

```batch
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" :app:testDebugUnitTest --offline -Pkotlin.compiler.execution.strategy=in-process
:: report: app\build\reports\tests\testDebugUnitTest\index.html
```

- Run this **instead of** `clean assembleDebug` when you only changed resources/themes (~2 min vs ~30 min).
- ⚠️ The **first** run must be online (junit/robolectric are not in the offline cache); after that `--offline` works.
- ⚠️ **This machine has no hardware virtualization** (i5-4210U, no VT-x) — official AVD, LDPlayer and NoxPlayer
  all fail to start. Do not try to install an emulator; test through pure JVM only.
- ⚠️ If a test **reads source files directly** (e.g. parsing `public.xml`), Gradle cannot see that dependency and
  will wrongly report `UP-TO-DATE` while the test never runs. `build.gradle.kts` declares them via
  `tasks.withType<Test>().configureEach { inputs.files(...) }` — **add any new such test to that list.**

**Python** — no tests are configured. If you add them, use `pytest`: `pytest desktop/tests/`.

### Linting / Formatting

No linting or formatting tools are configured (no `.editorconfig`, `ruff`, `black`, `ktlint`, or `detekt`). Follow the style guidelines below manually.

---

## Code Style Guidelines

### Python Desktop (`desktop/`)

- **Framework:** PyQt5 with **native Qt widgets**. Import widgets from `ui.compat`, **not** `qfluentwidgets` — `ui/compat.py` re-exports the same names (`PushButton`, `BodyLabel`, `InfoBar`, `FluentIcon`, …) backed by native Qt, so page code is unchanged. Flask + waitress HTTP backend for phone communication.
- **Naming:** `snake_case` for functions/methods/variables, `PascalCase` for classes, `UPPER_SNAKE_CASE` for constants.
- **Imports:** Standard library first, then third-party (PyQt5, flask, requests, psutil, PIL, etc.), then local modules (`styles`, `connection_manager`, `ui.*`, `pages.*`). No enforced import sorter. Group imports with blank lines between sections.
- **Threading:** Use `threading.Thread(daemon=True)` for background tasks. Use PyQt5 `pyqtSignal` + `QObject` for cross-thread UI updates.
- **Error handling:** Prefer specific exception catches (e.g., `except FileNotFoundError:`). Bare `except Exception:` blocks exist in legacy code — avoid adding new ones.
- **Logging:** Use the project's `log()` function from `connection_manager.py`. For new modules, use the `logging` module with the `"phonehub"` logger.
- **Comments/docstrings:** Written in Chinese (中文). Follow this convention. Module-level docstrings use the `"""..."""` format.
- **Encoding:** UTF-8 throughout. Entry point uses `.pyw` extension (windowless), but `main.py` is the actual runner.
- **Data persistence:** JSON files in `~/PhoneHub/data/` (settings, theme).
- **UI styling:** Colors via `_c()` from `styles.py` (which reads `ui/palette.py`). The app ships **2 themes** — `ttk-light` and `ttk-dark` (real-machine ttk measurements); switch with `styles.set_theme(name)` or `palette.set_palette(name)`. The other 9 modern styles live in `ui/designs.py` but are **no longer registered in `palette.THEMES`** — they are exposed only as `palette.SHOWCASE` for the standalone `ui_showcase.py` preview tool, and never appear in the settings dropdown.
- **⚠️ Light/dark detection has exactly one entry point:** `ui.palette.is_dark(pal=None)` (compares the `window` background luma against 140). **Never write `current_name() == 'dark'` or `'light' in get_theme()`** — the real keys are `ttk-light`/`ttk-dark`, so those checks are silently always false and cause white-on-dark title bars. Offscreen self-check: `desktop/ui/_smoke_titlebar.py`.

### Kotlin Android (`app/src/main/java/com/phonehub/`)

- **Package:** `com.phonehub`
- **Naming:** `PascalCase` classes, `camelCase` methods/properties, `SCREAMING_SNAKE_CASE` constants.
- **Architecture:** Singleton via `companion object` (e.g., `ConnectionManager.INSTANCE`). `AppCompatActivity` for UI activities.
- **State:** Kotlin `StateFlow`/`MutableStateFlow` for reactive state. `CoroutineScope` + `launch`/`async` for async work.
- **Coroutines:** Heavy use of `suspend` functions and coroutine builders (`launch`, `async`, `runBlocking`).
- **Networking:** Ktor client (`io.ktor`) with JSON serialization via `kotlinx-serialization`. OkHttp as engine.
- **Camera/Media:** CameraX (`camera-core`, `camera-view`, `camera-camera2`). MediaProjection for screen capture.
- **Error handling:** `try/catch` with minimal logging. `Log.e()` for error output. Empty catch blocks exist in legacy code — avoid adding new ones.
- **Strings:** Chinese (中文) for UI strings.
- **Dependencies:** Kotlin 1.9.23, Coroutines 1.7.3, Ktor 2.3.7, Coil 2.5.0, Material 1.12.0.

---

## Architecture Notes

### Communication Protocol

Phone connects to PC via HTTP (Flask server). Channels are an enum with explicit priorities —
`ChannelType(val priority: Int) { NONE(0), ADB(30), WIFI(20), PAW(10) }` in `connectionmanager.kt`:
1. **ADB** (USB, priority 30) — highest, uses `adb forward`
2. **WiFi** (direct LAN, priority 20)
3. **PAW** (Cloudflare tunnel, priority 10) — remote access; the key is `paw`, not `tunnel`
4. **NONE** (disconnected)

Connection falls back down this list: ADB fails → WiFi → PAW.

API endpoints: `/api/poll`, file upload/download, clipboard sync, remote command execution, screen capture stream.

### Key Python Files

| File | Purpose |
|------|---------|
| `main.py` | Entry point, system tray, QApplication setup |
| `main_window.py` | `MainWindow(PhoneHubWindow)` — navigation, **13 pages**, status bar |
| `connection_manager.py` | Flask server (58627), channel mgmt, file/clipboard/screen operations, `log()` utility |
| `styles.py` | `set_theme()` / `get_theme()`, color constants `_c()`, Windows dark title bar |
| `ui/palette.py` | Theme registry (**2 themes**) + `is_dark()` — the **only** light/dark check. Also exposes `SHOWCASE` / `SHOWCASE_LABELS` / `SHOWCASE_ORDER` for the preview tool |
| `ui/designs.py` | Color data for the 9 modern styles — **preview only**, not in `THEMES` |
| `ui_showcase.py` | Standalone tool: shows the 9 modern styles side by side (not a product feature) |
| `theme_demo.py` | Standalone tool: ttk light vs dark side by side |
| `ui/compat.py` | Native-Qt replacements exported under qfluentwidgets' names |
| `ui/window_shell.py` | `PhoneHubWindow` — replaces qfluentwidgets' `FluentWindow`, uses the native title bar |
| `web_pcscreen.py` | Standalone web app: streams the PC screen to the phone browser (1845) |
| `livemap/` · `audio_web_player/` | Standalone web apps: live route map (5678), PC audio player (4598/4599) |
| `pages/screen_mirror.py` | 投屏与反向控制页面：5423 投屏服务的控制台（启停服务/打开「手机屏幕」窗口/轮询 `/status`/录制开关）+ 手机遥控与「推流电脑画面到手机」 |
| `mirror_server.py` | **照搬自 `cs_apps/Screen_mirroring/pc/server.py`**：监听 5423，收手机 JPEG/PCM、录制 mp4+mp3、反控命令下行、`/live` 网页；桌面 app 用 `start_server_thread()`/`stop_server()` 启停 |
| `live_window.py` | **照搬自参考工程**：tkinter「手机屏幕」窗口（画面/声音/录制/两点滑动/方向键校准），由上面那个服务拉起 |
| `pages/*.py` | **13 navigation pages** (dashboard, file_transfer, clipboard_sync, text_share, screen_mirror, camera, notifications, location_map, file_manager, apk_install, app_manager, push_web, settings) plus two non-nav modules: `remote_control.py`, `receive_popup.py` |

---

## Screen Mirroring Module（投屏与反向控制）

**整段照搬自 `cs_apps/Screen_mirroring/`**：除了"嵌进两端的界面"，**端口与协议一律不变**。
手机端引擎 = `app/src/main/java/com/phonehub/phonemirrorservice.kt`（≈参考工程 `MirrorService.kt`）；
PC 端程序 = `desktop/mirror_server.py` + `desktop/live_window.py`（≈参考工程 `pc/server.py`、`pc/live_window.py`）。

### 端口与进程模型
- 手机→电脑投屏走 **5423**（`PHONEHUB_MIRROR_PORT` 可覆盖），由 `mirror_server.py` 在桌面 app 进程内以
  线程方式启停（`start_server_thread()` / `stop_server()` / `open_live_window()`）。
- 桌面 app 自有的手机连接通道仍是 **58627**（`connection_manager.py`；另有 `web_pcscreen.py` 的 1845）。
  **投屏不再经过 58627** 的帧/音频接口。
- `live_window.py` 是独立 tkinter 进程（"手机屏幕"窗口）：画面 `/stream`、声音 `/audio_stream`、录制开关、
  两点滑动、方向键校准都在它里面；服务开始录制时会自动拉起，投屏页也能手动打开。
- 手机端 `PhoneHubMirrorService` 自带 MediaProjection 管理（`mirror_prefs` 存授权/档位/电脑列表），
  与截图用的 `ScreenCaptureService` 并存互不干扰。

### 协议（与参考工程一字不改）
- 手机 → PC：`POST /upload`（jpeg，头 `X-Capture-Ts`/`X-Seq`/`X-Ctrl`）、`POST /audio_start?rate=&ch=&bits=`、
  `POST /audio`（PCM，头 `X-Audio-Seq`）、`POST /stop`。
- PC 路由全集：`/start /stop /audio_start /audio /audio_stop /audio_stream /remote_tap /remote_swipe
  /record/start /record/stop /upload /status /output/<f> /stream /frame.jpg /live /`。
- 反向控制：PC 把 `{"cmds":[{id,type:"tap"|"swipe",fx,fy[,fx2,fy2,ms],offx,offy}]}` 搭 `/upload`、`/audio`
  的响应顺风车下发（延迟 ≤ 一帧、无 ACK）；手机端解析后调
  `PhoneHubAccessibilityService.performTap/performSwipe`（EMUI 零长路径已用 moveTo+lineTo 规避）。
- 电脑端发起投屏：`send_action("mirror_start", {mirror_ip, mirror_port})`（58627 通道，只传地址），
  手机端收到后走和手机页按钮同一条路（没有授权就先弹系统授权框）。

### 两端界面挂载点
- **手机**：`res/layout/page_screen_mirror.xml`（MainActivity 页面 index 8）= 参考工程 MainActivity 的控件
  （电脑 IP/端口、清晰度/音质/模式下拉、开始/停止投屏、无障碍设置/清除授权/断开所有、状态、FPS）；
  状态与帧率通过 `PhoneHubMirrorService.resultFlow` / `fpsFlow` 回传（取代参考工程的 LocalBroadcastManager）。
- **电脑**：`pages/screen_mirror.py` = 5423 服务控制台（启停服务、打开窗口/`/live`、轮询 `/status` 显示
  录制/帧率/连接态、录制开关），并保留原有手机遥控（音量/静音/锁屏/返回/主屏/最近/通知栏/控制中心/截图）
  与「推流电脑画面到手机」。原先那套 PyQt 投屏窗口（`MirrorWindow`/`MirrorCanvas`）已删除。

### 录制输出
- 目录：`desktop/output/`（`mirror_server.OUTPUT_DIR`，跟着脚本目录走）。
- 产物：`mirror_YYYYMMDD_HHMMSS.mp4`（定 60fps 节拍器铺帧 + 内录音轨）、`audio_*.pcm/wav/mp3`。
- 默认**不录制**：手机只管推流，录不录由 PC 的 `/record/start|stop`（窗口按钮或投屏页按钮）决定。

---

## Common Pitfalls

1. **Use bundled toolchains.** Always reference `jdk17/`, `android-sdk/`, `gradle-dist/` paths directly — do not rely on system-installed JDK/SDK.
2. **`desktop/requirements.txt` pins are deliberate — do not upgrade them.** Its header lists 5 hard constraints
   (werkzeug `==2.2.3`, winsdk `==1.0.0b10`, opencv `4.11.0.86` with numpy `1.24.4`, and the real PyPI
   distribution name `PyQt-Fluent-Widgets`, not `qfluentwidgets`). Bumping any of them breaks the install or the app.
   Do not add PySide6 imports — the GUI is PyQt5. PyQt5 lives only in
   `F:/Program Files/python38/python.exe`; whether a bare `python` reaches it depends on the shell
   (see the Build & Run note above) — in an agent sandbox, use the absolute path.
3. **端口**：桌面 app 自有的手机通道是 **58627**（`connection_manager.py`，硬编码）；**手机→电脑投屏是 5423**
   （`mirror_server.py`，端口与协议照搬 `cs_apps/Screen_mirroring`，可用 `PHONEHUB_MIRROR_PORT` 覆盖）；
   另有 `web_pcscreen.py` 的 1845（电脑→浏览器）、`livemap/` 的 5678（路线图网页）、
   `audio_web_player/` 的 4598/4599（电脑声音网页）。互不相干，别把投屏流量接到 58627 上。
   **走 Cloudflare 隧道时每个服务端口都要「两处适配」**：① 电脑端 handler 兼容 `/<端口>` 前缀；
   ② 手机端地址按当前通道推导（隧道 → `<隧道根>/<端口>`、ADB → `127.0.0.1:<端口>`、WiFi → `<电脑IP>:<端口>`），
   不要写死局域网 IP。**隧道两端禁止自动获取公网地址，只能用户手填。**
4. **Secret token** is in `connection_manager.py` (default: `"541881452418845"`), loaded from `settings.json` if present.
5. **Version control**: this repo is a git repository — remote `https://github.com/duyuzhendyz/PhoneHub.git`,
   branch `master`. Pushing over HTTPS requires a GitHub PAT (the locally cached credential expires).
   Before `git add -A`, make sure no recording/build artifacts are staged: `desktop/output/`,
   `cs_apps/**/output/`, `*.hprof` and `cs_apps/**/decompiled/` are already in `.gitignore`
   (a previous commit was rejected by GitHub with GH001 because it contained a 177 MB `.pcm`).

---

## Adding New Features

### New Desktop Page

1. Create `desktop/pages/your_page.py` — a `QWidget` subclass, importing widgets from `ui.compat`.
2. Import it in `main_window.py`, instantiate it in `_create_pages()`, then add one entry to the
   `nav_items` list: `(page_instance, FIF.<ICON>, "中文标题")` (add `NavigationItemPosition.BOTTOM` for a
   bottom-bar entry, like 设置). `addSubInterface()` wires the sidebar button and the stacked widget.
3. Follow existing page patterns — `pages/dashboard.py` (data-driven cards) or `pages/settings.py` (forms).
4. ⚠️ Colors must come from `_c()`; never hardcode hex values, or the page will break on the other 10 themes.
   Anything theme-dependent (including inline HTML in `QWebEngineView`) must be re-rendered on theme change.

### New Android Feature

1. Add Kotlin source in `app/src/main/java/com/phonehub/`.
2. Register Activities/Services in `app/src/main/AndroidManifest.xml`.
3. Rebuild with `run_gradlew.bat`.
