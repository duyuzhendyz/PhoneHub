# PhoneHub — 手机-电脑互联管理套件

PhoneHub 是一套手机与电脑之间的互联管理工具，包含一个 Android 客户端和一个 Windows 桌面端。
通过 HTTP 协议实现双向通信，支持文件传输、剪贴板同步、投屏、远程控制、通知读取等多种功能。

---

## 项目组成

| 组件 | 目录 | 技术栈 |
|------|------|--------|
| **Android 客户端** | `app/` | Kotlin 1.9.23，AGP 8.5.2，compile/target SDK 36，min SDK 24，JDK 17 |
| **桌面客户端** | `desktop/` | Python 3.8+，PyQt5（原生 Qt 控件 + 自写主题层 `desktop/ui/`），Flask + waitress（端口 58627） |

项目自带完整工具链，无需额外安装环境：

- **JDK 17** — `jdk17/`
- **Android SDK** — `android-sdk/`
- **Gradle 8.9** — `gradle-dist/`

---

## 功能特性

### 桌面端页面（导航栏共 13 项）

| 页面 | 文件 | 说明 |
|------|------|------|
| 仪表盘 | `pages/dashboard.py` | 电脑 CPU/内存/磁盘/网速 + 手机状态总览 |
| 文件传输 | `pages/file_transfer.py` | 双向文件传输：进度/速度/剩余时间、暂停、断点、冲突处理 |
| 剪贴板同步 | `pages/clipboard_sync.py` | 跨设备剪贴板同步 + 历史记录 / 收藏 |
| 文字互传 | `pages/text_share.py` | 快速发送/接收文本，接收时弹角落提示窗 |
| 投屏与反向控制 | `pages/screen_mirror.py` | 5423 投屏服务控制台 + 手机遥控（音量/锁屏/返回/主屏/截图等）+ 电脑画面推流 |
| 共享摄像头 | `pages/camera.py` | 手机摄像头画面共享到电脑（也可反向开电脑摄像头给手机看） |
| 通知读取 | `pages/notifications.py` | 电脑端查看手机通知，支持快捷回复、逐动作按钮、黑名单 |
| 移动路线图 | `pages/location_map.py` | 基于 GPS 的手机移动轨迹（内嵌地图 5678） |
| 远程文件管理 | `pages/file_manager.py` | 浏览/上传/下载/删除/重命名/复制手机文件（HTTP 或 adb 双通道） |
| APK 安装 | `pages/apk_install.py` | 从电脑选 APK 推到手机并自动安装 |
| 应用管理 | `pages/app_manager.py` | 手机应用列表、卸载（含备份）、清除数据、导出 APK |
| 推送网页 | `pages/push_web.py` | 把链接推送到手机打开，带 URL 历史同步 |
| 设置 | `pages/settings.py` | 主题、连接端口/令牌、公网地址、投屏清晰度、接收目录、右键菜单 |

> `pages/` 下另有 `remote_control.py`（手机截图 + 功能键 + 文本发送）和 `receive_popup.py`（角落提示窗）
> 两个**非导航项**模块。⚠️ `remote_control.py` 目前**没有注册进 `main_window.py` 的导航列表**，
> 因此功能虽已实现却无法从界面进入 —— 详见下方「已知缺口」。
>
> 反方向的「电脑画面推流到手机/浏览器」是独立网页程序 `desktop/web_pcscreen.py`（端口 1845），
> 与「投屏与反向控制」页不是同一件事，别混。

### Android 端核心服务

| 组件 | 类型 | 说明 |
|------|------|------|
| `PhoneHubService` | 前台服务 `dataSync` | 保活 + 维持与电脑的持久连接（全 App 唯一带完整重启链的服务） |
| `ScreenCaptureService` | 前台服务 `mediaProjection` | **截图**（截屏取帧走它），引用计数式共享投影 |
| `PhoneHubMirrorService` | 前台服务 `mediaProjection` | **手机 → 电脑投屏**引擎，自带投影授权管理 |
| `PhoneHubAccessibilityService` | 无障碍服务 | 反向控制：`performTap` / `performSwipe` |
| `PhoneHubIME` | 输入法 | 电脑键盘打字的通用入口（无障碍 `SET_TEXT` 对微信 X5 自绘输入框无效，`commitText` 才是唯一通用路径） |
| `NotificationListener` | 通知监听 | 把手机通知转发到电脑 |
| `livemap.TrackService` | 前台服务 | GPS 轨迹记录（移动路线图），离线缓冲 + 重传 |
| `toolbox.ToolboxForegroundService` | 前台服务 | 供 `.ptim` 插件应用使用（见「工具箱」一节） |
| `RestartJobService` | JobService | AlarmManager 被限制时的备用重启通道 |
| `BootReceiver` | 广播接收器 | 开机自启 |
| `RestartServiceReceiver` | 广播接收器 | 进程被杀后自动重启 |
| `FileTransferReceiver` / `TextNotificationReceiver` / `MediaNotificationReceiver` | 广播接收器 | 文件分享、文本、媒体通知的接收入口 |

> 所有前台服务**共用同一个通知 ID（1001）**，所以用户只会看到一条常驻通知，
> 内容由 `sharednotificationhelper.kt` 把保活/投屏/轨迹三段文本合成。

### 工具箱（Toolbox）— 插件宿主

Android 端内置一套 **`.ptim` 插件系统**（`app/src/main/java/com/phonehub/toolbox/`，8 个文件）：

- **`.ptim`** = ZIP 改后缀，根目录放 `manifest.json`，内含 HTML/CSS/JS 应用。
- **宿主** = PhoneHub 自己；导入后**无需重新打包 APK** 即可获得新功能。
- 运行在 WebView 里，通过全局对象 `window.DyuzNative` 调用原生能力（Promise 风格）。
- **34 条权限白名单**（`ToolboxCore.kt`），写了白名单外的权限在**校验阶段即被拒绝**。
- 已实现约 23 项原生能力：`sensor.*`、`location`、`camera`、`microphone`、`notification`、
  `clipboard`、`file`、`network`、`toast`、`log`、`foregroundService`、`mediaProjection`、
  `overlay`、`notificationListener`、`accessibility`、`phoneState`、`callPhone`、
  `activityRecognition`、`installApk`、`deletePackages`、`bootCompleted`、
  `queryAllPackages`、`exactAlarm`、`wakeLock`。
- **应用间通信**：`DyuzNative.apps.send/onMessage`，首次弹窗授权后永久有效；
  目标应用未运行时**排队补投**（最多 50 条）。
- 完整需求文档见仓库根目录 **`news.md`**（567 行）。

⚠️ **本项目文档此前完全未提及这个包**，请以本节和 `news.md` 为准。

### 连接方式（按优先级）

`ChannelType(val priority: Int)` —— 连接按优先级从高到低尝试，失败自动降级：

1. **adb通道（ADB）** — 优先级 30，通过 `adb forward` 转发端口
   （界面上一律显示「adb通道」，不叫「USB 线」，因为也可能是无线 adb）
2. **WiFi 直连** — 优先级 20，局域网直接连接
3. **Cloudflare 隧道（PAW）** — 优先级 10，远程访问；配置键是 `paw`，不是 `tunnel`

---

## 快速开始

### 构建并运行 Android 客户端

```batch
:: 使用自带的 Gradle + JDK 构建（离线模式）
run_gradlew.bat

:: 或直接调用打包的 Gradle
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" assembleDebug --no-daemon --console=plain --offline
```

构建产物：`app\build\outputs\apk\debug\app-debug.apk`

APK 使用 `phonehub.keystore` 签名（密码 `phonehub123`）。**debug 与 release 都用它签名**
（2026-10-23 起），否则与手机里已装的包签名不一致，每次 install 都报
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能卸载重装、用户设置全丢。

> ⚠️ **必须在 `F:\PhoneHub` 下执行 gradle。** `C:\PhoneHub` 是指向 `F:\PhoneHub` 的目录联接
> （junction），从 C 盘跑会因增量缓存的根路径不匹配而报 `Task 'assembleDebug' not found`。
>
> ⚠️ **改了 `public.xml`（增删 id）必须 `clean assembleDebug`** —— 增量编译会缓存 R 类，
> 不 clean 会运行时 `NoSuchFieldError`。只做校验时不必 clean，跑单元测试即可。

### 运行测试（Android 端）

```batch
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" :app:testDebugUnitTest --offline -Pkotlin.compiler.execution.strategy=in-process
:: 报告：app\build\reports\tests\testDebugUnitTest\index.html
```

**16 个纯 JVM 用例**（JUnit 4.13.2 + Robolectric 4.16，无需模拟器，约 2 分钟）：

| 测试文件 | 用例数 | 覆盖内容 |
|---|---|---|
| `PublicXmlTest.kt` | 8 | `public.xml` 固定 ID 表自检 |
| `ThemeColorTest.kt` | 5 | 深色主题关键取值 |
| `SmokeTest.kt` | 2 | 冒烟 |
| `MirrorFullscreenLayoutTest.kt` | 1 | 投屏全屏**进出后底栏仍贴底**的布局不变式 |

`DemoShotTest.kt`（2 用例）是**截图素材生成器**，渲染 12 个页面成 PNG 供文档/演示视频用，
**不是回归测试**，被 `build.gradle.kts` 的 `excludeTestsMatching("*DemoShotTest*")` 默认排除。

> ⚠️ **第一次跑必须联网**（junit/robolectric 不在离线缓存里），之后才能 `--offline`。
>
> ⚠️ 若测试**直接读源文件**（如解析 `public.xml`），Gradle 看不见这个依赖，会错误地报
> `UP-TO-DATE` 而测试根本没跑。`build.gradle.kts` 用
> `tasks.withType<Test>().configureEach { inputs.files(...) }` 声明了这些文件 ——
> **新增此类测试必须加进那个列表**。

### 运行桌面客户端

```batch
:: 安装依赖（建议虚拟环境）
pip install -r desktop\requirements.txt

:: 启动
python desktop\main.py
```

> ⚠️ 依赖版本**不能随手升**，`desktop/requirements.txt` 顶部写了 5 条硬性约束
> （werkzeug 必须 `==2.2.3`、winsdk 必须 `1.0.0b10`、opencv 停在 `4.11.0.86`、
> PyPI 发行名是 `PyQt-Fluent-Widgets` 而非 `qfluentwidgets`、PyQtWebEngine 不能漏），装之前先读。
>
> ⚠️ 桌面端代码改动后**必须重启程序**才生效。
>
> ⚠️ 内嵌网页视图面向 **Chromium 83**，避免 `inset:0`（87+）和 `flex gap`（84+）。

**解释器选择**：本机 PyQt5 装在 `F:/Program Files/python38/python.exe`（依赖最全，调试用）；
工程内 `desktop/python/python.exe` 是「没装 Python 的机器也能跑」的保底。
在**用户自己的 cmd/PowerShell** 里裸 `python` 就是那个 3.8；但在 **agent 沙箱**里
裸 `python` 会落到一个没装 PyQt5 的 3.13，**自己跑脚本时必须用绝对路径**。

---

## 通信架构

```
┌──────────────┐         HTTP (Flask :58627)        ┌──────────────┐
│  Android App │  ◄──────────────────────────────►  │  Desktop App │
│  (Kotlin)    │   /api/poll, 文件上传/下载,         │  (Python)    │
│              │   剪贴板同步, 截屏流, 远程命令       │              │
└──────────────┘                                    └──────────────┘
```

### 端口分工（互不相干，别混用）

| 端口 | 方向 | 归属 | 用途 |
|------|------|------|------|
| **58627** | 双向 | `connection_manager.py` | 主通道：`/api/poll` 指令轮询、文件上传/下载、剪贴板、通知、远程命令 |
| **5423** | 手机 → 电脑 | `mirror_server.py` | 投屏与内录音频（`PHONEHUB_MIRROR_PORT` 可覆盖）；**已加 Bearer 鉴权**，与主服务同一个 token |
| **1845** | 电脑 → 手机/浏览器 | `web_pcscreen.py` | 把电脑画面推给手机浏览器看 |
| **5678** | 电脑 → 手机/浏览器 | `livemap/livemap_server.py` | 移动路线图网页 |
| **4598 / 4599** | 电脑 → 手机 | `audio_web_player/` | 电脑声音网页播放 |

- 手机端通过 HTTP 轮询 `/api/poll` 获取指令（**没有 WebSocket/推送**）。
- 连接令牌（Token）默认 `541881452418845`，从 `desktop/settings.json` 的 `secret_token` 加载，**两端必须一致**。
- **投屏不走 58627** 的帧/音频接口。

> ⚠️ **走 Cloudflare 隧道时每个服务端口都要「两处适配」**：① 电脑端 handler 兼容 `/<端口>` 前缀；
> ② 手机端地址按当前通道推导（隧道 → `<隧道根>/<端口>`、ADB → `127.0.0.1:<端口>`、
> WiFi → `<电脑IP>:<端口>`），不要写死局域网 IP。
> **隧道两端禁止自动获取公网地址，只能用户手填。**

---

## 项目目录结构

```
PhoneHub/
├── app/                              # Android 客户端
│   ├── src/main/java/com/phonehub/   # Kotlin 源码
│   │   ├── (25 个顶层 .kt)            # mainactivity / connectionmanager / phonemirrorservice 等
│   │   ├── livemap/                   # (4) GPS 轨迹：TrackService / TrackDb / TrackViewActivity / SyncApi
│   │   └── toolbox/                   # (8) .ptim 插件宿主：Core/Bridge/Runner/Installer/Db/Page/MessageBus/Runtime
│   ├── src/main/res/                 # 资源（布局、图标、public.xml 固定 ID 表等）
│   ├── src/test/java/com/phonehub/   # 16 个纯 JVM 用例 + DemoShotTest（素材生成器，默认排除）
│   └── build.gradle.kts
├── desktop/                          # 桌面客户端
│   ├── main.py                       # 入口（系统托盘 + QApplication）
│   ├── main_window.py                # 主窗口（导航 + 13 个页面）
│   ├── connection_manager.py         # Flask 服务器(58627) + 通道管理 + 文件/剪贴板/截屏
│   ├── mirror_server.py              # 投屏接收服务(5423)：收帧/音频、录制、反控下行
│   ├── live_window.py                # tkinter「手机屏幕」窗口（画面/声音/录制/控制条）
│   ├── control_panel.py              # Qt 三栏控制面板（单例，三个入口打开）
│   ├── media_panel.py                # 音频模式面板（仅手机报告「仅音频」时显示在投屏窗口内）
│   ├── transfer_toast.py             # 文件传输角落提示窗（接收右下 / 发送左下）
│   ├── toolpaths.py                  # 外置工具路径唯一入口（adb/ffmpeg/python）
│   ├── web_pcscreen.py               # 独立网页程序：电脑画面推给手机浏览器(1845)
│   ├── wasapi_loopback.py            # 电脑声音采集（WASAPI 回环）
│   ├── styles.py                     # 主题入口：set_theme() / _c() 取色 / Windows 深色标题栏
│   ├── ui/                           # 主题层：原生 Qt 控件 + 全局 QSS
│   │   ├── palette.py                # 调色板注册表 + is_dark()（明暗判定唯一入口）
│   │   ├── compat.py                 # 用原生 Qt 顶替 qfluentwidgets 的同名导出
│   │   ├── window_shell.py           # PhoneHubWindow（手绘侧栏，替代 FluentWindow）
│   │   ├── designs.py                # 9 套现代风格配色（仅供 ui_showcase 预览，不进软件）
│   │   └── ...                       # widgets / icons / icon_source / transitions / assets
│   ├── pages/                        # 13 个导航页（+ remote_control / receive_popup）
│   ├── livemap/                      # 移动路线图网页服务(5678)
│   ├── audio_web_player/             # 电脑声音网页播放(4598/4599)
│   ├── adb/  ffmpeg/  python/        # 随工程走的外置程序（不入库，约 840 MB）
│   └── requirements.txt              # Python 依赖（顶部 5 条硬性版本约束）
├── cs_apps/                          # 参考工程（只本地保留，不入库）
├── demo_build/                       # 演示视频流水线（脚本入库，素材/产物已忽略）
├── jdk17/  android-sdk/  gradle-dist/ # 自带工具链
├── phonehub.keystore                 # APK 签名密钥（密码 phonehub123）
├── run_gradlew.bat                   # 构建脚本（gradlew.bat 只是桩，别用）
├── start.bat                         # 打开 APK 输出目录
├── AGENTS.md                         # 项目开发指南（给 AI/新人的技术约定）
├── HISTORY.md                        # 历史改动记录（按日期）
├── news.md                           # 工具箱（.ptim 插件系统）需求文档
└── .workbuddy/memory/                # 开发记忆：每日日志 + MEMORY.md + PITFALLS.md
```

---

## 外置程序随工程走

桌面端过去依赖三个**外部**程序（系统 Python、adb、ffmpeg），都要靠 `PATH` 找到。
现在它们都复制进了工程，代码统一通过 `desktop/toolpaths.py` 取**绝对路径**（工程内优先，`PATH` 仅作最后兜底）：

| 外置程序 | 工程内位置 | 谁在用 |
|---|---|---|
| adb | `desktop/adb/adb.exe`（+ 2 个配套 DLL） | `connection_manager.py`、`live_window.py` |
| ffmpeg | `desktop/ffmpeg/bin/ffmpeg.exe`（+ av*/sw* DLL） | `mirror_server.py`（转 mp3 / 合 mp4 音轨） |
| Python | `desktop/python/python.exe` | `start_desktop.bat`、`toolpaths.pythonw()` 拉起「手机屏幕」窗口 |

- ⛔ **系统 PATH 环境变量一个字都不能动。** 本改造的目标只是「程序不依赖 PATH」，不是「清掉 PATH」。
- 这三个目录**都不入 git**（`.gitignore` 已忽略）；重建说明见 `desktop/python_requirements.txt`，
  依赖扫描工具 `desktop/_scan_deps.py`。
- **不复制 Windows 自带组件**（`shutdown`/`taskkill`/`rundll32`/`explorer`/`osk`/`TabTip`）——它们属操作系统。
- **cloudflared 不由代码拉起**（仅设置页提示用户自填地址），也不纳入。
- ⚠️ 新增调用 adb/ffmpeg 的代码，**必须**从 `toolpaths` 取路径，不要再写裸 `'adb'` / `'ffmpeg'`。

---

## 技术依赖

### Android 端

| 库 | 版本 | 用途 |
|----|------|------|
| Kotlin | 1.9.23 | 编程语言 |
| Kotlinx Coroutines | 1.7.3 | 异步编程 |
| Kotlinx Serialization | 1.6.2 | JSON 序列化 |
| Ktor | 2.3.7 | HTTP 客户端 |
| OkHttp | 4.12.0 | HTTP 引擎 |
| Coil | 2.5.0 | 图片加载 |
| CameraX | 1.3.1 | 摄像头 |
| Material Components | 1.12.0 | UI 组件 |

ABI 过滤只保留 **armeabi-v7a / arm64-v8a**（无 x86）；`viewBinding`/`dataBinding`/`buildConfig`
全部关闭，界面一律手工 `findViewById`。

### 桌面端

| 库 | 用途 |
|----|------|
| PyQt5 | GUI 框架（控件用原生 Qt，主题层见 `desktop/ui/`） |
| PyQtWebEngine | 移动路线图页的内嵌地图 |
| Flask + waitress | HTTP 后端（waitress 取代开发服务器，避免单请求串行卡界面） |
| psutil | 系统进程/资源信息 |
| requests | HTTP 请求 |
| Pillow / mss / opencv-python | 图像处理、屏幕截图、画面推流 |
| pyaudio / pyaudiowpatch / sounddevice | 电脑声音采集与试听 |
| websockets | 声音网页 |
| winsdk | 读取 Windows SMTC 媒体信息（歌曲名/封面） |

> 完整版本与 5 条硬性约束见 `desktop/requirements.txt`。
>
> 注意：**已不再使用 qfluentwidgets 的控件** —— `desktop/ui/compat.py` 用原生 Qt 控件
> 顶替了同名导出（`PushButton`/`BodyLabel`/`InfoBar`…），页面代码只需改 import 来源。
> 但 `PyQt-Fluent-Widgets` 仍是运行期依赖：`FluentIcon` 图标引擎还在用它
> （经 `ui/icon_source.py` 统一导入，那里顺便屏蔽了它的启动广告）。

---

## 已知缺口（诚实清单）

以下是审计确认的**「代码已实现但用不上」**或**「假开关」**，不是待办愿望，而是当前真实状态：

| # | 问题 | 证据 |
|---|---|---|
| 1 | `remote_control.py` 整页**未注册进导航**，功能无法从界面进入 | 不在 `main_window.py` 的 `nav_items`，也未在 `_create_pages` 导入 |
| 2 | 4 个设置开关**写进 JSON 但无人读取**：开机自动启动、自动同步剪贴板、历史记录上限、接收完成后打开文件夹 | `pages/settings.py` 写入；全项目无读取方；`pages/clipboard_sync.py` 硬编码 `HISTORY_LIMIT = 500` |
| 3 | `control_panel.py` 连接的 `manager.cmd_result_received` **信号不存在**（在 try/except 里，静默失败） | 命令回执实际靠 `phone_status.cmd_result` 兜底 |
| 4 | `screen_mirror.py` 的 Miracast 残留是 `return` 开头的死代码，却引用**已被删除的** `self.btn_cast_receive` | 一旦重新启用会 `AttributeError` |
| 5 | APK 安装的 WiFi 传输路径 `_install_wifi` **不可达**（`_install_apk` 不再分派给它） | 对话框 + 3 个回调成孤儿 |
| 6 | 相机页的电脑预览窗口 `_open_pc_cam_window` **从未连接到按钮** | 只被内部 `_toggle_pc_camera` 调用 |
| 7 | 电脑声音推流、PC 端点击/键盘注入、`adb_tcpip` 在服务端**已实现但无任何 UI 调用者** | `connection_manager.py` 相关方法全项目无调用 |
| 8 | 地图页**没有刷新定时器**，但提示文案写着「自动刷新开启」 | `pages/location_map.py` 无 QTimer，`showEvent` 按设计为 no-op |
| 9 | `file_manager.py` 变更后用**固定 1500ms 盲等**刷新（无完成信号），且 `_open_text_file` 在 **UI 线程阻塞 `adb_pull`** | 同类路径已明确移到线程，此处漏了 |
| 10 | Android 端导航是**硬编码整数索引**，存在空洞（index 5 重复 4、12 是占位、17 已删）；另有 **5 个页面布局从未被 inflate** | `mainactivity.kt` 的 `getPageView(index)` |
| 11 | 手机端 **PC 可下发约 65 条命令，手机只能主动发约 8 条**，方向严重不对称 | 手机主动发起投屏/推文件/请求刷新均缺失 |
| 12 | `/stream` 帧率遗留问题（目标 60fps，实测 23~28fps）——现由 scrcpy 绕过，但**未解决** | 见 `AGENTS.md` 与 `PITFALLS.md` §T3/T4 |

---

## 开发说明

- **版本控制**：git 仓库，远端 `https://github.com/duyuzhendyz/PhoneHub.git`，主分支 `master`。
  无 CI/CD 流水线。**每轮对话收尾必须 commit 并 push 到云端**（见 `AGENTS.md`）。
- **测试**：Android 端 16 个纯 JVM 用例；**本机没有硬件虚拟化（无 VT-x）**，
  官方 AVD / 雷电 / 夜神等模拟器都起不来，测试只能走纯 JVM。
  桌面端未配置测试框架；若新增，用 `pytest desktop/tests/`。
- 代码注释和 UI 字符串使用中文。
- 桌面端数据持久化用 JSON，存 `~/PhoneHub/data/`。
- 桌面端主题层在 `desktop/ui/`，软件里**只有 2 套**：`ttk-light`（本机实测浅色）/ `ttk-dark`。
  ⚠️ 判断当前是深色还是浅色**只能调 `ui/palette.py` 的 `is_dark()`**，别去比对主题名
  （真实键名是 `ttk-light`/`ttk-dark`，写 `'dark' in name` 会永远为假，导致白字白底）。
- 另有 9 套现代风格（win11/macos/m3/shadcn/github/vscode/nord/linear/aero）的配色数据留在
  `desktop/ui/designs.py`，**已从软件主题里摘掉**，只供 `desktop/ui_showcase.py` 并排预览。
- Python 代码 `snake_case`，Kotlin 代码 `PascalCase`/`camelCase`。

开发规范见 [AGENTS.md](AGENTS.md)，历史改动见 [HISTORY.md](HISTORY.md)，
工具箱需求见 [news.md](news.md)，开发记忆（每日日志 + 踩坑）见 `.workbuddy/memory/`。