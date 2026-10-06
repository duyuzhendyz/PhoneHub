# PhoneHub — 手机-电脑互联管理套件

PhoneHub 是一套手机与电脑之间的互联管理工具，包含一个 Android 客户端和一个 Windows 桌面端。通过 HTTP 协议实现手机与电脑的双向通信，支持文件传输、剪贴板同步、屏幕投屏、远程控制等多种功能。

---

## 项目组成

| 组件 | 目录 | 技术栈 |
|------|------|--------|
| **Android 客户端** | `app/` | Kotlin，AGP 8.5.2，compile/target SDK 36，min SDK 24，JDK 17 |
| **桌面客户端** | `desktop/` | Python 3.8+，PyQt5（原生 Qt 控件 + 全局 QSS 主题层，见 `desktop/ui/`），Flask + waitress HTTP 后端（端口 58627） |

项目自带完整的工具链，无需额外安装环境：
- **JDK 17** — `jdk17/`
- **Android SDK** — `android-sdk/`
- **Gradle 8.9** — `gradle-dist/`

---

## 功能特性

### 桌面端页面（导航栏共 13 项）

| 页面 | 说明 |
|------|------|
| 仪表盘 | 连接状态总览，设备信息展示 |
| 文件传输 | 手机与电脑之间双向文件传输 |
| 剪贴板同步 | 跨设备剪贴板内容实时同步 |
| 文字互传 | 快速发送/接收文本内容 |
| 投屏与反向控制 | 手机 → 电脑投屏（5423）控制台：启停服务、打开「手机屏幕」窗口、轮询状态、录制开关；含手机遥控与「推流电脑画面到手机」 |
| 共享摄像头 | 将手机摄像头画面共享到电脑 |
| 通知读取 | 在电脑端查看手机通知 |
| 移动路线图 | 基于 GPS 记录手机移动轨迹 |
| 远程文件管理 | 浏览和管理手机上的文件 |
| APK 安装 | 从电脑端安装 APK 到手机 |
| 应用管理 | 管理手机上的应用（启动/卸载等） |
| 推送网页 | 将网页链接推送到手机端打开 |
| 设置 | 连接配置、主题切换等 |

> `pages/` 下另有 `remote_control.py`、`receive_popup.py` 两个非导航项模块。
> 反方向的「电脑画面推流到手机/浏览器」是独立网页程序 `desktop/web_pcscreen.py`（端口 1845），
> 与上面的「投屏与反向控制」页不是同一件事，别混。

### Android 端核心服务

| 组件 | 类型 | 说明 |
|------|------|------|
| `PhoneHubService` | 前台服务 `dataSync` | 保活 + 维持与电脑的持久连接 |
| `ScreenCaptureService` | 前台服务 `mediaProjection` | **截图**（截屏取帧走它） |
| `PhoneHubMirrorService` | 前台服务 `mediaProjection` | **手机 → 电脑投屏**引擎（自带投影授权管理），与上面那个并存互不干扰 |
| `PhoneHubAccessibilityService` | 无障碍服务 | 反向控制：`performTap` / `performSwipe` |
| `PhoneHubIME` | 输入法 | 电脑键盘打字的通用入口（无障碍 `SET_TEXT` 对微信 X5 自绘输入框无效，`commitText` 才是唯一通用路径） |
| `NotificationListener` | 通知监听 | 把手机通知转发到电脑 |
| `livemap.TrackService` | 前台服务 | GPS 轨迹记录（移动路线图） |
| `RestartJobService` | JobService | AlarmManager 被限制时的备用重启通道 |
| `BootReceiver` | 广播接收器 | 开机自启 |
| `RestartServiceReceiver` | 广播接收器 | 进程被杀后自动重启 |
| `FileTransferReceiver` / `TextNotificationReceiver` / `MediaNotificationReceiver` | 广播接收器 | 文件分享、文本、媒体通知的接收入口 |

### 连接方式（按优先级）

1. **ADB（USB 数据线）** — 最高优先级，通过 `adb forward` 转发端口
2. **WiFi 直连** — 局域网直接连接
3. **Cloudflare 隧道** — 通过 Cloudflare Tunnel 实现远程连接

---

## 快速开始

### 构建并运行 Android 客户端

```batch
:: 使用自带的 Gradle + JDK 构建（离线模式）
run_gradlew.bat

:: 或直接调用打包的 Gradle（注意用 F: 盘路径，原因见下）
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" assembleDebug --no-daemon --console=plain --offline
```

构建产物输出到：`app\build\outputs\apk\debug\app-debug.apk`

APK 使用 `phonehub.keystore`（密码：`phonehub123`）签名。

> **注意（本机踩过坑）：** 必须在 **`F:\PhoneHub`** 下执行 gradle。`C:\PhoneHub` 是指向
> `F:\PhoneHub` 的目录联接（junction），从 C 盘跑会因为增量缓存的根路径不匹配而报
> `Task 'assembleDebug' not found`。
>
> **改了 `public.xml`（增删 id）必须 `clean assembleDebug`** —— 增量编译会缓存 R 类，
> 不 clean 会运行时 `NoSuchFieldError`。只做**校验**时不必 clean，跑单元测试即可（见下）。

### 运行测试（Android 端）

```batch
:: 纯 JVM 单元测试（JUnit + Robolectric，不需要模拟器），约 2 分钟
call "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" :app:testDebugUnitTest --offline -Pkotlin.compiler.execution.strategy=in-process

:: 报告：app\build\reports\tests\testDebugUnitTest\index.html
```

> 覆盖 `public.xml` 五项自检与深色主题关键取值，共 15 个用例。
> `DemoShotTest` 是截图素材生成器（非回归测试），默认被 `excludeTestsMatching` 排除。
> ⚠️ 第一次跑必须联网（依赖不在离线缓存里），之后才能 `--offline`。

### 运行桌面客户端

```batch
:: 安装依赖（建议在虚拟环境中）
pip install -r desktop\requirements.txt

:: 启动桌面应用
python desktop\main.py
```

> **注意：** 依赖版本不能随手升，`desktop/requirements.txt` 顶部写了 5 条硬性约束
> （werkzeug 必须 `==2.2.3`、winsdk 必须 `1.0.0b10`、opencv 停在 4.11 等），装之前先读。
> 本机 PyQt5 装在 `F:/Program Files/python38/python.exe` 里，直接用裸 `python`
> 可能落到另一个没装依赖的解释器上。

---

## 通信架构

```
┌──────────────┐         HTTP (Flask :58627)        ┌──────────────┐
│  Android App │  ◄──────────────────────────────►  │  Desktop App │
│  (Kotlin)    │    /api/poll, 文件上传/下载,        │  (Python)    │
│              │    剪贴板同步, 截屏流, 远程命令       │              │
└──────────────┘                                    └──────────────┘
```

### 端口分工（互不相干，别混用）

| 端口 | 方向 | 归属 | 用途 |
|------|------|------|------|
| **58627** | 双向 | `connection_manager.py` | 主通道：`/api/poll` 指令轮询、文件上传/下载、剪贴板、通知、远程命令 |
| **5423** | 手机 → 电脑 | `mirror_server.py` | 投屏：JPEG 帧 + PCM 音频上行，反控命令搭响应下行（`PHONEHUB_MIRROR_PORT` 可覆盖） |
| **1845** | 电脑 → 手机/浏览器 | `web_pcscreen.py` | 把电脑画面推给手机浏览器看 |
| **5678** | 电脑 → 手机/浏览器 | `livemap/livemap_server.py` | 移动路线图网页 |
| **4598 / 4599** | 电脑 → 手机 | `audio_web_player/` | 电脑声音网页播放 |

- 手机端通过 HTTP 轮询 `/api/poll` 获取指令；支持文件上传/下载、剪贴板同步、截屏流、远程命令执行
- 连接令牌（Token）默认为 `541881452418845`，可从 `desktop/settings.json` 加载
- **投屏不再经过 58627** 的帧/音频接口

---

## 项目目录结构

```
PhoneHub/
├── app/                          # Android 客户端
│   ├── src/main/java/com/phonehub/  # Kotlin 源码（23 个 .kt）
│   ├── src/main/res/             # 资源文件（布局、图标、public.xml 固定 ID 表等）
│   ├── src/test/java/com/phonehub/  # 纯 JVM 单元测试（15 用例）+ DemoShotTest
│   └── build.gradle.kts          # 模块构建配置
├── desktop/                      # 桌面客户端
│   ├── main.py                   # 入口（系统托盘 + QApplication）
│   ├── main_window.py            # 主窗口（导航 + 13 个页面）
│   ├── connection_manager.py     # Flask 服务器(58627) + 通道管理 + 文件/剪贴板/截屏
│   ├── mirror_server.py          # 投屏接收服务(5423)：收 JPEG/PCM、录制、反控下行
│   ├── live_window.py            # tkinter「手机屏幕」窗口（画面/声音/录制/两点滑动）
│   ├── web_pcscreen.py           # 独立网页程序：电脑画面推给手机浏览器(1845)
│   ├── wasapi_loopback.py        # 电脑声音采集（WASAPI 回环）
│   ├── styles.py                 # 主题入口：set_theme() / _c() 取色 / Windows 深色标题栏
│   ├── ui/                       # 主题层：原生 Qt 控件 + 全局 QSS（软件只提供 2 套主题）
│   │   ├── palette.py            # 调色板注册表 + is_dark()（明暗判定唯一入口）
│   │   ├── designs.py            # 9 套现代风格配色数据（仅供 ui_showcase 预览，不进软件）
│   │   └── ...                   # window_shell / widgets / transitions / icons
│   ├── ui_showcase.py            # 独立工具：9 套现代风格并排预览（非软件功能）
│   ├── theme_demo.py             # 独立工具：ttk 浅色/深色对照预览
│   ├── pages/                    # 13 个导航页面（+ remote_control / receive_popup）
│   │   ├── dashboard.py          # 仪表盘
│   │   ├── file_transfer.py      # 文件传输
│   │   ├── clipboard_sync.py     # 剪贴板同步
│   │   ├── text_share.py         # 文字互传
│   │   ├── screen_mirror.py      # 投屏与反向控制
│   │   ├── camera.py             # 共享摄像头
│   │   ├── notifications.py      # 通知读取
│   │   ├── location_map.py       # 移动路线图
│   │   ├── file_manager.py       # 远程文件管理
│   │   ├── apk_install.py        # APK 安装
│   │   ├── app_manager.py        # 应用管理
│   │   ├── push_web.py           # 推送网页
│   │   └── settings.py           # 设置
│   ├── livemap/                  # 移动路线图网页服务(5678)
│   ├── audio_web_player/         # 电脑声音网页播放(4598/4599)
│   └── requirements.txt          # Python 依赖（顶部有 5 条硬性版本约束）
├── demo_build/                   # 演示视频流水线（脚本入库，素材/产物已忽略）
├── cs_apps/                      # 参考工程（只本地保留，不入库）
├── jdk17/                        # 自带 JDK 17
├── android-sdk/                  # 自带 Android SDK
├── gradle-dist/                  # 自带 Gradle 8.9
├── build.gradle.kts             # 根构建配置
├── settings.gradle.kts          # Gradle 设置
├── run_gradlew.bat              # 构建脚本
├── start.bat                    # 打开 APK 输出目录
├── phonehub.keystore            # APK 签名密钥
├── AGENTS.md                    # 项目开发指南（给 AI/新人的技术约定）
├── HISTORY.md                   # 历史改动记录（按日期）
└── .workbuddy/memory/           # 开发记忆：每日工作日志 + MEMORY.md + PITFALLS.md
```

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

### 桌面端

| 库 | 用途 |
|----|------|
| PyQt5 | GUI 框架（控件本身用原生 Qt，主题层见 `desktop/ui/`） |
| PyQtWebEngine | 移动路线图页的内嵌地图 |
| Flask + waitress | HTTP 后端服务器（waitress 取代开发服务器，避免单请求串行卡界面） |
| psutil | 系统进程信息 |
| requests | HTTP 请求 |
| Pillow / mss / opencv-python | 图像处理、屏幕截图、画面推流 |
| pyaudio / pyaudiowpatch / sounddevice | 电脑声音采集与试听 |
| websockets | 声音网页 |
| winsdk | 读取 Windows SMTC 媒体信息（歌曲名/封面） |

> 完整版本与 5 条硬性约束见 `desktop/requirements.txt`。
> 注意：**已不再使用 qfluentwidgets 的控件** —— `desktop/ui/compat.py` 用原生 Qt 控件
> 顶替了同名导出（`PushButton`/`BodyLabel`/`InfoBar`…），页面代码只需改 import 来源。
> 但 `PyQt-Fluent-Widgets` 仍是运行期依赖：`FluentIcon` 图标引擎还在用它
> （经 `ui/icon_source.py` 统一导入，那里顺便屏蔽了它的启动广告）。

---

## 开发说明

- **版本控制**：git 仓库（**已私有**），远端 `https://github.com/duyuzhendyz/PhoneHub.git`，
  主分支 `master`。无 CI/CD 流水线。
- **测试**：Android 端有 15 个纯 JVM 单元测试（JUnit + Robolectric 4.16，`app/src/test/`），
  覆盖 `public.xml` 五项自检与深色主题关键取值；`DemoShotTest` 是截图素材生成器，默认被排除。
  **本机没有硬件虚拟化（无 VT-x），官方 AVD / 雷电 / 夜神等模拟器都起不来**，测试只能走纯 JVM。
- 代码注释和 UI 字符串使用中文
- 桌面端数据持久化使用 JSON 文件，存储在 `~/PhoneHub/data/`
- 桌面端主题层在 `desktop/ui/`，软件里**只有 2 套**：`ttk-light`（本机实测浅色）/ `ttk-dark`（同形状换配色）。
  ⚠️ 判断当前是深色还是浅色**只能调 `ui/palette.py` 的 `is_dark()`**，别去比对主题名。
- 另有 9 套现代风格（win11/macos/m3/shadcn/github/vscode/nord/linear/aero）的配色数据留在
  `desktop/ui/designs.py`，**已从软件主题里摘掉**，只供 `desktop/ui_showcase.py` 并排预览参考。
- Python 代码遵循 `snake_case` 命名，Kotlin 代码遵循 `PascalCase`/`camelCase` 命名

开发规范见 [AGENTS.md](AGENTS.md)，历史改动见 [HISTORY.md](HISTORY.md)，
开发记忆（每日日志 + 踩坑记录）见 `.workbuddy/memory/`。
