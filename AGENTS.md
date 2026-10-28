# AGENTS.md — PhoneHub 开发指南

> 本文件写给 AI 代理和新加入的人。**约定优先于直觉**：下面每一条几乎都对应一次真实的踩坑。

---

## 项目总览

PhoneHub 是手机-电脑互联管理套件，两个组件：

- **Android App**（`app/`）：Kotlin 源码在 `app/src/main/java/com/phonehub/`，包名 `com.phonehub`。
  AGP 8.5.2，compile/target SDK 36，min SDK 24，JDK 17，versionName `2.0` / versionCode `2`。
  **Kotlin 文件共 77 个**（2026-10-28 分块重构 + `core/` 分层后：顶层 55 + `livemap/`4 +
  `toolbox/`8 + `core/`10，合计 30,794 行 —— 数字会随改动漂移，**以实测为准**，
  量法见 `.workbuddy/memory/MEMORY.md §8.6`）。
  顶层 `com/phonehub/*.kt` 55 个（`cm_*` = ConnectionManager 分域、`ui_*` = MainActivity 分页、
  `mirror_*` = 投屏引擎分链路）+ `livemap/`(4) + `toolbox/`(8) + `core/`(10)。详见
  `docs/重构报告-代码分块.md` 与 `tools/ktsplit/README.md`。
- **桌面 App**（`desktop/`）：Python 3.8+ / PyQt5。控件是**原生 Qt**（主题层在 `desktop/ui/`：
  全局 QSS + `ui/compat.py` 把 qfluentwidgets 的名字转发到原生控件）。
  Flask + waitress HTTP 后端，端口 **58627**。qfluentwidgets 仍是运行期依赖，
  但**只为它的 `FluentIcon` 图标引擎**。

工程自带全套工具链：JDK 17（`jdk17/`）、Android SDK（`android-sdk/`）、Gradle 8.9（`gradle-dist/`）。

改动历史见 `HISTORY.md`；工作笔记与踩坑见 `.workbuddy/memory/`（每日日志 + `MEMORY.md` + `PITFALLS.md`）；
工具箱（`.ptim` 插件系统）需求见根目录 `news.md`。

---

## ⛔ 硬规矩：每轮对话结束必须 git 提交并 push 到云端

用户原话："每次一轮对话完成时必读要git到云端"

- 每一轮工作收尾时，**必须** `git add -A` → `git commit` → `git push origin master`
- 提交前先逐文件 `py_compile` / 构建验证，**绝不允许把编译不过的代码推上去**
- 2026-10-22 教训：批量脚本改 Python 时连续两次改出 `IndentationError`，三份 `live_window.py`
  同时坏掉，用户被吓到。**批量改完必须立刻逐文件编译**，不能用一次编译结果代表全部文件。
- push 需要 GitHub PAT；凭据过期时要**明确告知用户**，不能默默失败。
- 远端 `https://github.com/duyuzhendyz/PhoneHub.git`，主分支 `master`，无 CI/CD。
- ⚠️ `git add -A` 之前确认没有把录制/构建产物 staged：`desktop/output/`、`cs_apps/**/output/`、
  `*.hprof`、`cs_apps/**/decompiled/` 已在 `.gitignore` 里
  （历史上曾因提交一个 177 MB 的 `.pcm` 被 GitHub 以 GH001 拒绝）。

---

## ⚠️ 桌面端有**两个版本** —— 改逻辑必须同步两份

| 版本 | 路径 | UI 层 |
|---|---|---|
| **主工程** | `F:\PhoneHub\desktop` | 原生 Qt 控件 + 自写 `ui/` 主题层（`ui/palette.py` QSS 模板、`ui/compat.py` 转发、`ui/window_shell.py` 手绘侧栏）+ `control_panel.py` 三栏面板 |
| **旧版副本** | `F:\PhoneHub_backups\PhoneHub_legacy\desktop` | **纯 qfluentwidgets**，没有 `ui/` 目录。来自 2026-10-04 20:32 备份（git HEAD `0d040d9`），见其 `README_移植说明.md` |

2026-10-04 对主工程 UI 层的重写不是用户想要的，所以原始 UI 被保留并行存在。**规则：**

- **任何桌面端逻辑 / bug 修复都必须同时应用到两份。** 只改主工程 = 用户切过去会说"bug 还在"，
  这是我们的责任，不是用户的。
- **靠启动两份来验证**（各自目录下的 `main.py`，检查日志有无异常）。
- **只移植逻辑，绝不移植 UI 层。** 不要把 `ui/` 或 `control_panel.py` 拷进旧版副本 ——
  它原生用 qfluentwidgets，不能有这些文件。
- 共享模块（`media_library.py`、`win_priority.py`）→ 直接整份拷贝到两边。
- 旧版没有宽松构造函数签名（`PushButton(text='', parent)` 在那里不存在）。
  `super().__init__("", parent)` 必须改成 `super().__init__(parent)`。
- **两份 `main.py` 不能同时运行** —— 它们抢同一批端口（58627 / 5423 / 5678）。先从托盘退出当前那个。

> ⚠️ 旧文档提到的 `desktop/_port_to_legacy.py`（自动移植脚本）**当前不存在**，
> 别再照着它找。移植现在靠手工 + 逐文件编译验证。

---

## 构建与运行

### Android

```batch
:: 完整构建（用自带 gradle + JDK，离线）
run_gradlew.bat
:: 等价于（注意用 F: 路径）：
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" assembleDebug --no-daemon --console=plain --offline

:: 产物
app\build\outputs\apk\debug\app-debug.apk

:: 打开产物目录
start.bat
```

**注意：**

- `gradlew.bat` 是个**桩**，别用。一律用 `run_gradlew.bat` 或上面那条自带 gradle 的命令。
- APK 用 `phonehub.keystore` 签名（密码 `phonehub123`）。**debug 和 release 都用它**
  （2026-10-23 起）—— 之前 debug 走 `~/.android/debug.keystore`，与手机里已装的包签名对不上，
  每次 install 都 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能 uninstall（用户设置全丢）。
- ⚠️ **在 `F:\PhoneHub` 下跑 Gradle，不要在 `C:\PhoneHub`。** 后者是指向 F: 的目录联接
  （junction），经 C: 构建会让增量缓存的根路径不匹配，报 `Task 'assembleDebug' not found`。
- ⚠️ **增删 `public.xml` 里的 id 后必须 `clean assembleDebug`。** 增量编译缓存 `R` 类，
  不 clean 会运行时 `NoSuchFieldError`。新 id 要追加在**实际最后一个 id 之后**，
  并保持字母序与数字序**双双连续** —— 动这个文件前先读 `.workbuddy/memory/` 里的笔记。

### 桌面端

```batch
:: 安装依赖（建议虚拟环境）
pip install -r desktop\requirements.txt

:: 运行
python desktop\main.py
```

⚠️ **代码改动后必须重启程序才生效。**

### 测试（Android）

**73 个纯 JVM 用例**（JUnit 4.13.2 + Robolectric 4.16）：

| 文件 | 用例 | 覆盖 |
|---|---|---|
| `PublicXmlTest.kt` | 8 | `public.xml` 固定 ID 表 |
| `ThemeColorTest.kt` | 5 | 深色主题关键取值 |
| `SmokeTest.kt` | 2 | 冒烟 |
| `MirrorFullscreenLayoutTest.kt` | 1 | 投屏全屏进出后底栏仍贴底（⚠️ Robolectric 在受限沙箱里会因创建锁文件失败而红，属环境问题） |
| `core/AbrPolicyTest.kt` | 20 | 自适应码率纯策略（亚毫秒 RTT / 码率下限夹取 / 抗抖动硬顶） |
| `core/CoreModelsTest.kt` | 13 | `ChannelType` 优先级与降级顺序、`PcStatus` 默认值、`TileMeta` 线上格式 |
| `core/ClipboardSearchTest.kt` | 8 | 剪贴板检索（大小写不敏感 / 顺序） |
| `core/CoordinateMapperTest.kt` | 6 | 归一化坐标 → 像素（反控换算） |
| `core/FileSizeTest.kt` | 6 | 文件大小四档边界（固定 Locale） |
| `core/CorePurityTest.kt` | 4 | **架构守卫**：`core/` 禁止 android/androidx 依赖 |

```batch
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" :app:testDebugUnitTest --offline -Pkotlin.compiler.execution.strategy=in-process
:: 报告：app\build\reports\tests\testDebugUnitTest\index.html
```

- 只改资源/主题时**跑这个而不是 `clean assembleDebug`**（约 2 分钟 vs 约 30 分钟）。
- ⚠️ **第一次跑必须联网**（junit/robolectric 不在离线缓存里），之后 `--offline` 才行。
- `DemoShotTest` 渲染真实界面成 PNG 供文档/演示视频用，**不是回归测试**，
  被 `build.gradle.kts` 的 `excludeTestsMatching("*DemoShotTest*")` 排除。
  需要重新生成素材时注释掉那行，再 `--tests "com.phonehub.DemoShotTest"`。
- ⚠️ **本机没有硬件虚拟化**（i5-4210U，无 VT-x）——官方 AVD、雷电、夜神全部起不来。
  **不要尝试装模拟器**，只能走纯 JVM。
- ⚠️ 若测试**直接读源文件**（如解析 `public.xml`），Gradle 看不见这个依赖，
  会错误地报 `UP-TO-DATE` 而测试根本没跑。`build.gradle.kts` 用
  `tasks.withType<Test>().configureEach { inputs.files(...) }` 声明了这些文件 ——
  **新增此类测试必须加进那个列表。**

### 测试（桌面端）

**没有配置测试框架。** 若新增，用 `pytest desktop/tests/`。

⚠️ `desktop/` 下大量 `test_*.py` / `_smoke_*.py` 是**手工探针脚本**（各自 `__main__` 跑），
不是 pytest 用例，别指望 `pytest desktop/` 直接全绿。

### 代码风格检查

**没有配置任何 lint / format 工具**（无 `.editorconfig`、`ruff`、`black`、`ktlint`、`detekt`）。
请手工遵守下面的风格约定。

---

## 代码风格

### Python 桌面端（`desktop/`）

- **框架**：PyQt5 + **原生 Qt 控件**。控件一律从 `ui.compat` 导入，**不要**从 `qfluentwidgets` 导入 ——
  `ui/compat.py` 用原生 Qt 顶替了同名导出（`PushButton`、`BodyLabel`、`InfoBar`、`FluentIcon`…），
  所以页面代码不用改。Flask + waitress 负责与手机通信。
- **命名**：函数/方法/变量 `snake_case`，类 `PascalCase`，常量 `UPPER_SNAKE_CASE`。
- **导入顺序**：标准库 → 第三方（PyQt5、flask、requests、psutil、PIL 等）→ 本地模块
  （`styles`、`connection_manager`、`ui.*`、`pages.*`），各段之间空行。不强制排序工具。
- **线程**：后台任务用 `threading.Thread(daemon=True)`；跨线程更新 UI 用 `pyqtSignal` + `QObject`。
- **异常**：优先捕获具体异常（如 `except FileNotFoundError:`）。遗留代码里有裸 `except Exception:`，
  **不要新增**。
- **日志**：用 `connection_manager.py` 的 `log()`。新模块用 `logging` 的 `"phonehub"` logger。
- **注释/文档字符串用中文**（中文约定）。模块级文档字符串用 `"""..."""`。
- **编码**：全程 UTF-8。入口是 `.pyw`（无控制台），但实际 runner 是 `main.py`。
- **数据持久化**：JSON 文件存 `~/PhoneHub/data/`（设置、主题）。
- **取色**：颜色一律经 `styles.py` 的 `_c()`（它读 `ui/palette.py`）。
  软件只有 **2 套主题**：`ttk-light` / `ttk-dark`，用 `styles.set_theme(name)` 或
  `palette.set_palette(name)` 切换。另外 9 套现代风格在 `ui/designs.py`，
  **已不再注册进 `palette.THEMES`**，只作为 `palette.SHOWCASE` 供
  `ui_showcase.py` 预览工具用，**从不出现在设置下拉里**。
- ⚠️ **明暗判定只有一个入口**：`ui.palette.is_dark(pal=None)`（把 `window` 背景亮度与 140 比较）。
  **绝对不要写 `current_name() == 'dark'` 或 `'light' in get_theme()`** ——
  真实键名是 `ttk-light`/`ttk-dark`，这类判断**恒为假**，会导致深色下的白字标题栏。
  离屏自检：`desktop/ui/_smoke_titlebar.py`。

### Kotlin Android（`app/src/main/java/com/phonehub/`）

- **包名**：`com.phonehub`（子包 `livemap`、`toolbox`）。
- **命名**：类 `PascalCase`，方法/属性 `camelCase`，常量 `SCREAMING_SNAKE_CASE`。
- **架构**：单例用 `companion object`（如 `ConnectionManager.INSTANCE`）。UI 用 `AppCompatActivity`。
  **没有 ViewModel 层** —— 状态活在 companion object + `StateFlow` 里。
- **状态**：Kotlin `StateFlow` / `MutableStateFlow`。异步用 `CoroutineScope` + `launch`/`async`。
- **协程**：大量 `suspend` 函数与协程构造器。
- **网络**：Ktor client（`io.ktor`），JSON 走 `kotlinx-serialization`，引擎 OkHttp。
- **相机/媒体**：CameraX（`camera-core`/`camera-view`/`camera-camera2`）；录屏用 MediaProjection。
- **异常**：`try/catch` + 最少日志，错误用 `Log.e()`。遗留代码有空的 catch 块，**不要新增**。
- **字符串**：UI 文案用中文。
- ⚠️ **`viewBinding`/`dataBinding`/`buildConfig` 全关**，界面一律手工 `findViewById`。
- ⚠️ **2026-10-28 已做代码分块**：原来的三个巨型类拆成 29 个域文件 + 抽出 `core/` 纯逻辑层
  （现在 `mainactivity.kt` **1982**、`connectionmanager.kt` **671**、`phonemirrorservice.kt` **1009** 行）。
  拆开后的函数是**同包顶层扩展函数** `internal fun MainActivity.xxx()` / `ConnectionManager.xxx()`，
  状态字段仍留在原类里。**改功能先按 `cm_*` / `ui_*` / `mirror_*` 域名找文件**，
  不要再按「大文件」的旧印象去 `mainactivity.kt` 里翻。
  拆分类工具的用法与六类必踩编译错误见 `tools/ktsplit/README.md`。
- ⭐ **`com.phonehub.core` 是唯一允许被纯 JVM 单测直接使用的层**，硬规则：
  **core 下不许 import `android.*` / `androidx.*`**（`CorePurityTest` 守着，改坏会红）。
  往 core 加东西的判据：这段逻辑是否**只依赖纯 Kotlin/Java 类型**？
  · 纯数据（无 `Uri`/`Notification`/`View`/`Bitmap`）→ 放 `core/model`
  · 纯策略/算术（ABR、坐标换算、格式化、检索、编解码）→ 放 `core/<域>`
  · 需要 `Uri`/`File`/`CompletableDeferred` 的传输内部状态 → 留在 `com.phonehub`
    （例：`transferinternals.kt`），别硬塞进 core。
  ⚠️ 新增读源码的测试时，必须把被读的目录加进 `build.gradle.kts` 的
  `tasks.withType<Test> { inputs.files(...) }`（core 目录已加），否则 Gradle 会报
  UP-TO-DATE 让测试根本不跑。

---

## 架构说明

### 通信协议

手机通过 HTTP（Flask 服务）连电脑。通道是带显式优先级的 enum ——
`ChannelType(val priority: Int) { NONE(0), ADB(30), WIFI(20), PAW(10) }`（`connectionmanager.kt`）：

1. **ADB**（优先级 30）—— 最高，用 `adb forward` 转发端口
2. **WiFi**（优先级 20）—— 局域网直连
3. **PAW**（优先级 10）—— Cloudflare 隧道，远程访问；**配置键是 `paw`，不是 `tunnel`**
4. **NONE**（断开）

连接沿此列表降级：ADB 失败 → WiFi → PAW。

**没有 WebSocket / 服务端推送** —— 手机端轮询 `/api/poll` 取指令。

主要 API：`/api/poll`、`/api/status`、`/api/cmd`、文件上传/下载（含分块
`/api/upload_chunk/<file_id>/<part_num>`、`/api/download_chunk/...`）、剪贴板同步、远程命令、
截屏流（`/api/frame`、`/api/camera_frame`、`/api/phone_frame`）、PC 文件操作
（`/api/pc_drives`、`/api/pc_files`、`/api/pc_file_download|info|delete|rename|copy`）。

**方向不对称（重要）**：电脑端可下发约 **65** 条 action，手机端只能主动发约 **8** 条
（`camera_stop`、`open_keyboard`、`screen_click`、`pc_audio_listen`、`get_volume`、
`app_uninstall_result`、`app_apk_result` 等）。加功能时留意这个落差。

### 关键 Python 文件

| 文件 | 用途 |
|------|------|
| `main.py` | 入口、系统托盘、QApplication |
| `toolpaths.py` | **外置工具路径的唯一入口**：解析工程内 `adb/`、`ffmpeg/`、`python/` 的绝对路径（`ADB`/`FFMPEG`/`PYTHON`/`pythonw()`/`adb_argv()`/`ffmpeg_argv()`）。**新增调用一律从这里取，别写裸 `'adb'`/`'ffmpeg'`** |
| `python_requirements.txt` | 工程内置 Python 运行时（`desktop/python/`，不入库）的说明与重建清单 |
| `_scan_deps.py` | 依赖扫描：列出运行期真正加载的第三方包（重建内置运行时用） |
| `main_window.py` | `MainWindow(PhoneHubWindow)` —— 导航、**13 个页面**、状态栏、电源倒计时弹窗 |
| `connection_manager.py` | Flask 服务器（58627）、通道管理、文件/剪贴板/截屏操作、`log()` |
| `styles.py` | `set_theme()`/`get_theme()`、颜色常量 `_c()`、Windows 深色标题栏 |
| `ui/palette.py` | 主题注册表（**2 套**）+ `is_dark()` —— **唯一的明暗判定入口**。另暴露 `SHOWCASE`/`SHOWCASE_LABELS`/`SHOWCASE_ORDER` 供预览工具 |
| `ui/designs.py` | 9 套现代风格的配色数据 —— **仅供预览**，不在 `THEMES` 里 |
| `ui_showcase.py` | 独立工具：9 套现代风格并排预览（非产品功能） |
| `theme_demo.py` | 独立工具：ttk 浅色 vs 深色并排 |
| `ui/compat.py` | 原生 Qt 版控件，以 qfluentwidgets 的名字导出 |
| `ui/window_shell.py` | `PhoneHubWindow` —— 替代 qfluentwidgets 的 `FluentWindow`，用原生标题栏 |
| `control_panel.py` | Qt 三栏控制面板（单例）：快捷操作 / 正在播放 + 通知 / 应用启动器 |
| `media_panel.py` | 音频模式面板：手机报告「仅音频」时显示在投屏窗口**内部**，不能独立打开 |
| `transfer_toast.py` | 文件传输角落提示窗（接收→右下，发送→左下），主窗口在托盘时也可见 |
| `web_pcscreen.py` | 独立 web app：把电脑画面推给手机浏览器（1845） |
| `livemap/` · `audio_web_player/` | 独立 web app：实时路线图（5678）、电脑声音播放器（4598/4599） |
| `pages/screen_mirror.py` | 投屏与反向控制页：5423 服务控制台（启停/打开「手机屏幕」窗口/轮询 `/status`/录制）+ 手机遥控 + 电脑画面推流 |
| `mirror_server.py` | **照搬自 `cs_apps/Screen_mirroring/pc/server.py`**：监听 5423，收帧/音频、录制 mp4+mp3、反控命令下行。桌面端用 `start_server_thread()`/`stop_server()` 启停 |
| `live_window.py` | **照搬自参考工程**：tkinter「手机屏幕」窗口（画面/声音/录制/两点滑动/方向键校准），由上面那个服务拉起 |
| `pages/*.py` | **13 个导航页** + 两个非导航模块 `remote_control.py`、`receive_popup.py` |

### Android 关键文件

| 文件 | 用途 |
|---|---|
| `mainactivity.kt`（**1982 行**） | 主界面 + 生命周期 + `getPageView(index)` 页面工厂（页面实现已拆到 `ui_*.kt`） |
| `connectionmanager.kt`（**671 行**） | 全部状态流与字段 + `init` + 内核函数（通道实现在 `cm_channels.kt`） |
| `phonemirrorservice.kt`（**1009 行**） | 投屏 Service 骨架 + companion（93 个常量/状态流；链路在 `mirror_*.kt`） |
| `cm_actions.kt`（705 行） | 41 个 PC action 处理函数 + `PC_ACTIONS` 注册表（**加电脑端指令改这里**） |
| `cm_dispatch.kt` | 分发器 `dispatchPcAction()`（只在改「分发机制本身」时才动它） |
| `cm_*.kt`（**9 个**） | ConnectionManager 分域：actions / channels / dispatch / files / device / clipboard / pcmedia / pcftp / net |
| `core/`（10 个文件 406 行） | ★ **零 Android 依赖**的纯逻辑层：`model/` + `AbrPolicy` / `CoordinateMapper` / `FileSize` / `ClipboardSearch` |
| `ui_*.kt`（14 个） | MainActivity 分页：外壳 / 首页 / 文件 / 遥控 / 剪贴板 / 地图 / 投屏 / 相机 / 通知 / 设置 / 权限 / 截图 / 背景 / 杂项 |
| `mirror_*.kt`（6 个） | 投屏链路：采集 / 编码 / 上传 / 音频 / ABR / 反控 |
| `h264encoder.kt` | H.264 硬编码（VirtualDisplay → MediaCodec） |
| `screencaptureservice.kt` | 截图用 MediaProjection，引用计数式共享 |
| `phonehubaccessibilityservice.kt` | `performTap`/`performSwipe` 反向控制 |
| `PhoneHubIME.kt` | 输入法，`commitText` 通用文本注入 |
| `notificationlistener.kt` | 通知转发 + 黑名单 + 历史 |
| `sharednotificationhelper.kt` | **所有前台服务共用的通知 ID 1001** |
| `livemap/` | GPS 轨迹：`TrackService`、`TrackDb`、`TrackViewActivity`、`SyncApi` |
| `toolbox/` | **`.ptim` 插件宿主**：`ToolboxCore`（模型+34 条权限白名单）、`ToolboxBridge`（`window.DyuzNative` JS Bridge）、`ToolboxRunner`（WebView 运行器）、`ToolboxInstaller`、`ToolboxDb`、`ToolboxPage`、`ToolboxMessageBus`、`ToolboxRuntime` |

---

## 投屏模块（Screen Mirroring）

**整段照搬自 `cs_apps/Screen_mirroring/`**：除了"嵌进两端界面"，**端口与协议一律不变**。
手机端引擎 = `app/src/main/java/com/phonehub/phonemirrorservice.kt`（≈参考工程 `MirrorService.kt`）；
PC 端 = `desktop/mirror_server.py` + `desktop/live_window.py`（≈参考工程 `pc/server.py`、`pc/live_window.py`）。

### 🔴 现状：投屏只走 scrcpy（2026-10-23 用户拍板）

自研投屏链路（JPEG 瓦片 / H.264 硬编 → ffmpeg 解码 → `/stream`）**已停用**：

- **电脑端画面 = 直接跑 scrcpy**（命令行见下面的「scrcpy 子窗口模式」一节）；
  控制条（「竖条」）是 `live_window.py` 自己，贴左侧、`SetWindowPos` 原生对齐、5ms 跟随。
- **手机端**只剩「授予权限」「连接」两个按钮，`getMirrorMode()` **恒为仅音频**，只上传内录 PCM。
- `mirror_server.py` 的 **`SCRCPY_ONLY = True`** 让 `/upload`、`/frame.jpg` 直接返回 204；
  音频（`/audio*`）与录制（`/record*`）**不受影响**。改 `False` 即可整条回滚。
- 手机端开关 `mirror_prefs` 的 `capture_video`（默认 **false**）控制是否走自研采集；
  置 true 时完整的 VirtualDisplay → H.264/JPEG → `/upload` 链路**仍然存在且可用**，
  由 PC 的 `mirror_set_video on=1` 触发。
- ⚠️ 被隐藏的手机端控件 id **一个都不能删**（`public.xml` 固定 ID 表 + `findViewById` 都在用）。

**取舍点**：scrcpy **强依赖 adb**，adb 一断就完全无法投屏，此时自研链路是唯一退路。
所以别急着删掉那条"死"链路 —— 它实质上是**故障降级通道**。

### 🔴 scrcpy 子窗口模式 + 三档清晰度（2026-10-28，动这块前必读）

`live_window.py` 的 `SCRCPY_CHILD_MODE = True`：scrcpy 的窗口被 `SetParent` 到
`scrcpy_host`（画布容器）里，成为**子窗口**。于是「窗口移动 / 缩放时画面跟着变」
是 Windows 的子窗口语义**天生**给的，不再靠定时器追几何。

- ⛔ **别再恢复"顶层窗口 + 双向几何跟随"那一套**（`_decide_sync_src` /
  `_scrcpy_selfresized` / `_user_resized` / owner 补挂 / 画布重排 / 屏幕夹取）。
  那套在 10-24、10-25、10-26 被反复报"窗口不跟手"，2026-10-28 已整体让位给子窗口模式
  （代码保留在老分支里，`SCRCPY_CHILD_MODE=False` 可一键回退）。
- ✅ **10-22 那条"SetParent → 纯黑"的结论已被推翻**：当时只 SetParent、没把样式改成
  `WS_CHILD`。正确姿势 = `style & ~WS_POPUP & ~WS_CAPTION | WS_CHILD` → `SetParent`
  → `SWP_FRAMECHANGED`。三个 render driver（direct3d/opengl/software）都实测出画。
- ⛔ **子窗口尺寸必须锁成"视频比例"**（`_scrcpy_child_fit`），不能铺满容器：
  scrcpy 3.3.3 被**外部** SetWindowPos 改尺寸后，会拿旧内容矩形画新窗口 → 画面**拉伸**
  （顶层窗口也一样：300x600 时画面 267x587 正确，改成 480x600 变 400x587）。
  只要窗口比例 == 视频比例，就退化成等比缩放，看不出变形；黑边交给容器黑底。
- 因此"放大窗口"走**重建进程**：容器明显变大（>12%）/变小（>30%）且稳定 0.9s →
  `_maybe_restart_scrcpy_for_size()` 静默重启（复用清晰度热重启的收尾链 + 5s 看门狗），
  新进程用 `--window-width/height` = 新尺寸建窗。
- 子窗口的 HWND **不再是顶层窗口** → `FindWindowW` 找不到它。`_lookup_scrcpy_hwnd()`
  对"已收养的 HWND"直接走缓存分支，⛔ 别把那段判断删掉，否则每秒都会"看不见自己的窗口"。

**三档命令行**（`SCRCPY_CLARITY_TIERS`，key = `sd`/`hd`/`native`，默认 `hd`）：

| key | 标签 | 参数 |
|---|---|---|
| `sd` | 标清 1080p | `-m 1080 -b 4M` |
| `hd` | 高清 1920p | `-m 1920 -b 8M` |
| `native` | 原生 2340p | `-m 2340 -b 8M --video-encoder=c2.android.avc.encoder` |

公共部分（用户 2026-10-28 给定）：`--video-codec=h264 --stay-awake -K --no-clipboard-autosync`；
代码再补 `-s <serial> --no-audio --max-fps=60 --window-borderless --window-title=… --window-width/height`。

- **原生档必须用软件编码器**：本机厂商硬编码 `OMX.hisi.video.encoder.avc` 长边上限 1920，
  `-m 2340` 用它会编码失败；`c2.android.avc.encoder`（软件）实测出 1080×2336。
- **`-K` = `--keyboard=uhid`**：Android 会认为接了物理键盘，个别 ROM 上手机软键盘不再自动弹。
  真遇到就设环境变量 `PHONEHUB_SCRCPY_KEYBOARD=disabled`（或 `sdk`），**不用改代码**。
- 环境变量 `PHONEHUB_SCRCPY_CLARITY` 可强制档位（值 sd/hd/native，也认 low/medium/high）。
- 老 prefs 的 low/medium/high 会自动迁移（low/medium→sd、high→hd）。

**验证**：`desktop/_smoke_scrcpy_tiers.py`（离屏，验命令行，秒出）与
`desktop/_smoke_scrcpy_geom.py`（真机，验收养/居中/拖动/缩放/抓屏），都能单独复跑。

### 端口与进程模型

- 手机→电脑投屏走 **5423**（`PHONEHUB_MIRROR_PORT` 可覆盖），由 `mirror_server.py` 在桌面 app 进程内
  以线程方式启停（`start_server_thread()` / `stop_server()` / `open_live_window()`）。
  ⚠️ **`main.py` 不会自动拉起 5423** —— 由投屏页 `_ensure_service()` 按需启动。
  （`pages/screen_mirror.py` 里有句注释说"开机时 main.py 会自动拉起 5423"，**那是过期的**，别信。）
- 桌面 app 自有的手机连接通道仍是 **58627**；另有 `web_pcscreen.py` 的 1845。
  **投屏不再经过 58627** 的帧/音频接口。
- **5423 已加 Bearer 鉴权**（原来零鉴权），token 与主服务同源，读 `desktop/settings.json`
  的 `secret_token`（读盘失败回退默认值）。
- `live_window.py` 是独立 tkinter 进程（"手机屏幕"窗口）：画面 `/stream`、声音 `/audio_stream`、
  录制开关、两点滑动、方向键校准都在它里面；服务开始录制时会自动拉起，投屏页也能手动打开。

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

**H.264 路径头**（手机端 `uploadFrame()` 带，服务端 `/upload` 据此分流）：
`Content-Type: application/x-ph-h264`、`X-H264: 1`、`X-Key: 0|1`（是否关键帧）、
`X-Frame-W` / `X-Frame-H`（**编码器实际输出尺寸，已按 4 对齐**，如 540×**1168** 而非采集的 540×1170）。

### 两端界面挂载点

- **手机**：`res/layout/page_screen_mirror.xml`（MainActivity 页面 index 8）= 参考工程 MainActivity 的控件
  （清晰度/音质/模式下拉、开始/停止投屏、无障碍设置/清除授权、状态、FPS）；
  状态与帧率通过 `PhoneHubMirrorService.resultFlow` / `fpsFlow` 回传（取代参考工程的 LocalBroadcastManager）。
  ⚠️ 手机端**无手填 IP/端口**（2026-10-06 删），地址一律由当前连接方式推导。
- **电脑**：`pages/screen_mirror.py` = 5423 服务控制台（打开「手机屏幕」窗口、控制面板、轮询 `/status`
  显示录制/帧率/连接态、录制开关），并保留手机遥控（音量/静音/锁屏/返回/主屏/最近/通知栏/控制中心/截图）
  与「推流电脑画面到手机」。原先那套 PyQt 投屏窗口（`MirrorWindow`/`MirrorCanvas`）**已删除**。

### 录制输出

- 目录：`desktop/output/`（`mirror_server.OUTPUT_DIR`，跟着脚本目录走）。
- 产物：`mirror_YYYYMMDD_HHMMSS.mp4`（定 60fps 节拍器铺帧 + 内录音轨）、`audio_*.pcm/wav/mp3`。
- 默认**不录制**：手机只管推流，录不录由 PC 的 `/record/start|stop`（窗口按钮或投屏页按钮）决定。

### 🔴 H.264 硬编码路径（自研链路，当前默认不走）

**链路**：手机 `VirtualDisplay` → `MediaCodec` input Surface → H.264 裸流（多帧合并成一批 POST）
→ PC 常驻 ffmpeg 子进程解码成 MJPEG → `_live_jpeg` → `/stream` → 「手机屏幕」窗口。

**手机端**：`app/src/main/java/com/phonehub/h264encoder.kt`。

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

**三项流畅度优化**（`phonemirrorservice.kt` / `mirror_server.py`）：

| 优化 | 入口 |
|---|---|
| 自适应码率 ABR | `measureRtt()` + `maybeAdaptBitrate()`；RTT<25ms 好 / >45ms 差；降 ×0.8 立即、升 ×1.1 需连续 12 次好样本 |
| 省带宽档「抗抖动 · 720x1560」| `isEcoTier()` / `setEcoTier()`，`mirror_eco_tier`，默认**关**；码率硬压 `ECO_MAX_BPS=800_000` |
| 抗抖动（服务端）| `/stream` 用 **`_live_jpeg` 覆盖模型**，**不要**做队列+节拍器（实测会延迟 3-4 秒） |

**⚠️ 遗留未解决**：`/stream` 只到 **28fps**（目标 60）。已排除 9 个因素，
但真实 `mirror_server.stream` 比结构完全相同的复刻版慢一半（23~28 vs 54.5）。
动这块前先读 `PITFALLS.md` §T3/T4 与 `.workbuddy/memory/2026-10-18.md` §六。

### 🔴 自研链路性能基线与调优（2026-10-28 实测，动投屏前必读）

**当前基线**（荣耀 9X / 麒麟 810 / 同一套自动压测，详见 `docs/投屏性能调优报告.md`）：

| 档位 | 分辨率 / 码率 | 滚动（活跃 fps） | 60fps 视频 | 切应用过渡 |
|---|---|---|---|---|
| 省流量 eco | 540×1168 @ **3 Mbps 固定** | 55.4 | 51.2 | ~20（平台限制） |
| 原生 native | **884×1920** @ 5.66 Mbps | 50.4 | — | — |

⚠️ **测帧率必须分两个口径**：`平均 fps` 含静止画面，而 **MediaProjection 在画面不变时
根本不产帧**（静止页 live.fps ≈ 1~2），所以切静态页面时平均值必然低，**那不是掉帧**。
判断流畅度看「活跃时段 fps」（只统计有帧到达的区间）。`tools/mirror/suite.py` 两个都打印。

**压测工具**：`tools/mirror/`（README 写了完整流程与 4 个坑）。最小用法：

```bash
python tools/mirror/rig_pc.py      # PC 端测试台（5423+58627，关掉电脑画面推流/音频回环）
python tools/mirror/suite.py eco    # 自动：连接→授权→起服务→三场景测速

# 最大熵压力测试（不需要手机）：每 8×8 像素一个随机色块、每帧重新随机 → 最坏画面
python tools/mirror/sim_phone.py --tier eco --seconds 60
```

**最大熵基线**（2026-10-28，60 秒，显示端画布 420×517）：eco 540×1168@3M → `/stream` 端到端
**52.5 fps**；hd 888×1920@8M → **54.0**；native 1080×2336@8M → **54.0**（优化前分别是 52.2 / 25.9 / 27.6）。
优化手段：**显示端上报画布尺寸**（`POST /live_target`），解码端先 `-vf scale` 缩到该尺寸再编 MJPEG
（见 `_eff_live_size`）。瓶颈原本在「解码→MJPEG 重编码」的像素量上，缩下来解放 4~8 倍算力；
⛔ 别改成"缩得越多越好"：缩小会引入混叠，噪声内容下 JPEG 反而变大，所以只在
**像素收益 ≥6 倍**时才缩（eco 5.1× 不缩，hd 7.8× / native 11.6× 缩）。
这是**自研回退链**的优化；日常 scrcpy 走硬件渲染，不经 MJPEG。

**关键常量**（`phonemirrorservice.kt`）：
`ECO_TARGET_W=540`、`ECO_MAX_BPS=3_000_000`、`ABR_ECO_MIN_BPS=3_000_000`（=上限 ⇒ 省流量档固定码率）、
`SEND_QUEUE_CAP=60`、`BATCH_MAX_BYTES=48*1024`、`BATCH_MAX_COUNT=12`。
⛔ 别再把省流量档压回 800kbps：720×1560@800k = **0.012 bit/像素/帧**，必然每帧花屏。

**设备硬限制**（换机前别浪费时间）：
- **编码器长边 ≤ 1920**：1080×2340 / 918×1988 configure 一律失败，所以"原生档"实际是 884×1920（82%）。
  `H264Encoder.candidateSpecs()` 里已有「长边 1920」候选，别删。
- **应用切换过渡只能到 ~20fps**：合成发生在**面板分辨率**（1080×2340），与采集尺寸无关。
  实测降采集尺寸（540→480→360）、加大发送队列（8→24→60）、提线程优先级、固定码率**全部无效**。
  这是麒麟 810 + 该 ROM 的上限，应用层无解。

**两个新踩的坑**：
1. ⚠️ **Gradle 增量缓存会卡死**：源码改了，`:app:compileDebugKotlin` 仍报 `UP-TO-DATE`，
   真机跑的旧常量（日志一直 800kbps）。修法：`--rerun-tasks` 强制重编，
   然后**核对真机日志里的实际参数**（`H.264 硬编码启动 540x1168 @60fps 3000kbps`）。
2. ⚠️ **华为 ROM 拦 manifest 广播**：`am broadcast -n 包/接收者` 收不到（连自带 `BootReceiver` 都收不到），
   所以 `DebugTriggerReceiver`（debug 包专用测试钩子）在这台机器上没用。
   自动化只能走「盲点坐标 + `dumpsys activity` 判断授权框」；用不了 `uiautomator dump`
   （界面动画常驻 → 拿不到 idle，dump 出来是旧文件）。

### ⚠️ 「手机屏幕」窗口的显示性能（live_window.py）

- `tick()`（QTimer **8ms**）**在 UI 线程里同步跑 `render()`**，Qt 不会排队过期帧。
  **禁止给 `tick()` 加"跳过一帧"式的背压丢帧** —— 2026-10-10 加过一次，
  实测最高 30~40fps 掉到 ≤10fps，已删除并在代码里留注释。
  要提速只能让 `render()` 本身更快（`draft()` 降采样 + 缩小用 BOX、放大用 BILINEAR、尺寸差 <3% 不缩），
  **不能主动丢帧**。
- 唯一允许的"不渲染"是**窗口最小化 / 显式隐藏**时（只推进 `last_seq`，恢复可见自动补最新帧）。
  判断必须用 `self.window().isMinimized()` + `self.isVisible()`；中央控件自己的 `isVisible()`
  在最小化时仍为 True，用错等于没生效。
- `_pil_to_pixmap` 的 `tobytes("raw","RGB", width*3)` **必须显式传 stride**：
  默认按 4 字节行对齐补零，宽非 4 的倍数（draft 1/2 后的奇数宽）会整幅逐行错位。
- `run()` 里调 `winmm.timeBeginPeriod(1)`：Windows coarse timer ~15.6ms 粒度会把 20ms 轮询合并成
  ~31ms，把显示帧率钉死在 30fps 以下。
  ⚠️ **`mirror_server.py` 也必须调**（`_raise_timer_resolution()`）——
  **两处是两个独立进程，各调一次**。服务端漏调会让 `/stream` 的 `sleep(1/60)` 被量化成 31.2ms，
  帧率钉死在 32fps 以下（这就是"帧率比一开始还低"的真因）。
- **tick 周期本身就是显示帧率上限**：`render_ms` 明显小于它时实测 fps 却卡在 30 上下，
  说明是定时器粒度而不是渲染慢 —— 先确认 `timeBeginPeriod(1)` 生效，别去动渲染逻辑。
- 状态栏「渲染xxms」就是 `render_ms`（滑动平均）：>15ms 说明卡在 PC 显示端；
  fps 低但 render_ms 小 → 查网络/手机端产帧。

### 调试开关（手机端，都在 `mirror_prefs`）

- `show_debug_info`（默认 **false**）：投屏页那行采集/送达帧率、编解码耗时、瓦片统计。
  设置页 `zWMirrorDebug` 控制。
- `use_h264`（默认 **true**）：H.264 硬编码总开关，个别机型编码器异常时可关。设置页 `zWMirrorH264`。
- `mirror_eco_tier`（默认 **false**）：省带宽档。设置页 `zWMirrorEco`。
- `capture_video`（默认 **false**）：**false = scrcpy（只上传音频）；true = 自研采集链路**。

### ⛔ Miracast 接收：官方 API 第三方用不了（2026-10-18 已完整验证）

`Windows.Media.Miracast.MiracastReceiver` 可激活、可 `CreateSession(null)`，
但 **`Start()` 对第三方进程恒拒绝** —— 被 `rescap:Capability`（`teamEditionExperience` /
`inputForegroundObservation`）按 **PackageSid** 硬锁，全机只有系统 `Microsoft.PPIProjection` 持有授权。
管理员权限 / 开发模式 / 自签 MSIX / 先跑系统 Receiver 初始化 **全部无效**。
细节 `PITFALLS.md` §U。`desktop/cast_receive.py` 是借系统接收端 + `mss` 抓屏的兜底实现
（`PrintWindow` 抓不到 UWP，系统窗口必须露着）。

⚠️ `pages/screen_mirror.py` 里还残留一组 `_toggle_cast_receive`/`_stop_cast_receive`/`_poll_cast_status`
**死代码**（`return` 开头的不可达函数体），却引用了**已被删除的** `self.btn_cast_receive` ——
一旦重新启用会 `AttributeError`。要么彻底删干净，要么修好。

---

## 工具箱（Toolbox / `.ptim` 插件系统）

**需求文档：`news.md`（567 行）** —— 动这块之前先读它。

- `.ptim` = ZIP 改后缀，根目录放 `manifest.json`；`id` 规则 `P.{自定义}.model`。
- 宿主版本常量 `TOOLBOX_HOST_VERSION = "2.0"`，与 `build.gradle.kts` 的 `versionName` 保持一致
  （`minHostVersion` 校验用）。**改 versionName 时记得同步这个常量。**
- **34 条权限白名单**在 `ToolboxCore.kt`；白名单外的权限在**校验阶段直接拒绝**。
- JS Bridge 全局对象是 `window.DyuzNative`，Promise 风格；未授权能力调用会弹窗提示。
- 页面隐藏时，未列入 `keepRun` 的能力自动停止。
- **应用间通信**：`ToolboxMessageBus` 是进程内总线。同一时刻只有一个应用在运行
  （`ToolboxRunner` 一次只跑一个），目标没运行时**排队补投**（`MAX_PENDING = 50`）。
  真正的常驻后台接收需要给每个应用各起常驻 WebView，成本不划算，故按排队做。
- 日志只写 `filesDir/logs/`，保留 2 天，**只支持查看，不导出不上传**；adb 可取。
- **铁律**：改权限要同步提升 `PERM_REQUEST_VERSION`（当前 `= 2`），否则升级安装保留数据的老用户
  申请不到新权限。加一条新权限 → 常量 +1 → 用户需重装宿主。
- ⛔ 顶部栏/底部栏是宿主固定内容，**工具箱不往里放任何东西**，所有控件在内容区用浮动按钮。
- `news.md` 明确"不做"：iOS、在线下载 `.ptim`/应用市场/远程更新、**应用签名校验**、
  埋点统计、多语言、暗色模式、蓝牙/NFC/震动。
  ⚠️ 注意：插件可申请 `BIND_ACCESSIBILITY_SERVICE` + `MANAGE_EXTERNAL_STORAGE` 等敏感能力，
  在开放给第三方前"不做签名校验"会变成真风险。

---

## 常见坑

1. **用自带工具链。** 一律引用 `jdk17/`、`android-sdk/`、`gradle-dist/` 的直接路径 ——
   不要依赖系统装的 JDK/SDK。
2. **`desktop/requirements.txt` 的版本钉死是刻意的，别升级。** 顶部列了 5 条硬约束
   （werkzeug `==2.2.3`、winsdk `==1.0.0b10`、opencv `4.11.0.86` 配 numpy `1.24.4`、
   PyPI 发行名是 `PyQt-Fluent-Widgets` 而非 `qfluentwidgets`、PyQtWebEngine 不能漏）。
   升任何一个都会装不上或跑不起来。**不要引入 PySide6 import** —— GUI 是 PyQt5。
3. **端口**：桌面 app 自有的手机通道是 **58627**（`connection_manager.py`，硬编码）；
   **手机→电脑投屏是 5423**（`mirror_server.py`，端口与协议照搬 `cs_apps/Screen_mirroring`，
   可用 `PHONEHUB_MIRROR_PORT` 覆盖）；另有 `web_pcscreen.py` 的 1845（电脑→浏览器）、
   `livemap/` 的 5678（路线图网页）、`audio_web_player/` 的 4598/4599（电脑声音网页）。
   互不相干，**别把投屏流量接到 58627 上**。
4. **Secret token** 在 `connection_manager.py`（默认 `"541881452418845"`），
   存在 `desktop/settings.json` 时以文件为准。**两端必须一致**。
   ⚠️ 另有硬编码副本：`pages/remote_control.py` 的 HTTP 回退路径里也写死了同一个 token。
5. **版本控制**：git 仓库，远端 `https://github.com/duyuzhendyz/PhoneHub.git`，分支 `master`。
   HTTPS push 需要 GitHub PAT（本地缓存的凭据会过期）。
6. **PyQt5 有两处**：`F:/Program Files/python38/`（调试用，依赖最全）和工程内
   `desktop/python/`（保底，随工程走）。代码写好后**两边都测**。
   `desktop/python/python.exe desktop/toolpaths.py` 可确认解析到了哪一份。
7. **裸 `python` 解析到哪个解释器，取决于你在谁的 shell 里**：
   - **用户自己的 cmd/PowerShell**：裸 `python` **就是**那个 3.8（注册在
     `HKLM\SOFTWARE\Python\PythonCore\3.8\InstallPath`）。`python desktop\main.py` 直接可用 ——
     写给用户的说明就这么写，别堆绝对路径。
   - **agent 沙箱**：托管运行时被前置到 `PATH`，裸 `python` 会落到一个没装 PyQt5 的 3.13，
     GUI 自检会以 `ModuleNotFoundError: No module named 'PyQt5'` 死掉。
     **自己跑脚本时一律用绝对路径。**
8. **agent 沙箱的另一个坑**：沙箱会限制**工作区内**的可执行文件写工作区**外**的路径。
   表现是 `desktop/ffmpeg/bin/ffmpeg.exe` 写 `%TEMP%` 报 `Permission denied`、
   `desktop/python/python.exe` 写 `C:\Users\...\PhoneHub\` 报 `Permission denied`，
   而**同一份文件复制到工作区外就一切正常**。这不是程序缺陷 —— **别为此改代码**。
   验证时把输出目录指到工程内即可。
9. **内嵌 web 视图面向 Chromium 83** —— 避免 `inset:0`（87+）和 `flex gap`（84+）。
10. ⛔ **QtWebEngine 默认完全不自动加载**（2026-10-10 用户拍板）。部分机器上 Chromium 初始化会
    **原生崩溃整个进程**（`0xC0000005`，try/except 拦不住）；实测另一台电脑：启动后约 3 秒闪退、
    日志停在「开始预热内嵌浏览器…」，且带 `--no-sandbox` 保守标志仍崩。因此现在**两条自动路径都关死**：
    - `main.py` 不再调度预热（除非设 `PHONEHUB_MAP_WARMUP=1`）；
    - `location_map.showEvent` 进页面不再自动创建视图（除非设 `PHONEHUB_MAP_EMBED=1`），
      页面上是手动按钮「加载内嵌地图」＋「在浏览器中打开」。
    想看地图一律走用户点击；**别再加任何"自动拉起 Chromium"的路径**。`main.py` 里保留了一套
    崩溃记账/降级状态机（`~/PhoneHub/data/map_warmup.marker` / `webengine_crashes.txt` /
    `webengine_warmed_up.txt`），只在手动开启时生效 —— 改这块前先读 `main.py` 的注释。
11. ⚠️ **`location_map.py` 没有刷新定时器**，但页面提示文案写着「自动刷新开启」——
    文案与实现不符，改这块时一并处理。
12. ⚠️ **设置页有 4 个"假开关"**：开机自动启动、自动同步剪贴板、历史记录上限、接收完成后打开文件夹 ——
    全部写进 JSON 但**全项目无人读取**；`pages/clipboard_sync.py` 自己硬编码了 `HISTORY_LIMIT = 500`。
    要么接通，要么从界面移除（留着假开关比没有更糟）。
13. ⚠️ **`control_panel.py` 连接了一个不存在的信号** `manager.cmd_result_received` ——
    连接写在 try/except 里所以静默失败，命令回执实际靠 `phone_status.cmd_result` 兜底。
14. ⚠️ **`pages/remote_control.py` 整页未注册进导航**（不在 `main_window.py` 的 `nav_items`，
    也没在 `_create_pages` 导入），所以那一页的功能**当前从界面进不去**。

---

## 受限沙箱里跑 Gradle（2026-10-23 实测，踩了一小时）

在"只允许写工作区"的沙箱里，**Gradle 连启动都起不来**，跟代码无关。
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

---

## 新增功能

### 新增桌面页面

1. 建 `desktop/pages/your_page.py` —— 一个 `QWidget` 子类，控件从 `ui.compat` 导入。
2. 在 `main_window.py` 里 import，在 `_create_pages()` 里实例化，
   再往 `nav_items` 加一条：`(page_instance, FIF.<ICON>, "中文标题")`
   （底部栏条目加 `NavigationItemPosition.BOTTOM`，如「设置」）。
   `addSubInterface()` 会接好侧栏按钮与 stacked widget。
3. 参照现有页面模式 —— `pages/dashboard.py`（数据驱动卡片）或 `pages/settings.py`（表单）。
4. ⚠️ 颜色**必须**来自 `_c()`，绝不硬编码十六进制，否则换主题就坏。
   任何依赖主题的东西（包括 `QWebEngineView` 里的内联 HTML）都必须在主题切换时重渲染
   （实现 `refresh_theme()`）。
5. ⚠️ **逻辑改动记得同步旧版副本**（见上文"两个版本"一节）。

### 新增 Android 功能

1. 在 `app/src/main/java/com/phonehub/` 加 Kotlin 源码。
2. 在 `app/src/main/AndroidManifest.xml` 注册 Activity/Service/Receiver。
3. 用 `run_gradlew.bat` 重新构建。
4. ⚠️ 若新增了**界面控件 id**，注意 `public.xml` 固定 ID 表的规则（见"构建"一节的警告）；
   若新增了**权限**，同步提升 `PERM_REQUEST_VERSION`（见工具箱一节）。
5. ⚠️ 页面是通过 `mainactivity.kt` 的 `getPageView(index)` **硬编码整数索引**挂载的，
   加页面要同时改 `getPageView`、`allFuncList`、`bottomBarFuncs` **三处硬编码列表**。

---

## 已知缺口（当前真实状态，不是愿望清单）

| # | 问题 | 证据 |
|---|---|---|
| 1 | `pages/remote_control.py` 整页未注册进导航 | 不在 `nav_items`，未在 `_create_pages` 导入 |
| 2 | 4 个设置开关写了没人读 | `pages/settings.py` 写入；`pages/clipboard_sync.py` 硬编码 `HISTORY_LIMIT = 500` |
| 3 | `control_panel.py` 连接的 `cmd_result_received` 信号不存在 | try/except 静默失败，靠 `phone_status.cmd_result` 兜底 |
| 4 | `screen_mirror.py` 的 Miracast 残留死代码引用已删除的 `btn_cast_receive` | 重新启用会 `AttributeError` |
| 5 | APK 安装的 WiFi 路径 `_install_wifi` 不可达 | `_install_apk` 不再分派给它 |
| 6 | 相机页 `_open_pc_cam_window` 从未连到按钮 | 只被内部 `_toggle_pc_camera` 调用 |
| 7 | 电脑声音推流、PC 点击/键盘注入、`adb_tcpip` 服务端已实现但无 UI 调用者 | `connection_manager.py` 相关方法全项目无调用 |
| 8 | 地图页无刷新定时器但文案称"自动刷新开启" | `pages/location_map.py` |
| 9 | `file_manager.py` 用固定 1500ms 盲等刷新；`_open_text_file` 在 UI 线程阻塞 `adb_pull` | 同类路径已移到线程，此处漏了 |
| 10 | Android 导航硬编码索引有空洞（5 重复 4、12 是占位、17 已删）；5 个页面布局从未被 inflate | `mainactivity.kt` 的 `getPageView(index)` |
| 11 | 方向不对称：PC 可下发约 65 条 action，手机只能主动发约 8 条 | 手机主动发起投屏/推文件/请求刷新均缺失 |
| 12 | `/stream` 帧率遗留问题（目标 60，实测 23~28）——由 scrcpy 绕过但未解决 | `PITFALLS.md` §T3/T4 |

---

## 文档与记忆

- `HISTORY.md` —— 按日期的改动记录
- `docs/重构报告-代码分块.md` —— 三个巨型类怎么拆的（扩展函数方案 + 六类编译错误）
- `docs/core分层报告.md` —— `core/` 纯逻辑层：判据、搬了什么、刻意没搬什么、守卫测试
- `tools/ktsplit/README.md` —— 拆分工具链（下次再遇到巨型文件直接复用）
- `news.md` —— 工具箱（`.ptim`）需求文档
- `.workbuddy/memory/` —— 每日工作日志 + `MEMORY.md` + `PITFALLS.md`（**动投屏/`public.xml` 前先读**）
- `README.md` —— 面向用户的功能与上手说明