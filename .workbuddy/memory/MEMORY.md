# PhoneHub 项目长期记忆（精选）

## ⚠️ 铁律：什么才算"任务"（2026-09-20 被用户纠正）

**只有用户在对话里明确提出的要求才算任务。我自己写的任何文档都不是任务清单。**

2026-09-20 我犯了错：把 `优化.md`（我通读代码后生成的优化建议）和 `路线图.md`（我自己起草的
路线图）里的 ⬜ 条目当成"用户让我继续的未完成项目"，连续三轮自己挑着实现（历史轨迹回放、
通知页筛选、远程快捷回复），一次都没再问过用户。用户的原话是
「剩余的未完成项目，**你先把你不确定的内容问一下我，然后我确认后你再开始**」——
我第一轮问过、第二轮之后就没问了。

规则：
1. **用户没提的，不主动做。** 想做什么先问，得到明确同意再动手。
2. 这类"我生成的计划/建议文档"**只是我自己的备忘，不是用户需求**。
   用户已于 2026-09-20 要求删除以下文档，**不要再去找、更不要照它们干活**：
   `优化.md`、`路线图.md`、`cs_apps/Screen_mirroring/移植到PhoneHub_计划.md`、
   `.trae/documents/` 下的 5 份（`phonehub-bugfix-plan.md`、`phonehub-bugfix-plan-v2.md`、
   `phonehub-repair-plan.md`、`phonehub-p0-fix-completion-report.md`、`phonehub-p1-fix-summary.md`）。
   （git 历史里还能翻到，但工作区已删。）
3. 每完成一批用户交办的事，**主动汇报"你交办的做完了没有"，而不是接着开新战场**。
4. 用户说「继续」通常指"继续你手上这件事"，不等于"随便挑活干"；不确定就直接问一句。

## ⚠️ 工作区会被外部整目录删除（2026-09-20/21 已发生两次）

- 现象：`cs_apps/`（124 文件）、**`app/`（1148 文件）**先后从磁盘整目录消失，
  git 里全标 `D`。**不是我删的**（第二次我只 `git rm` 了 1 个文件）。
  `app/` 没了的表现是 Gradle 报 `Task 'assembleDebug' not found`。
- **对策：大改动尽早提交，别把成果留在未提交状态。** 一次大改动做完就 commit。
- 恢复只恢复被删项，不动改动项（**`git checkout -- .` 会冲掉未提交改动，禁止**）：
  ```bash
  git diff --name-only --diff-filter=D -z | python -c "..."   # 分批 git checkout -- <paths>
  ```
- `cs_apps/` 按用户要求**只在本地保留、云端不要**：已用
  `git archive <commit> cs_apps | tar -x -C F:/PhoneHub` 恢复到磁盘，git 里为 0。
  **因此提交时不能用 `git add -A`**（会把 cs_apps 加回云端），要用显式路径。

## ⚠️ 动手前先确认：有些东西是「当初按需求特意去掉的」

**教训（2026-09-21）**：用户问"多选框有吗"，我差点直接去加多选 —— 结果代码里写着
「已按需求去掉多选框」「多选已移除」，**2026-09-13 用户明确要求过"远程文件管理去多选"**
（删 `CHOICE_MODE_MULTIPLE`/`selectedIds`/`refreshOpBtn`/长按/`btnOp`，单击文件直接弹菜单）。
差点推翻用户以前的决定。

**规则：想"恢复/修复"某个看起来缺失的功能前，先搜一遍这类痕迹：**
```bash
grep -rn "已按需求\|已移除\|按需求去掉\|已去掉\|暂时禁用\|【禁止删除】" \
  app/src/main/java/com/phonehub/*.kt desktop/*.py desktop/pages/*.py
```
已确认是"特意去掉"的（不要擅自恢复）：
- 手机端**远程文件管理：多选/长按/批量「操作」按钮**（2026-09-13 按要求移除，单击文件弹单项菜单）。
- 手机端 **Tab 栏**（导航改成首页功能网格 + 返回键回首页）。
- `desktop/screengrab.py` 的 **CAPTUREBLT**（去掉是为了消除鼠标光标闪烁）。
- **`【禁止删除】PAW ...` 的那批注释代码**（PAW 通道相关，明确要求保留，**绝不能当垃圾代码清掉**）。

## 投屏链路：现状与移植计划（2026-09-12 侦察结论）

**主项目现状（重要，避免重复侦察）**
- 手机端 `app/src/main/java/com/phonehub/connectionmanager.kt`（4515 行，`object ConnectionManager`，
  含三通道 ADB/WiFi/PAW、消息轮询 `startMsgPolling`、`handleCommand`、文件传输、通知等）。
- 投屏相关**已有**：`mirror_start`/`mirror_stop` 命令（→ `_mirrorCommand` Flow）、
  `screen_click{x,y,op}` → `performScreenTouch` → `PhoneHubAccessibilityService.performTap/performSwipe`
  （**反向触摸已打通**）、`sendFrameToPc()`→`POST /api/phone_frame?type=mirror`、
  `sendAudioToPc()`→`POST /api/phone_audio`、`ScreenCaptureService`（持有 MediaProjection）、
  `performBackgroundScreenshot()`（只做**单帧截图**，不是持续镜像）。
- 桌面端 `desktop/connection_manager.py`（2679 行，Flask 58627 + token 鉴权）：
  `/api/phone_frame` 收帧**只 emit Qt 信号显示，不存不录**；音频用 **pyaudio 44100Hz 单声道**硬编码；
  `desktop/pages/screen_mirror.py` 有 `MirrorCanvas/MirrorWindow/ScreenMirrorPage`
  （点击/拖动/长按回调、音量、锁屏/返回/主页等遥控按钮）。
- **已于 2026-09-12 完成移植**：主项目现已具备录制（`mirror_recorder.py` + 手机端录制开关）、
  内部音频（AudioPlaybackCapture 48k/96k/192k 立体声 16bit，设备不支持回退 48k）、画质/音质 4 档、
  音画 3 模式（both/audio-only/video-only）、后台双锁（PARTIAL_WAKE_LOCK + WIFI_MODE_FULL_LOW_LATENCY）；
  反向控制支持单点/拖拽/长按(返回)/两点滑动/悬浮窗点击标记/方向键像素校准。

移植当时的原则：**换引擎、留管道**；多 PC 扇出砍掉（主项目 1:1 配对）。
（原《移植到PhoneHub_计划.md》已于 2026-09-20 按用户要求删除，不要再去找它——
上面这几行就是它里面仍然有用的结论。）

## 项目约定（沿用）
- **工作记忆只有一个真实目录**：`.workbuddy/`（入库，含 `memory/` 与 `backups/`）。
  `.workbuddy-ai` 是指向 `.workbuddy` 的**目录链接**（2026-09-21 建立，父级整体链接），
  所以 `\.workbuddy-ai\memory\...` 与 `.workbuddy/memory/...` 是同一批文件，
  写到哪个路径都落到同一处，不会再出现两份分叉的记忆。
  `.workbuddy-ai/` 已整体写进 `.gitignore`，**不要删掉这行**——否则 git 会穿过链接，
  把 `memory/` 下同一批文件在仓库里重复收录一份。
  若链接被误删重建成了真目录：先合并内容，再重建链接，并确认
  `git ls-files .workbuddy-ai/` 为 0、`git status` 里没有 `.workbuddy-ai/` 条目。
- **有版本控制**：git 仓库，远端 `https://github.com/duyuzhendyz/PhoneHub.git`，分支 `master`。
- **提交不要用 `git add -A`**：`cs_apps/` 只在本地保留（用户要求云端不要），
  `git add -A` 会把它重新推上云端。用显式路径 `git add <file>`。
- **推送命令（重要，别再去要 PAT）**：直接 `git push` 会报
  `could not read Username ... terminal prompts disabled`，看着像凭据丢了，其实是全局
  `.gitconfig` 里 `credential.helperselector.selected=<no helper>` 把助手选成了"无"，
  而 Windows 凭据管理器里 `git:https://github.com` 的凭据一直在。用：
  `git -c credential.helper= -c credential.helper=manager push origin master`
  （先清空 helper 列表再挂 GCM）。判断推送是否真的成功，**看 `ls-remote`**，
  不要只看 fetch 输出。
- **`.git/refs/remotes/origin/*` 会卡住（本机环境问题）**：`git fetch` 会打印
  `xxxx..yyyy master -> origin/master` 表示已更新，但 `git rev-parse origin/master`
  读出来仍是旧值，`git status` 因此谎报 "ahead N"（写松散引用 `.git/refs/remotes/origin/master`
  或 `git update-ref` 当时能生效，但**下一次 fetch 又会被重置回去**）。
  **判断推送成功与否一律看 `ls-remote`，不要看 fetch 输出或本地跟踪引用。**
  想让 `git status` 干净，就把 `.git/packed-refs` 里 `refs/heads/master` 与
  `refs/remotes/origin/master` 两行都改成当前真实哈希（**必须二进制写 + LF**，见下条）。
- **⚠️ 绝不要手写 `.git/packed-refs`**（2026-09-21 又踩了一次）。它是**整份文件**：
  自己拼内容写进去，会把里面原有的其它引用（tag、其它 refs/… 分支）一并抹掉。
  另外 Windows 上用 Python 文本模式写还会把 `\n` 变 `\r\n`，
  而 **git 的解析器不认 `\r`** → 所有引用瞬间全废
  （`fatal: git show-ref: bad ref refs/heads/master? (0000...)`）。
  万一真被写坏：用 `open(p,'wb')` 以 **LF** 重写，并且**先**确认
  `git show-ref` / `.git/refs/**` 里的松散引用还在（松散引用不受影响，可据此恢复）；
  修完用 `git fsck` + `git ls-remote origin` 双向核对。
  **正解：别手工改引用文件**，用 `git fetch` / `git update-ref` 让它自己维护。
- **提交纪律（踩过坑）**：`git add -A` 前必须确认没有录制/构建产物 —— `desktop/output/`、
  `cs_apps/**/output/`、`cs_apps/**/decompiled/`、`*.hprof`、`desktop/livemap/data/`、
  根目录 `_*.txt` 已在 `.gitignore` 里；曾经因为把 19 个 .pcm（最大 177MB）带进提交被 GitHub 以 GH001 拒绝。
- 桌面端数据目录 `~/PhoneHub/data/`；Flask 端口 58627 + token 鉴权；
- 中文注释与文档；改完更新 `HISTORY.md` 与 `.workbuddy/memory/`。
- **构建坑**：`C:\PhoneHub` 是指向 `F:\PhoneHub` 的装入点（junction）。从 `C:\PhoneHub` 跑 gradle
  会触发 kotlin 增量缓存根路径不匹配（C: vs F:），需从 `F:\PhoneHub` 跑；
  `JAVA_HOME=/f/PhoneHub/jdk17`，命令 `gradle assembleDebug --no-daemon --console=plain`。
- **Kotlin daemon 被杀 → 用 in-process 编译**：这台机器（8G 内存，`org.gradle.jvmargs=-Xmx768m`、
  `kotlin.daemon.jvmargs=-Xmx1024m`）偶发 `Daemon compilation failed: Connection to the Kotlin daemon
  has been unexpectedly lost`，属于基础设施故障不是代码错。绕过：
  `gradle assembleDebug --no-daemon --offline -Pkotlin.compiler.execution.strategy=in-process
  "-Dorg.gradle.jvmargs=-Xmx2048m -XX:HeapBaseMinAddress=5g -Dfile.encoding=UTF-8"`。
  **注意必须用 `-P`（Gradle 属性）**，用 `-D` 不会生效、它会继续用 daemon。
  另：**编译失败后千万别再连着跑 install**（我当时链式执行，装上去的是上一次的旧 APK，白忙一场）。
- **沙箱 shell 缺 coreutils**（mkdir/ls/grep/tail/sed 都找不到）→ 每次 Bash 调用开头加：
  `export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- **真机（荣耀 9X /HLK-AL10/ Android 10、API 29、targetSdk 36）**：`adb` 在
  `android-sdk/platform-tools`；**adb daemon 每次 Bash 调用都会被回收**，先 `adb connect 192.168.3.60:5555`。
  **手机一重启，无线调试就失效**（Android 10 的 `adb tcpip 5555` 不是持久的），症状是
  `cannot connect ... 由于目标计算机积极拒绝 (10061)`，而 **ping 得通、IP 也没变** ——
  这时不要怀疑网络，是手机侧 5555 没在监听，需要用户重新开启无线调试（或 USB 连一次再 `adb tcpip 5555`）。
  判断顺序：`ping` 通不通 → `arp -a` 里在不在 → 端口拒绝就基本可以断定是无线调试被关了。
- **该机 EMUI 会吞掉第三方 App 的 Logcat**（logcat 里查不到任何 `PhoneHub` tag），`Log.i` 等于白写。
  排查只认两个落盘日志：手机 `PHlog.txt`（`LogUtil.connI/connW`，在
  `/sdcard/Android/data/com.phonehub/files/log/`）、桌面 `~/PhoneHub/log_desktop.txt`。
- **Scoped Storage 铁律**：targetSdk≥29 后**禁止用裸 File 写公共目录**（Download/Pictures…），
  Android 10 上直接 EACCES；且 Android 10 **没有**"所有文件访问"开关（那是 Android 11+ 的
  MANAGE_EXTERNAL_STORAGE，声明了也无效）。写公共目录一律走 **MediaStore**（零权限，
  如 `MediaStore.Downloads` + `IS_PENDING`）；需要随机写/断点续传的临时文件放 `getExternalFilesDir()`。
- **读公共目录：优先 `requestLegacyExternalStorage`，MediaStore 作为降级**。
  真机是 Android 10，`hasStoragePermission()` 若查 MANAGE_EXTERNAL_STORAGE 会**恒为 false**
  （那是 Android 11+ 才有的权限），任何"没权限就降级列 Download"的逻辑都会在 Download
  为空时彻底看不到文件（电脑端"看不到手机文件"就是这个原因）。正确做法分两层：
  1. 清单 `<application android:requestLegacyExternalStorage="true">` —— **Android 10 上借此
     退出 Scoped Storage**，配合已授予的 READ/WRITE_EXTERNAL_STORAGE 即可直接用 `File` API
     读写 `/storage/emulated/0/`。验证方式：`adb shell cmd appops get com.phonehub LEGACY_STORAGE`
     应为 `allow`。（Android 11+ 对 targetSdk≥30 忽略该标志，那时才需要 MANAGE_EXTERNAL_STORAGE。）
  2. 读不到时降级 **MediaStore 枚举**（零权限）：`MediaStore.Files.getContentUri("external")`
     + `RELATIVE_PATH` 逐层下钻（API 29+），文件条目带 `ContentUris.withAppendedId(...)` 的 URI，
     下载走 `ContentResolver.openInputStream` —— 公共目录里的**非媒体文件**不允许按真实路径读。
  手机端"电脑端浏览手机文件"两层都实现了（虚拟根路径前缀 `ms:`）。
- **判断"有没有权限"一律用探针实测，不要只看权限声明**：`checkSelfPermission` 返回 granted
  不代表真的能读写（Scoped Storage 就是这么骗人的）。本项目在写目录那侧吃过一次亏，
  这次读目录又踩一遍 —— `hasStoragePermission()` 已改为"能不能真的列出存储根目录"。
- **同一个 View 上别重复设 `setOnItemClickListener`**：手机端文件管理闪退
  （`IndexOutOfBoundsException: Index: 5, Size: 5`）就是因为 `refreshPcDrives()` 里又设了一个
  用 `drives[pos]` 的监听器，**覆盖**了别处那个正确的统一处理器（按 `pcInDrives` 分支 + 越界保护），
  而 `refreshPcFiles()` 又不清除它 → 在文件列表里点第 N 行时拿 N 去索引只有 5 个元素的磁盘数组。
  规则：一个列表只保留**一个**点击处理器，内部按当前模式分支并做边界检查。
- **Qt 视频预览：绝不要在 UI 线程解码 JPEG**。实测解码一张 1280x720 JPEG 要 **25.4ms**，
  而 `scaled()` 只要 2.3ms —— 25fps 下光解码就占满界面线程 63%，这就是"本地看就很卡"。
  解法：采集线程里把采集帧直接转成 `QImage`（用 `QImage.Format_BGR888` 免 cvtColor，
  再 `.copy()` 持有数据），UI 线程只做 `QPixmap.fromImage`（约 2ms）。
  实测 UI 线程每帧 15.9ms → 3.3ms。
- **OpenCV 摄像头采集必须把缓冲清到 1 帧**：`cv2.VideoCapture(0, cv2.CAP_DSHOW)` +
  `cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)`。默认后端会缓存好几帧，而取帧速度慢于摄像头出帧速度
  （30fps）时缓冲越积越多 → 预览永远显示几百毫秒前的画面。另外节奏要用
  「目标间隔 − 实际耗时」补睡，固定 `sleep(0.1)` 会把帧率压到约 7fps。
- **Qt 窗口里 `border: 1px solid` 会变成"白边"**：浅色主题的 `_c()['border']` 是 `#D6D6D6`。
  视频画布这类要纯色的区域直接 `background-color:#000` 且不要描边 —— 画面比例与窗口不一致时
  两侧留白会露出描边，看着就是"窗口右边有白边"（离屏 `grab()` 抓图像素实测确认）。

## 手机端 Kotlin / Android 常见坑（踩过多次）

- **设完 `requestedOrientation` 就立刻加载布局，拿到的是「旧朝向」的资源。**
  例：`enterKeyboardFullscreen()` 里 `requestedOrientation = LANDSCAPE` 之后马上
  `LayoutInflater.inflate(R.layout.page_full_keyboard, ...)`，此时 Activity 还没完成旋转，
  Configuration 仍是竖屏 → 实际加载的是 `layout/` 而不是 `layout-land/`，
  横屏下一直在用竖屏布局（表现为"横屏键盘中央按键点不到"，而改 `layout-land/` 毫无效果）。
  修法：显式用目标朝向的 Configuration 取资源 ——
  `val cfg = Configuration(resources.configuration); cfg.orientation = ORIENTATION_LANDSCAPE;`
  `LayoutInflater.from(createConfigurationContext(cfg)).inflate(R.layout.xxx, null)`
- **横屏拇指键盘做法**：每行 = 左手区 + 中央空白 + 右手区，左右各 `layout_weight=1`；
  中央**不放任何组件**，靠左手区 `marginEnd` + 右手区 `marginStart` 撑出空白
  （比塞一个透明 `<View>` 占位更符合"中间什么都不放"的要求）。
- **局部函数只能"先声明后用"**，互相调用会编译报 `Unresolved reference`。
  例：`refresh` 要调 `buildAppChips`、`buildAppChips` 的点击回调又要调 `refresh`。
  解法：`var refresh: () -> Unit = {}` 先做前向声明，在 refresh 定义处再赋值。
  （9/13 的 `showPcFileMenu` 是同一类问题的另一面：函数被放在使用点之后。）
- **同一个 View 上别重复设 `setOnItemClickListener`**：后设的会覆盖先设的，
  而清理代码往往只清 adapter 不清 listener → 点列表项时用错索引越界闪退
  （文件管理 `Index: 5, Size: 5` 就是这么来的）。一个列表只留**一个**处理器，
  内部按当前模式分支并做边界检查。
- **Java 嵌套接口不能当值赋给变量**：`val x = MediaStore.Files.FileColumns` 会报
  "Classifier 'FileColumns' does not have a companion object" —— 逐处用全限定名访问其静态常量。
- **超时式 WakeLock 必须续期**：`acquire(N)` 到点自己失效；只在 onCreate 拿一次、
  靠 onStartCommand 补锁是不可靠的（没人再次 startService 时永不触发）。
  续期间隔要明显小于超时值，且持锁期间 CPU 不休眠、Handler 能准时触发。

## 桌面端运行时（沿用）
- **Python 是系统 3.8**：`F:\Program Files\python38\python.exe`（PyQt5 5.15.11 / Qt 5.15.2）。
  跑桌面脚本一律用这个解释器；`pip install` 用 `python.exe -m pip install <pkg>`（装到系统 site-packages）。
- **内嵌网页地图用 PyQtWebEngine**：本机已装 `PyQtWebEngine==5.15.7`（清华源最高就这版，5.15.11 装不上）。
  **铁律（踩过一次，地图页长期空白就是它）**：QtWebEngine 要求在 `QApplication` 创建**之前**
  设置 `QApplication.setAttribute(Qt.AA_ShareOpenGLContexts)`（已在 `desktop/main.py` 里加好）。
  否则之后再 `from PyQt5.QtWebEngineWidgets import QWebEngineView` 会抛
  `ImportError: QtWebEngineWidgets must be imported or Qt.AA_ShareOpenGLContexts must be set before
  a QCoreApplication instance is created`；**单独 `python -c "import PyQt5.QtWebEngineWidgets"` 是能成功的**，
  所以光看"能不能 import"会误判，问题在**顺序**。
- **内嵌网页的 HTML/CSS 必须兼容 Chromium 83**（QtWebEngine 5.15.2 的 UA 实测是
  `QtWebEngine/5.15.2 Chrome/83.0.4103.122`）。踩过的坑（`desktop/livemap/map.html` 大片空白就是它）：
  · `inset:0` 是 **Chrome 87+** → Chrome 83 直接忽略，`position:fixed` 的元素会退化成按内容撑开
    （实测 `#app` 只有 665x270，视口是 1337x693）→ 必须写 `top:0;right:0;bottom:0;left:0`；
  · flex 的 `gap` 是 **Chrome 84+** → 用「相邻兄弟 margin」代替（`.row>*+*{margin-left:6px}`）。
  其它要注意的：`aspect-ratio`(88+)、`:is()/:where()`(88+)。写完务必用
  `runJavaScript` 量 `innerWidth/innerHeight` 和元素 `clientWidth/clientHeight` 对比验证。
- **抓屏必须去掉 mss 的 CAPTUREBLT**（否则"电脑投屏给手机时电脑上的鼠标一直闪"）：`mss` 的
  Windows 后端固定用 `BitBlt(SRCCOPY | CAPTUREBLT)`；CAPTUREBLT 会合成分层窗口/光标，而 Windows
  的实现是**每次抓屏先隐藏光标、抓完再显示**（Raymond Chen 原文；FFmpeg gdigrab 也为此提供
  `use_captureblt=0`）。高频抓屏（本项目推流 60fps）就把光标闪成一片。修法：`desktop/screengrab.py`
  的 `patch_mss_no_captureblt()`（必须在 `mss.mss()` **之前**调用），把 CAPTUREBLT 位抹掉。
  代价为零：实测本项目画面带/不带该标志两张图**逐像素相同**。
- **在本机调试沙箱里 QtWebEngine 的渲染进程必崩**（`renderProcessTerminated status=3 code=1`），
  `--disable-gpu` 无效、**`--no-sandbox` 才通过** → 要在本环境验证内嵌网页，必须
  `QTWEBENGINE_CHROMIUM_FLAGS="--no-sandbox" F:/Program Files/python38/python.exe ...`。
  这只是调试沙箱的限制，用户正常启动不需要。验证方式是看 `loadFinished(ok=True)`。
  另注：跑带 GUI 窗口的脚本时，Bash 调用**可能整体被 SIGTERM**、管道里的 grep 输出会丢 →
  一律用 `> 日志文件` 重定向，再单独读文件。
- **检查 Python 语法**：`cd /f/PhoneHub/desktop && "F:/Program Files/python38/python.exe" -m py_compile <file>`。
- **junction 坑**：Python `open()` 与 Windows `adb.exe` 不跟随 `C:\PhoneHub`→`F:\PhoneHub` 的 junction，
  一律用 `F:/...` 实路径；`adb install -r "F:/PhoneHub/app/build/outputs/apk/debug/app-debug.apk"`（Windows 路径形态）。
- **adb daemon 每次 Bash 调用回收**：`adb connect 192.168.3.60:5555` 与 `adb install` 必须在**同一条命令**里连完再装。

## 周边服务
- **PC 上常驻的 FTP 服务器（文件管理用）**：脚本 `F:\python_code\super_island\file_share\ftp_server.pyw`
  （pyftpdlib，`pythonw.exe` 常驻），监听 **5430**，PASV 数据口 **54300-54349**，
  凭据 `duyuzhen / 1q2w3e4r5t6y7u8i9o0p`（就写在脚本里）。虚拟根 "/" = 列出本机所有磁盘，
  **"/C:" 形式（盘符带冒号）进各盘真实目录**；支持 MLSD / RETR / STOR / DELE / RNFR+RNTO / MLST，编码 UTF-8。
  手机端 `ftpclient.kt` 是**手写**的 FTP 客户端（打包 `--offline`，commons-net 不在缓存里加不了依赖）。
  查它是谁在听：`netstat -ano | grep :5430` 拿 PID → `psutil.Process(pid).cmdline()`（wmic 被沙箱禁、PowerShell 输出抓不到）。

## 手机端崩溃怎么查（别猜）
EMUI 会吞第三方 Logcat，但 Android **DropBox** 里有完整堆栈：
`adb connect <手机>:5555` → `adb shell dumpsys dropbox --print > dump.txt` →
`grep -n "Process: com.phonehub" dump.txt` 定位后 `sed` 取上下文。
（实测拿到过 `IndexOutOfBoundsException: Index: 12, Size: 5` + 我们自己的行号，一击命中。）

## 用户偏好（协作方式）
- 手机端测试**由用户亲自做**，AI 不要跑真机自动化；PC 侧可用合成数据自验。
- 任务确认完成即止，不要冗长收尾客套。
