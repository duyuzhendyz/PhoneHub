# PhoneHub 项目长期记忆（精简版）

## 一、协作铁律（最高优先级）
- **只有用户明确要求才算任务**；我自己生成的计划/文档里的 ⬜ 不是任务清单。用户说「继续」= 继续手上这件事，不是随便挑活干。每批交办做完，**先汇报做完没，别开新战场**。
- **动手前先确认是不是「当初特意去掉的」**（grep `已按需求\|已移除\|按需求去掉\|已去掉\|暂时禁用\|【禁止删除】`）：
  - 已作废别再提/实现：远程文件管理多选框、下载通知取消按钮失效系列。
  - 特意去掉别擅自恢复：手机端远程文件管理多选/长按/批量「操作」按钮（2026-09-13 移除）、手机端 Tab 栏（`【禁止删除】PAW…` 注释代码必须保留）。
  - 已删且别找的文档：`优化.md` `路线图.md` `cs_apps/Screen_mirroring/移植到PhoneHub_计划.md` `.trae/documents/` 下的 5 份。
- **别搞复杂，只要他要的**（2026-09-24 原话："只给我 pip 模块就行了，别的我自己能解决"）——给清单就给清单，别附扫描/分析/建议。
- **真机测试用户自己做**，我不跑真机自动化。PC 侧用合成数据/离屏自验。任务完成即止，不写冗长收尾。

## 二、Git / 工作区
- 远端 `https://github.com/duyuzhendyz/PhoneHub.git` master。推送：`git -c credential.helper= -c credential.helper=manager push origin master`（别找用户要 PAT；凭据在 Windows 凭据管理器）。
- **绝不要手写 `.git/packed-refs`**（Windows 文本模式把 `\n` 变 `\r\n`，git 不认 → 所有引用废）；引用维护交给 `git fetch`/`git update-ref`。
- **提交不用 `git add -A`**：`cs_apps/` 按用户要求只本地保留、云端不要（未跟踪），用显式路径 add。
- **工作区会被外部整目录删除**（非我删）→ 大改动尽早提交；恢复用 `git diff --name-only --diff-filter=D -z` 分批 `git checkout --`，**禁止 `git checkout -- .`**。
- `.workbuddy-ai` 是 `.workbuddy` 父级 junction，同一批文件；`.workbuddy-ai/` 已进 `.gitignore`，别删这行。

## 三、构建 / 运行环境
- **必须从 `F:\PhoneHub` 跑 gradle**（`C:\PhoneHub` 是 junction，触发 Kotlin 增量缓存路径不匹配报 `assembleDebug not found`）。Kotlin daemon 被杀 → 加 `-Pkotlin.compiler.execution.strategy=in-process`（**必须 `-P` 非 `-D`**）；编译失败别连着 install。
- **沙箱 shell 开头加**：`export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- **Python 用系统 3.8**：`F:/Program Files/python38/python.exe`（PyQt5 5.15.11 / Qt 5.15.2 / flask 2.0.1 + werkzeug 2.2.3 / PyQtWebEngine 5.15.7）。`py_compile` 查语法。
- **pip 依赖要点**（2026-09-24 实测）：发行名是 `PyQt-Fluent-Widgets`（非 import 名 `qfluentwidgets`）；`winsdk` 必须写全 `1.0.0b10`；**必须 pin `werkzeug==2.2.3`**（3.x 让 flask 2.0.1 `ImportError: cannot import name 'url_quote'`）。Python 3.9 可用但 **opencv 不能 ≥4.12**（元数据 `numpy>=2; python_version>="3.9"` 与钉死 `numpy==1.24.4` 冲突）；4.9/4.10/4.11 都行。查能否装要看 `requires_dist` 的 `python_version` 条件，不只看 wheel 标签。
- **ffmpeg** 随工程走最省事：`desktop/ffmpeg/bin/ffmpeg.exe`（`mirror_server.py` 查找顺序也含此）。`desktop/settings.json` 只有 `secret_token`（默认 `541881452418845`），两端一致。
- **Windows 中文用户名 → Qt 找不到平台插件**：`main.py` 已有 `_fix_qt_plugin_path()` 修复（英文路径下空操作）；复现用 Junction 把 PyQt5 链到中文目录再插 `sys.path[0]`，拆链用 `[System.IO.Directory]::Delete($link,$false)`（**别 `Remove-Item -Recurse`，会删真 PyQt5**）。
- **外网走代理能通**：`curl` 必须 `--ssl-no-revoke`（否则 schannel 吊销检查报 0x80092012）。Maven/Gradle 拉新依赖仍不行（离线缓存问题）。
- **QtWebEngine 铁律**：`AA_ShareOpenGLContexts` 必须在 `QApplication` 创建前；内嵌网页须兼容 **Chromium 83**（`inset:0` 87+、`flex gap` 84+ 失效 → 写 `top/right/bottom/left:0` 与相邻兄弟 margin）。本沙箱渲染进程必崩，需 `QTWEBENGINE_CHROMIUM_FLAGS=--no-sandbox`。
- **桌面端改动必须重启程序才生效**；判断是否新代码比 `psutil.Process(pid).create_time()` 与源码 `os.path.getmtime`。
- junction 坑：Python `open()` 与 `adb.exe` 不跟随 `C:\PhoneHub`，一律 `F:/` 实路径。

## 四、真机（荣耀 9X HLK-AL10，Android 10 / API 29，targetSdk 36）
- `adb` 在 `android-sdk/platform-tools`；**daemon 每次 Bash 调用被回收** → `adb connect 192.168.3.60:5555` 与后续操作同一条命令。
- **手机一重启无线调试失效**（Android 10 `adb tcpip 5555` 不持久）→ ping 通但 `10061 积极拒绝`，让用户重开无线调试。
- **EMUI 吞 Logcat** → 只认落盘日志：手机 `PHlog.txt`（`LogUtil.connI/connW`，`/sdcard/Android/data/com.phonehub/files/log/`）、桌面 `~/PhoneHub/log_desktop.txt`。
- **崩溃堆栈从 DropBox 掏**：`adb shell dumpsys dropbox --print` → grep `Process: com.phonehub`。

## 五、Android / Kotlin 坑
- **Scoped Storage**：targetSdk≥29 禁裸 File 写公共目录；Android 10 **无** MANAGE_EXTERNAL_STORAGE → 写公共目录走 **MediaStore**（零权限），随机写放 `getExternalFilesDir()`。读公共目录可加 `<application android:requestLegacyExternalStorage="true">` 借道（验证 `cmd appops get com.phonehub LEGACY_STORAGE`）。**判断权限一律探针实测**，`checkSelfPermission` 会骗人。
- 设完 `requestedOrientation` 立刻 inflate 拿旧朝向资源 → 用 `createConfigurationContext(Configuration(...).apply{orientation=...})` 再 inflate。
- 局部函数只能先声明后用（`var f:()->Unit={}` 前向声明）；同一 View 别重复设 `setOnItemClickListener`（后者覆盖）；Java 嵌套接口常量不能赋变量（逐处全限定名）。
- 超时式 WakeLock 必须续期；前台服务「启动/停止」两套契约，停止别用 `startForegroundService()`。验证 APK 资源用 `aapt2 dump resources`（编译后 XML id 是数字）。
- 同文件多 Edit 会并行竞争 → 串行改或写完立即 Read 复核。

## 六、桌面端（Python）坑
- Qt 视频预览绝不在 UI 线程解码 JPEG（采集线程转 `QImage` `Format_BGR888`+`.copy()`，UI 线程只 `fromImage`）。
- OpenCV 采集 `cv2.VideoCapture(0, cv2.CAP_DSHOW)` + `CAP_PROP_BUFFERSIZE=1`；节奏用「目标间隔−实际耗时」补睡（固定 `sleep(0.1)` 压到 7fps）。
- flask 2.0.1 + werkzeug 2.2.3 的 test_client 不可用 → 起临时真实端口测。沙箱 `os.remove` 文件不存在抛 `OSError: SHFileOperationW` → 包 try/except。

## 七、架构速查
- 手机端 `connectionmanager.kt`（~4500 行，三通道 ADB/WiFi/PAW）、`mainactivity.kt`（~4500 行，13 页）；桌面端 `connection_manager.py`（Flask **58627** + token 鉴权，13 页）。
- 端口：**58627** 主通道 / **5423** 手机→电脑投屏(mirror_server.py+live_window.py) / **5678** 路线图 / **4598-4599** 电脑声音网页(HTTP+WS) / **1845** web_pcscreen / **5430** 用户自建 FTP(`duyuzhen`/`1q2w3e4r5t6y7u8i9o0p`，虚拟根 "/" 列磁盘、`/C:` 进盘)。
- 手机端 `ftpclient.kt` 是**手写零依赖 FTP 客户端**（`--offline` 加不了 commons-net）。桌面数据 `~/PhoneHub/data/`；录制 `desktop/output/`。
- **电脑声音带宽**：原始 48000Hz 立体声 int16 = **1536 kbps**；**Cloudflare 通道自动切单声道 24kHz（384 kbps）**（`set_low_bandwidth`），局域网/ADB 保持原始。改格式给已连 WS 补推 `config` 帧，网页按新采样率重建音频图（**必须清 pending/readPos**）；`config` 报 `out_format()`（转换后格式）。
  - 隧道下 WS 不通 → 纯 HTTP 拉流（只走 4598）：`/config` 取格式，`/audio?ms=N` 按块拉，`/audio/stream` 为 HTTP/1.1 **chunked 长连接流式**（首选）。**流式端点 `end_headers()` 后必须 `wfile.flush()`**，否则响应头卡缓冲、手机 fetch 永不 resolve → 没声且无回退。网页 `streamAudio` 带 **3.5s 看门狗 AbortController**，收不到字节就回退 `/audio?ms=` 轮询。
  - **HTTP 拉流/流式没有 config 推送帧**：服务器切低带宽（48k 立体声→单声道24k）时只补推 WS 订阅者，HTTP 客户端若不主动回查就会按旧格式解包→静音。**网页必须每 2s 回查 `/config` 并在格式变化时 `applyConfig` 重建音频图**（已在 `startConfigWatch` 实现）。另：同一时刻只让一条流式连接消费 `_http_buf`（`_active_stream` 顶掉旧连接），否则手机重连的僵尸连接会抢缓冲把活连接饿死。
- **Cloudflare 通道：两端都禁止自动获取公网地址，只能用户手填**（用户明确要求）。
- 三份 `map.html` 同步：`desktop/livemap/map.html` → cp 到 `app/src/main/assets/map.html` 与 `cs_apps/LiveMap/shared/map.html` → 重编 APK。

## 八、排查方法论
1. 先取事实再推理（设备版本/DropBox 堆栈/PHlog），别凭版本号猜。
2. 报「丢帧/慢」前先加计数器证明存在。
3. 统计时长先取时间戳再做慢事，避免污染。
4. **修完新功能必须端到端复测旧功能**（加新 WS 帧忘复测音频 → 静音）。
5. 固定频率补帧只能补不能跳（"落后就重置基准"是隐藏丢帧 bug）。
6. 任何「屏幕静止就无输入」的采集链路，不能用短超时判掉线。
7. 改同文件多处要串行；编译失败别连着 install。
