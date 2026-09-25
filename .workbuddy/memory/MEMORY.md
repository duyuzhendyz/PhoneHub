# PhoneHub 项目长期记忆（精选）

## 一、协作铁律（最高优先级）

### 1. 什么才算「任务」
**只有用户在对话里明确提出的要求才算任务。我自己生成的计划/建议文档一律不是任务清单。**
- 教训（2026-09-20）：我把自己写的 `优化.md` / `路线图.md` 里的 ⬜ 条目当成"用户让我继续的项目"，
  连续三轮自己挑着实现（轨迹回放、通知筛选、远程快捷回复），被用户纠正。
- 用户说「继续」= 继续手上这件事，**不等于**"随便挑活干"。
- 每完成一批交办的事，**先汇报"你交办的做完了没有"，不要接着开新战场**。
- 已按用户要求删除、**不要再去找更不要照着干**的文档：
  `优化.md`、`路线图.md`、`cs_apps/Screen_mirroring/移植到PhoneHub_计划.md`、
  `.trae/documents/` 下的 5 份（bugfix-plan/p0/p1/repair 等）。

### 2. 动手前先确认：是不是「当初特意去掉的」
想"恢复/修复"某个看起来缺失的功能前，先 grep：
```bash
grep -rn "已按需求\|已移除\|按需求去掉\|已去掉\|暂时禁用\|【禁止删除】" \
  app/src/main/java/com/phonehub/*.kt desktop/*.py desktop/pages/*.py
```
**已作废、不要再提的需求**（2026-09-24 用户确认"之前都弄好了，删了这个需求吧"）：
- ~~远程文件管理多选框~~ —— 用户已明确作废，**不要再主动提、不要实现**。
- ~~下载通知取消按钮失效 / 选「下载」没效果 / 电脑端反复提示"手机端已取消文件传输"~~ —— 同上，作废。

已确认**特意去掉、不要擅自恢复**的：
- 手机端**远程文件管理多选/长按/批量「操作」按钮**（2026-09-13 用户要求移除，单击文件弹单项菜单）。
- 手机端 **Tab 栏**（改成首页功能网格 + 返回键回首页）。
- `desktop/screengrab.py` 的 **CAPTUREBLT**（去掉为消除鼠标闪烁）。
- **`【禁止删除】PAW ...` 那批注释代码**（PAW 通道相关，必须保留）。

### 3. 别把事情搞复杂，只要他要的东西
2026-09-24 用户原话："唉没事，不用那么复杂，只给我 pip 模块就行了，别的我自己能解决。"
→ 要清单就给清单，**不要附带一轮扫描/分析/额外建议**；能自己解决的他不需要我代劳。
（与 karpathy 准则的"Simplicity First"同向。）

### 4. 真机测试由用户亲自做
手机端功能验证**用户自己做**，我不跑真机自动化（2026-09-11 被叫停过）。
PC 侧可用合成数据/离屏自验。任务确认完成即止，不写冗长收尾客套。

---

## 二、Git 与工作区运维

- 远端 `https://github.com/duyuzhendyz/PhoneHub.git`，分支 `master`。
- **推送命令（别再去找用户要 PAT）**：
  `git -c credential.helper= -c credential.helper=manager push origin master`
  （全局 `.gitconfig` 里 `credential.helperselector.selected=<no helper>` 把助手选成了"无"，
  但 Windows 凭据管理器里的凭据一直都在。）
- **判断推送成功一律看 `git ls-remote`**，`git fetch` 输出和本地 `origin/master` 都不可信。
- **⚠️ 绝不要手写 `.git/packed-refs`**（踩过两次）：它是整份文件，自己拼会抹掉其它 refs；
  且 Windows 文本模式写会把 `\n` 变 `\r\n`，**git 解析器不认 `\r`** → 所有引用全废。
  引用维护交给 `git fetch` / `git update-ref`。
- **提交不要用 `git add -A`**：`cs_apps/` 按用户要求**只在本地保留、云端不要**（工作区为未跟踪）。
  用显式路径 `git add <file>`。
- **提交前确认无产物**：`desktop/output/`、`cs_apps/**/output/`、`cs_apps/**/decompiled/`、
  `*.hprof`、`desktop/livemap/data/`、根目录 `_*.txt` 已在 `.gitignore`；
  曾因 19 个 .pcm（最大 177MB）进提交被 GitHub 以 GH001 拒绝。
- **⚠️ 工作区会被外部整目录删除**（2026-09-20/21 各发生一次，分别丢 `cs_apps/` 124 文件、
  `app/` 1148 文件，不是我删的）。**对策：大改动尽早提交。**
  恢复只恢复被删项（`git diff --name-only --diff-filter=D -z` 分批 `git checkout --`），
  **禁止 `git checkout -- .`**（会冲掉未提交改动）。
- **记忆目录**：`.workbuddy-ai` 是指向 `.workbuddy` 的父级 junction，两边是同一批文件；
  `.workbuddy-ai/` 已整体写进 `.gitignore`，**不要删这行**。

---

## 三、构建 / 运行环境

- **必须从 `F:\PhoneHub` 跑 gradle**（`C:\PhoneHub` 是指向 F 的 junction，会触发 Kotlin
  增量缓存根路径不匹配，报 `assembleDebug not found` 等）。
  `export JAVA_HOME=/f/PhoneHub/jdk17`；命令 `gradle assembleDebug --no-daemon --console=plain`。
- **Kotlin daemon 被杀（8G 内存老毛病）→ 用 in-process**：
  `gradle assembleDebug --no-daemon --offline -Pkotlin.compiler.execution.strategy=in-process
  "-Dorg.gradle.jvmargs=-Xmx2048m -XX:HeapBaseMinAddress=5g -Dfile.encoding=UTF-8"`
  **必须用 `-P`**（用 `-D` 不生效）。**编译失败后绝不要连着跑 install**（会装旧 APK）。
- **沙箱 shell 缺 coreutils**，每次 Bash 开头加：
  `export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- **Python 用系统 3.8**：`F:/Program Files/python38/python.exe`（PyQt5 5.15.11 / Qt 5.15.2，
  flask 2.0.1 + werkzeug 2.2.3、`PyQtWebEngine==5.15.7`）。`py_compile` 查语法。
- **桌面端 pip 依赖（2026-09-24 用 AST 扫真实导入核对过，17 个）**：
  `PyQt5` `PyQtWebEngine` `PyQt-Fluent-Widgets` `flask` `werkzeug` `requests` `psutil`
  `pyperclip` `pillow` `mss` `opencv-python` `numpy` `websockets` `sounddevice`
  `pyaudio` `pyaudiowpatch` `winsdk`。（`tkinter` 是标准库。）
  **`desktop/requirements.txt` 原有四处错（2026-09-24 已按实测重写）**：
  ① **包名错**：写的是 `qfluentwidgets`，那只是 import 名，PyPI 上 404 →
  `pip install -r` 直接失败；正确发行名是 **`PyQt-Fluent-Widgets`**；
  ② 漏 `PyQtWebEngine`（地图页要它）；③ `winsdk>=1.0.0` 装不上（PyPI 只有 `1.0.0b10`
  预发布版，必须写全版本）；④ 没有 `werkzeug==2.2.3` 的 pin —— 装到 3.x 会让 flask 2.0.1
  直接 `ImportError: cannot import name 'url_quote'`。
  **Python 3.9 可用，但 opencv 不能升到 4.12+**（2026-09-24 实测踩到）：
  `opencv-python` 4.12 起的元数据写着 `numpy>=2; python_version >= "3.9"`，
  与钉死的 `numpy==1.24.4` 直接冲突（用户在新机器 py3.9 上报 `ResolutionImpossible`）。
  **4.9 / 4.10 / 4.11 都行**（3.9 上只要 `numpy>=1.19.3`）；工程里用的
  imdecode/imencode/resize/cvtColor/VideoCapture 这几个 API 在 4.9~4.11 完全一致。
  requirements.txt 里钉的是 4.11.0.86，用户新机器实际装的 4.9.0.80 也验证可用。
  **教训（重要）**：判断一个包在别的 Python 版本能不能装，**光看 wheel 标签不够**，
  必须同时看 `requires_dist` 里的 `python_version` 条件 —— 条件在旧版本上不生效，
  本地验证永远暴露不出来。查法：
  `curl -sSL --ssl-no-revoke https://pypi.org/pypi/<包>/<版本>/json` 取 `info.requires_dist`。
  其它包在 3.9 上没问题（PyQt5/PyQtWebEngine 是 `cp38-abi3`、psutil 是 `cp37-abi3`
  （abi3=向下兼容），numpy/pillow/websockets/pyaudio/pyaudiowpatch/winsdk 都有 `cp39` 原生轮子，
  pyperclip 只有 sdist 但纯 Python 可装）。**代码层面 3.9 无影响**
  （源码全部在 3.8 上 ast.parse 通过；numpy 用法也全兼容 2.x）。
  **新机器必须 64 位 Python**（所有轮子都是 win_amd64）。
  非 pip 依赖：**ffmpeg**（录制收尾转 mp3/mp4）。`mirror_server.py` 查找顺序：
  `desktop/ffmpeg/bin/ffmpeg.exe` → `../ffmpeg/bin/` → `../../ffmpeg/bin/` → PATH
  → 两个写死的绝对路径（`D:\Program Files\ffmpeg-*`、`C:\Program Files\ffmpeg\bin\`）。
  **移植最省事的做法：把 ffmpeg 拷成 `desktop/ffmpeg/`（内含 bin/ffmpeg.exe），随工程走。**
  移植时另一处要点：`desktop/settings.json` 只有 `secret_token`（默认 `541881452418845`），
  两端必须一致；整个目录拷过去 token 跟着走，手机端不用改。
- **⚠️ Windows 中文用户名会导致 Qt 找不到平台插件**（2026-09-24 用户新机器 py3.9 实测）：
  现象 `qt.qpa.plugin: Could not find the Qt platform plugin "windows" in ""` +
  `This application failed to start because no Qt platform plugin could be initialized`，
  但 `import PyQt5.QtWebEngineWidgets` 却正常（**能 import 却起不来 QApplication**）。
  **根因**：Qt 从 `Qt5Core.dll` 位置推导插件目录时走 ANSI 8 位路径，
  `C:\Users\华为\...` 的中文被写成 `??` → 推出不存在的目录。
  确诊一条命令（正常机器打印真实路径；坏的机器打印 `??` 且 `libraryPaths = []`）：
  `python -c "from PyQt5.QtCore import QLibraryInfo,QCoreApplication;print(repr(QLibraryInfo.location(QLibraryInfo.PluginsPath)));print(QCoreApplication.libraryPaths())"`
  **已在 `desktop/main.py` 顶部加 `_fix_qt_plugin_path()` 永久修复**（Python 拼 Unicode 路径后
  `QCoreApplication.addLibraryPath`；英文路径下是空操作）。手动绕过：
  `$env:QT_QPA_PLATFORM_PLUGIN_PATH="<site-packages>\PyQt5\Qt5\plugins\platforms"`。
  **复现/验证手法（很管用）**：用 `New-Item -ItemType Junction` 把 PyQt5 链到中文目录下，
  再把该目录插到 `sys.path[0]`，就能在英文机器上造出中文路径故障做对照实验；
  拆链接必须 `[System.IO.Directory]::Delete($link, $false)` ——
  **`Remove-Item -Recurse` 会跟着把真实 PyQt5 删掉**。
- **junction 坑**：Python `open()` 与 `adb.exe` 不跟随 `C:\PhoneHub`，一律用 `F:/` 实路径。
- **外网：走代理但能通**（2026-09-24 更正"本机无外网"的说法）：
  环境有 `https_proxy=http://127.0.0.1:53845`，`curl` **必须加 `--ssl-no-revoke`**，
  否则报 `schannel: InitializeSecurityContext failed (0x80092012) 吊销功能无法检查证书是否吊销`。
  可用：`curl -sSL --ssl-no-revoke -o x.md https://raw.githubusercontent.com/...`
  （Maven/Gradle 拉新依赖仍不行——那是离线缓存的问题，不是网络。）
  写依赖外部 CDN 的页面前先 curl 确认可达性。
- **QtWebEngine 铁律**：`QApplication.setAttribute(Qt.AA_ShareOpenGLContexts)` 必须在
  `QApplication` 创建**之前**（已在 main.py）。本调试沙箱里渲染进程必崩，
  需 `QTWEBENGINE_CHROMIUM_FLAGS="--no-sandbox"` 才能验证；跑 GUI 脚本一律 `> 日志文件` 重定向。
- **内嵌网页必须兼容 Chromium 83**（QtWebEngine 5.15.2）：`inset:0`（87+）与 flex `gap`（84+）
  都失效 → 写 `top/right/bottom/left:0` 与「相邻兄弟 margin」。验证用 `runJavaScript` 量
  `innerWidth/innerHeight` 对比元素尺寸。
- **边缘无头浏览器验证网页**：`msedge.exe --headless=new --disable-gpu --no-sandbox
  --screenshot=out.png "file:///F:/PhoneHub/xxx.html"`（能发现 node 桩测不到的布局问题）。
- **桌面端改动必须重启桌面程序才生效**；判断用户跑的是不是新代码：
  `psutil.Process(pid).create_time()` 与源码 `os.path.getmtime` 逐个比。

---

## 四、真机（荣耀 9X HLK-AL10，Android 10 / API 29，targetSdk 36，1080x2340）

- `adb` 在 `android-sdk/platform-tools`；**adb daemon 每次 Bash 调用被回收**，
  `adb connect 192.168.3.60:5555` 与后续操作必须**同一条命令**。
- **手机一重启无线调试就失效**（Android 10 的 `adb tcpip 5555` 不持久）：
  ping 通、IP 没变、但 `10061 积极拒绝` → 别怀疑网络，让用户重开无线调试或 USB 连一次。
- **EMUI 吞掉第三方 App 的 Logcat**，且 ring buffer 只有 64KiB → `Log.i` 等于白写。
  排查只认两个落盘日志：手机 `PHlog.txt`（`LogUtil.connI/connW`，
  在 `/sdcard/Android/data/com.phonehub/files/log/`）、桌面 `~/PhoneHub/log_desktop.txt`。
- **崩溃堆栈从 DropBox 掏**（一击命中过 `Index: 12, Size: 5`）：
  `adb shell dumpsys dropbox --print > dump.txt` → `grep -n "Process: com.phonehub"` → sed 取上下文。
- 查后台保活：`adb shell dumpsys power | sed -n '/^Wake Locks: size/,/^$/p'`、
  `dumpsys deviceidle whitelist | grep phonehub`、`cmd appops get com.phonehub RUN_ANY_IN_BACKGROUND`。

---

## 五、Android / Kotlin 常见坑

- **Scoped Storage**：targetSdk≥29 禁止裸 File 写公共目录（Android 10 直接 EACCES）；
  Android 10 **没有** MANAGE_EXTERNAL_STORAGE（那是 11+）。写公共目录走 **MediaStore**（零权限）；
  随机写/断点续传的临时文件放 `getExternalFilesDir()`。
- **读公共目录**：清单 `<application android:requestLegacyExternalStorage="true">`
  在 Android 10 上借此退出 Scoped Storage（验证 `cmd appops get com.phonehub LEGACY_STORAGE` 应为 allow）；
  读不到降级 MediaStore 枚举（虚拟路径前缀 `ms:`）。
- **判断"有没有权限"一律探针实测**（能不能真列出根目录），`checkSelfPermission` 会骗人。
- **设完 `requestedOrientation` 立刻加载布局会拿到旧朝向资源** → 显式用目标 Configuration：
  `createConfigurationContext(Configuration(res).apply{orientation=ORIENTATION_LANDSCAPE})` 再 inflate。
- **局部函数只能"先声明后用"**，互相调用报 `Unresolved reference` →
  `var refresh: () -> Unit = {}` 前向声明，定义处再赋值。
- **同一 View 别重复设 `setOnItemClickListener`**（后设的覆盖先设的，清理代码往往只清 adapter）
  → 越界闪退。一个列表只留一个处理器，内部按当前模式分支 + 边界检查。
- **Java 嵌套接口不能当值赋变量**：`MediaStore.Files.FileColumns` 需逐处全限定名访问常量。
- **超时式 WakeLock 必须续期**（`acquire(N)` 到点自己失效）：PhoneHubService 5 分钟续一次、
  PhoneHubMirrorService 1 小时续一次、TrackService 由 30s ticker 续。
- **前台服务"启动"和"停止"是两套契约**，发停止指令别用 `startForegroundService()`。
- **验证 APK 资源用 `aapt2 dump resources`** —— 编译后的 XML 里 id 是数字，grep id 名永远匹配不到。
- **同消息对同一文件多个 Edit 会并行竞争、后到的可能不落盘** → 串行改或写完立即 Read 复核。

---

## 六、桌面端（Python）常见坑

- **Qt 视频预览绝不在 UI 线程解码 JPEG**：实测 1280x720 解码 25.4ms 而 `scaled()` 只 2.3ms。
  采集线程转 `QImage`（`Format_BGR888` + `.copy()`），UI 线程只 `fromImage`（15.9ms → 3.3ms）。
- **OpenCV 采集清缓冲到 1 帧**：`cv2.VideoCapture(0, cv2.CAP_DSHOW)` + `CAP_PROP_BUFFERSIZE=1`；
  节奏用「目标间隔 − 实际耗时」补睡（固定 `sleep(0.1)` 会把帧率压到 7fps）。
- **Qt 窗口 `border:1px solid` 会变"白边"**（浅色主题 `#D6D6D6`）→ 画布用纯黑无描边。
- **flask 2.0.1 + werkzeug 2.2.3 的 test_client 不可用** → 测路由就起临时端口真实 Flask 打。
- 沙箱 `os.remove` 在文件不存在时抛 `OSError: SHFileOperationW` → 清理逻辑包 try/except。

---

## 七、架构速查（避免重复侦察）

- 手机端 `connectionmanager.kt`（4500+ 行，`object ConnectionManager`：三通道 ADB/WiFi/PAW、
  轮询、handleCommand、文件传输、通知）；`mainactivity.kt`（4500+ 行，13 个页面）。
- 桌面端 `connection_manager.py`（Flask **58627** + token 鉴权），13 个页面。
- 端口：**58627** 主通道 / **5423** 手机→电脑投屏（mirror_server.py + live_window.py，
  协议与参考工程一字不改）/ **5678** 路线图 / **4598-4599** 电脑声音网页 / **1845** web_pcscreen  / **5430** 用户自建 FTP（凭据 `duyuzhen / 1q2w3e4r5t6y7u8i9o0p`，虚拟根="/"列磁盘、`/C:` 进盘）。
- 手机端 `ftpclient.kt` 是**手写零依赖 FTP 客户端**（`--offline` 加不了 commons-net）。
- 桌面端数据目录 `~/PhoneHub/data/`；录制产物 `desktop/output/`。
- **电脑声音（4598 网页 / 4599 WS）带宽**：原始格式 48000Hz 立体声 int16 = **1536 kbps**，
  手机流量走隧道喂不动。`audio_web_player.set_low_bandwidth()` 在 **Cloudflare 通道自动切
  单声道 24kHz（384 kbps，1/4）**，局域网/ADB 保持原始格式。
  改格式时给已连接 WS 补推一帧 `config` 即可，网页会按新采样率重建音频图，**不用断连**；
  但网页收到新 config 必须清 `pending/readPos`（旧缓冲按旧声道数交错排着）。
  `config` 帧报的必须是**转换后**的格式（`out_format()`），不是采集格式。
- Cloudflare 通道：**两端都禁止自动获取公网地址，只能用户手填**（用户明确要求）。
- 三份 map.html 必须同步：`desktop/livemap/map.html` → cp 到 `app/src/main/assets/map.html`
  与 `cs_apps/LiveMap/shared/map.html` → 重编 APK。

---

## 八、排查方法论（反复验证有效）

1. **先取事实再推理**：`adb shell getprop` 拿设备版本、DropBox 掏堆栈、PHlog 看链路，
   别凭版本号猜（曾围绕"Android 14 前台服务"推演半天，而设备是 Android 10）。
2. **报"丢帧/慢"之前先加计数器证明它真的存在**（曾被自己测试脚本的颜色周期撞车骗过）。
3. **统计时长时先取时间戳再做慢事**，否则中间夹的慢操作会污染数据。
4. **修完新功能必须端到端复测旧功能**（加新 WS 帧类型忘了复测音频，导致静音）。
5. **按固定频率补帧对齐时间轴时，落后只能补不能跳** —— "落后就重置基准"是隐藏极深的丢帧 bug。
6. **任何"屏幕静止就无输入"的采集链路，不能用短超时判断掉线**。
7. **改同文件多处要串行**；**编译失败别连着 install**。
