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

**✅ 外置程序已随工程走（2026-10-10）。** 桌面端过去依赖三个**外部**程序——系统 Python、
adb、ffmpeg——都要靠 `PATH`/环境变量找到。现在它们都复制进了工程，代码统一通过
`desktop/toolpaths.py` 取**绝对路径**（工程内优先，`PATH` 仅作最后兜底）：

| 外置程序 | 工程内位置 | 谁在用 |
|---|---|---|
| adb | `desktop/adb/adb.exe`（+ 2 个配套 DLL） | `connection_manager.py`（`_ADB`）、`live_window.py` |
| ffmpeg | `desktop/ffmpeg/bin/ffmpeg.exe`（+ av*/sw* DLL） | `mirror_server.py`（`FFMPEG`，转 mp3 / 合 mp4 音轨） |
| Python | `desktop/python/python.exe` | `start_desktop.bat`、`toolpaths.pythonw()` 拉起「手机屏幕」窗口 |

- ⛔ **系统 PATH 环境变量一个字都不能动。** 本改造的目标只是"程序不依赖 PATH"，
  不是"清掉 PATH"。验证时的隔离手段是：在**自己起的子进程里**临时设
  `$env:PATH='C:\Windows\System32'`（只影响那一个测试进程），绝不写注册表、
  绝不调用 `[Environment]::SetEnvironmentVariable`。
- 这**三个目录都不入 git**（`.gitignore` 已忽略，合计约 840 MB）；重建说明见
  `desktop/python_requirements.txt`，依赖扫描工具 `desktop/_scan_deps.py`。
- `toolpaths` 也**优先用工程内 Python**；找不到才退回 `sys.executable`。
- **不复制 Windows 自带组件**（`shutdown`/`taskkill`/`rundll32`/`explorer`/`osk`/`TabTip`）——
  它们是操作系统的一部分，按名字调用即可。**cloudflared 不由代码拉起**（仅设置页提示用户自填地址），也不纳入。
- ⚠️ 新增调用 adb/ffmpeg 的代码，**必须**从 `toolpaths` 取路径，不要再写裸 `'adb'` / `'ffmpeg'`。

**⚠️ PyQt5 现在有两处：`F:/Program Files/python38/` 和工程内 `desktop/python/`。** 代码写好后
两边都测一遍（`desktop/python/python.exe desktop/toolpaths.py` 可确认解析到了哪一份）。
调试时仍以系统那份为准（依赖最全）；工程内那份是「没装 Python 的机器也能跑」的保底。

**⚠️ 解释器 a bare `python` resolves to depends on *whose* shell you are in**（corrected 2026-10-07 after the user pushed back）:
- **In the user's own cmd / PowerShell**, a bare `python` **is** that 3.8 install (it's registered in
  `HKLM\SOFTWARE\Python\PythonCore\3.8\InstallPath`). `python desktop\main.py` just works — write
  user-facing instructions that way, don't litter them with absolute paths.
- **In an agent sandbox**, the managed runtime is prepended to `PATH`, so a bare `python` resolves to a
  3.13 build with no PyQt5 → GUI self-checks die with `ModuleNotFoundError: No module named 'PyQt5'`.
  **When you run scripts yourself, always use the absolute path.**
- ⚠️ **Agent sandbox 的另一个坑（2026-10-10 实测）**：沙箱会限制**工作区内**的可执行文件写工作区
  **外**的路径。表现是 `desktop/ffmpeg/bin/ffmpeg.exe` 写 `%TEMP%` 报 `Permission denied`、
  `desktop/python/python.exe` 写 `C:\Users\...\PhoneHub\` 报 `Permission denied`，而**同一份文件复制到
  工作区外就一切正常**。这不是程序缺陷——别为此改代码。验证时把输出目录指到工程内即可。

Also note the desktop app must be **restarted** for code changes to take effect, and its embedded web
views target **Chromium 83** — avoid `inset:0` (87+) and `flex gap` (84+).

**⛔ QtWebEngine 默认完全不自动加载（2026-10-10，用户拍板）。** 部分机器上 Chromium 初始化会
**原生崩溃整个进程**（`0xC0000005`，try/except 拦不住）；实测另一台电脑：启动后约 3 秒闪退、日志停在
「开始预热内嵌浏览器…」，且带 `--no-sandbox` 保守标志仍崩。因此现在**两条自动路径都关死了**：
- `main.py` 不再调度预热（除非设 `PHONEHUB_MAP_WARMUP=1`）；
- `location_map.showEvent` 进页面不再自动创建视图（除非设 `PHONEHUB_MAP_EMBED=1`），
  页面上是手动按钮「加载内嵌地图」＋「在浏览器中打开」。
想看地图一律走用户点击；别再加任何"自动拉起 Chromium"的路径。main.py 里保留了一套
崩溃记账/降级状态机（`~/PhoneHub/data/map_warmup.marker` / `webengine_crashes.txt` /
`webengine_warmed_up.txt`：预热前落标记、稳定 60 秒解除、下次启动据此计数并升 flags 档位），
只在手动开启时生效——改这块前先读 main.py 的注释。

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
| `toolpaths.py` | **外置工具路径的唯一入口**：解析工程内 `adb/`、`ffmpeg/`、`python/` 的绝对路径（`ADB`/`FFMPEG`/`PYTHON`/`pythonw()`/`adb_argv()`/`ffmpeg_argv()`）。新增调用一律从这里取，别写裸 `'adb'`/`'ffmpeg'` |
| `python_requirements.txt` | 工程内置 Python 运行时（`desktop/python/`，不入库）的说明与重建清单 |
| `_scan_deps.py` | 依赖扫描：列出运行时真正加载的第三方包（重建内置运行时用） |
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
  /record/start /record/stop /upload /status /output/<f> /stream /frame.jpg /request_full`。
  （`/live` 网页预览已于 2026-10-18 按用户要求删除。）
- 反向控制：PC 把 `{"cmds":[{id,type:"tap"|"swipe",fx,fy[,fx2,fy2,ms],offx,offy}]}` 搭 `/upload`、`/audio`
  的响应顺风车下发（延迟 ≤ 一帧、无 ACK）；手机端解析后调
  `PhoneHubAccessibilityService.performTap/performSwipe`（EMUI 零长路径已用 moveTo+lineTo 规避）。
- 电脑端发起投屏：`send_action("mirror_start", {mirror_ip, mirror_port})`（58627 通道，只传地址），
  手机端收到后走和手机页按钮同一条路（没有授权就先弹系统授权框）。

**2026-10-18 新增的 H.264 路径头**（手机端 `uploadFrame()` 带，服务端 `/upload` 据此分流）：
`Content-Type: application/x-ph-h264`、`X-H264: 1`、`X-Key: 0|1`（是否关键帧）、
`X-Frame-W` / `X-Frame-H`（**编码器实际输出尺寸，已按 4 对齐**，如 540×**1168** 而非采集的 540×1170）。

### 两端界面挂载点
- **手机**：`res/layout/page_screen_mirror.xml`（MainActivity 页面 index 8）= 参考工程 MainActivity 的控件
  （清晰度/音质/模式下拉、开始/停止投屏、无障碍设置/清除授权、状态、FPS）；
  状态与帧率通过 `PhoneHubMirrorService.resultFlow` / `fpsFlow` 回传（取代参考工程的 LocalBroadcastManager）。
  ⚠️ 手机端**无手填 IP/端口**（2026-10-06 删），地址一律由当前连接方式推导。
- **电脑**：`pages/screen_mirror.py` = 5423 服务控制台（打开「手机屏幕」窗口、控制面板、轮询 `/status` 显示
  录制/帧率/连接态、录制开关），并保留原有手机遥控（音量/静音/锁屏/返回/主屏/最近/通知栏/控制中心/截图）
  与「推流电脑画面到手机」。原先那套 PyQt 投屏窗口（`MirrorWindow`/`MirrorCanvas`）已删除。

### 录制输出
- 目录：`desktop/output/`（`mirror_server.OUTPUT_DIR`，跟着脚本目录走）。
- 产物：`mirror_YYYYMMDD_HHMMSS.mp4`（定 60fps 节拍器铺帧 + 内录音轨）、`audio_*.pcm/wav/mp3`。
- 默认**不录制**：手机只管推流，录不录由 PC 的 `/record/start|stop`（窗口按钮或投屏页按钮）决定。

### 🔴 H.264 硬编码路径（2026-10-18 起，投屏默认走这条）

**链路**：手机 `VirtualDisplay` → `MediaCodec` input Surface → H.264 裸流（多帧合并成一批 POST）
→ PC 常驻 ffmpeg 子进程解码成 MJPEG → `_live_jpeg` → `/stream` → 「手机屏幕」窗口。

**手机端**：`app/src/main/java/com/phonehub/h264encoder.kt`（新建，`com.phonehub` 包）。
- `setupDisplay()` **H.264 优先**，失败自动回退 ImageReader/JPEG 路径（`usingH264=false`）。
- 开关：`PhoneHubMirrorService.isH264Enabled(context)` / `setH264Enabled()`，默认**开**。
- 参数**只留最基础 4 个**：`KEY_COLOR_FORMAT` + `KEY_BIT_RATE` + `KEY_FRAME_RATE` + `KEY_I_FRAME_INTERVAL`。
  ⛔ **加 `KEY_PRIORITY`/`KEY_LATENCY`/`KEY_PREPEND_HEADER_TO_SYNC_FRAMES` 会让 configure 抛
  `CodecException: Error 0x80001001`**（实测荣耀 9X / 麒麟 810 / Android 10）。
- ⚠️ **分辨率必须按 4 对齐**（该机 `<Limit name="alignment" value="4x4"/>`），否则同样 0x80001001。
  对齐后的值由 `H264Encoder.alignedW()/alignedH()` 暴露，**上报 `X-Frame-W/H` 必须用对齐值**。

**PC 端**：`mirror_server.py` 的 `_h264_*` 一族 + `_h264_reader_loop()`（独立线程）。
- ffmpeg 命令是**定死的，别乱调**（细节 `PITFALLS.md` §T2）：
  `-probesize 200000 -analyzeduration 200000 -vsync passthrough -f mjpeg -q:v 2 -huffman optimal -flush_packets 1`
- ⛔ **不能加 `-fflags nobuffer`**（管道解码直接 0 帧，文件解码却正常，极具误导性）
- ⛔ **不能输出 rawvideo**（540p bgr24 每帧 1.9MB × 60fps = 113MB/s 过管道，帧率钉死 8.6fps）
- ⛔ **`-q:v` 是 qscale：2=最好、31=最差**。写 5 会明显块噪（"糊成屎"）
- 读取必须 `read1(n)` 不能 `read(n)`；切帧必须 `while` 不能 `if`（一次 read 可能带回多帧）

**三项流畅度优化**（都在 `phonemirrorservice.kt` / `mirror_server.py`）：
| 优化 | 入口 |
|---|---|
| 自适应码率 ABR | `measureRtt()` + `maybeAdaptBitrate()`；RTT<25ms 好 / >45ms 差；降 ×0.8 立即、升 ×1.1 需连续 12 次好样本 |
| 省带宽档「抗抖动 · 720x1560」| `isEcoTier()` / `setEcoTier()`，`mirror_eco_tier`，默认**关**；码率硬压 `ECO_MAX_BPS=800_000` |
| 抗抖动（服务端）| `/stream` 用 **`_live_jpeg` 覆盖模型**，**不要**做队列+节拍器（实测会延迟 3-4 秒）|

**⚠️ 遗留未解决**：`/stream` 目前只到 **28fps**（目标 60）。已排除 9 个因素，
但真实 `mirror_server.stream` 比结构完全相同的复刻版慢一半（23~28 vs 54.5）。
动这块前先读 `PITFALLS.md` §T3/T4 与 `.workbuddy/memory/2026-10-18.md` §六。

### ⚠️ 「手机屏幕」窗口的显示性能（live_window.py）
- `tick()`（QTimer **8ms**）**在 UI 线程里同步跑 `render()`**，Qt 不会排队过期帧。
  **禁止给 tick() 加"跳过一帧"式的背压丢帧**——2026-10-10 加过一次，实测最高 30~40fps 掉到 ≤10fps，
  已删除并在代码里留注释。要提速只能让 `render()` 本身更快（`draft()` 降采样 + 缩小用 BOX、
  放大用 BILINEAR、尺寸差 <3% 不缩），不能主动丢帧。
- 唯一允许的"不渲染"是**窗口最小化 / 显式隐藏**时（只推进 `last_seq`，恢复可见自动补最新帧）。
  判断必须用 `self.window().isMinimized()` + `self.isVisible()`；中央控件自己的 `isVisible()`
  在最小化时仍为 True，用错等于没生效。
- `_pil_to_pixmap` 的 `tobytes("raw","RGB", width*3)` **必须显式传 stride**：默认按 4 字节行对齐补零，
  宽非 4 的倍数（draft 1/2 后的奇数宽）会整幅逐行错位。
- `run()` 里调 `winmm.timeBeginPeriod(1)`：Windows coarse timer ~15.6ms 粒度会把 20ms 轮询合并成
  ~31ms，把显示帧率钉死在 30fps 以下。
  ⚠️ **`mirror_server.py` 也必须调**（`_raise_timer_resolution()`，2026-10-18 补）——
  **两处是两个独立进程，各调一次**。服务端漏调会让 `/stream` 的 `sleep(1/60)` 被量化成 31.2ms，
  帧率钉死在 32fps 以下（这就是"帧率比一开始还低"的真因）。
- **tick 周期本身就是显示帧率上限**：`render_ms` 明显小于它时，实测 fps 却卡在 30 上下，
  说明是定时器粒度而不是渲染慢 —— 先确认 `timeBeginPeriod(1)` 生效，别去动渲染逻辑。
- 状态栏「渲染xxms」就是 `render_ms`（滑动平均）：>15ms 说明卡在 PC 显示端；
  fps 低但 render_ms 小 → 查网络/手机端产帧。
- **H.264 路径下窗口每帧走整帧 JPEG**（服务端已解成 MJPEG 并覆盖 `_live_jpeg`），
  `render_tiles()` 只在手机端 JPEG 增量路径才会被触发。

### 调试开关（手机端）
- `showDebugInfo`（`getDebugInfo`/`setDebugInfo`，默认 **false**）：投屏页那行采集/送达帧率、
  编解码耗时、瓦片统计。设置页 MaterialSwitch `zWMirrorDebug` 控制。
- `use_h264`（`isH264Enabled`/`setH264Enabled`，默认 **true**）：H.264 硬编码总开关，个别机型编码器异常时可关。
- `mirror_eco_tier`（默认 false）：省带宽档。

### ⛔ Miracast 接收：官方 API 第三方用不了（2026-10-18 已完整验证）
`Windows.Media.Miracast.MiracastReceiver` 可激活、可 `CreateSession(null)`，
但 **`Start()` 对第三方进程恒拒绝** —— 被 `rescap:Capability`（`teamEditionExperience` /
`inputForegroundObservation`）按 **PackageSid** 硬锁，全机只有系统 `Microsoft.PPIProjection` 持有授权。
管理员权限 / 开发模式 / 自签 MSIX / 先跑系统 Receiver 初始化 **全部无效**。
细节 `PITFALLS.md` §U。`desktop/cast_receive.py` 是借系统接收端 + `mss` 抓屏的兜底实现
（`PrintWindow` 抓不到 UWP，系统窗口必须露着）。



---

## Common Pitfalls

1. **Use bundled toolchains.** Always reference `jdk17/`, `android-sdk/`, `gradle-dist/` paths directly — do not rely on system-installed JDK/SDK.
2. **`desktop/requirements.txt` pins are deliberate — do not upgrade them.** Its header lists 5 hard constraints
   (werkzeug `==2.2.3`, winsdk `==1.0.0b10`, opencv `4.11.0.86` with numpy `1.24.4`, and the real PyPI
   distribution name `PyQt-Fluent-Widgets`, not `qfluentwidgets`). Bumping any of them breaks the install or the app.
   Do not add PySide6 imports — the GUI is PyQt5. PyQt5 lives in **two** places now:
   `F:/Program Files/python38/python.exe`（调试用，依赖最全）and the in-project
   `desktop/python/python.exe`（保底，随工程走）；which one a bare `python` reaches depends on the shell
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

---

## ⛔ 硬规矩：每轮对话结束必须 git 提交并 push 到云端（2026-10-22 用户要求）

用户原话："每次一轮对话完成时必读要git到云端"

- 每一轮工作收尾时，**必须** git add -A → git commit → git push origin master
- 提交前先逐文件 py_compile / 构建验证，**绝不允许把编译不过的代码推上去**
- 2026-10-22 教训：批量脚本改 Python 时连续两次改出 IndentationError，
  三份 live_window.py 同时坏掉，用户被吓到。**批量改完必须立刻逐文件编译**，
  不能用一次编译结果代表全部文件。
- push 需要 GitHub PAT；凭据过期时要明确告知用户，不能默默失败。


---

## 🔴 受限沙箱里跑 Gradle（2026-10-23 实测，踩了一小时）

在"只允许写工作区"的沙箱里（Codex/DSH 都是），**Gradle 连启动都起不来**，跟代码无关。
三处都会炸，且报错完全不提沙箱：

| 现象 | 真因 | 修法（已写进 `gradle.properties`） |
|---|---|---|
| `Could not initialize native services` / `Failed to load native library 'native-platform.dll'` / `FileNotFoundException: registry.bin.lock (拒绝访问)` | 守护进程要写 `%USERPROFILE%\.gradle` | `org.gradle.jvmargs` 加 `-Dorg.gradle.native.dir=F:/PhoneHub/.gnative`；命令行再用 `GRADLE_USER_HOME=F:\PhoneHub\.gradlehome`（caches 需从 `%USERPROFILE%\.gradle\caches` robocopy 一份，约 1.5 GB，`.gitignore` 已忽略） |
| `:app:compileDebugKotlin` 报 `AccessDeniedException: ...\Temp\kotlin-compiler-in-*.alive` | Kotlin 编译器往 `java.io.tmpdir` 写心跳文件 | `org.gradle.jvmargs` **和** `kotlin.daemon.jvmargs` 都要加 `-Djava.io.tmpdir=F:/PhoneHub/.tmp` |
| `apksigner` 报 `createTempFile` 失败 | 同上，JVM 临时目录 | 设 `JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=F:/PhoneHub/.tmp`（`-J-D...` 会被 .bat 弄坏） |

⚙️ 可用的构建命令（沙箱内）：

```powershell
cd F:\PhoneHub
$env:GRADLE_USER_HOME="F:\PhoneHub\.gradlehome"
$env:GRADLE_OPTS="-Dorg.gradle.native.dir=F:\PhoneHub\.gnative -Djava.io.tmpdir=F:\PhoneHub\.tmp"
$env:LOCALAPPDATA="F:\PhoneHub\.localappdata"; $env:TEMP="F:\PhoneHub\.tmp"
& "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" assembleDebug --console=plain --offline
```

**签名**：`app/build.gradle.kts` 的 `debug` 也改用 `phonehub.keystore`（2026-10-23）。
之前 debug 走 `~/.android/debug.keystore`，跟手机里装着的包签名对不上，每次 install 都
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能 uninstall（用户设置全丢）。

## 🔴 投屏只走 scrcpy（2026-10-23 用户拍板）

自研投屏链路（JPEG 瓦片 / H.264 硬编 → ffmpeg 解码 → `/stream`）**已停用**：

- 电脑端画面 = 直接跑 scrcpy（`-m 1080 --video-codec=h265 --no-audio --window-title=PhoneHubScrcpy`），
  控制条（「竖条」）是 `live_window.py` 自己，贴左侧、`SetWindowPos` 原生对齐、5ms 跟随。
- 手机端 = 只剩「授予权限」「连接」两个按钮，`getMirrorMode()` **恒为仅音频**，只上传内录 PCM。
- `mirror_server.py` 的 `SCRCPY_ONLY = True` 让 `/upload`、`/frame.jpg` 直接 204；
  音频（`/audio*`）与录制（`/record*`）不受影响。改 `False` 即可整条回滚。
- ⚠️ 被隐藏的手机端控件 id **一个都不能删**（`public.xml` 固定 ID 表 + `findViewById` 都在用）。
