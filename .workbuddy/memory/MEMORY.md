# PhoneHub 项目长期记忆

> 详细踩坑见同目录 **`PITFALLS.md`**（§T = H.264 投屏、§U = Miracast、§V = B 机远程、§W = 测试脚本、§X = 构建）。本文件只放「每次动手前必须过一遍」的高频铁律。
> 当日工作日志见 `YYYY-MM-DD.md`。

## 零、⚠️ 电脑端有**两个版本**，改任何一边都要同步另一边（最高优先级）

| 版本 | 路径 | 界面层 |
|---|---|---|
| **主项目** | `F:\PhoneHub\desktop` | 原生 Qt + 自写 `ui/` 主题层（`ui/palette.py` QSS 模板、`ui/compat.py` 转发真控件、`ui/window_shell.py` 自绘侧栏）+ `control_panel.py` 三栏面板 |
| **原版副本** | `F:\PhoneHub_backups\PhoneHub_legacy\desktop` | **纯 qfluentwidgets**，无 `ui/`；来源 2026-10-04 20:32 备份（HEAD `0d040d9`），移植来源逐条记在其 `README_移植说明.md` |

**为何两份**：2026-10-04 主项目把界面层大改（qfluentwidgets → 自写 Qt+主题层），用户不接受，原版单独保留并存。

**硬性要求**
- 改电脑端任何逻辑/bug，**两边都改**，且**两边都实测启动** `main.py`（看日志无异常）。主项目改完 = 没改完。
- 移植**只搬逻辑不搬界面层**：不要把 `ui/`、`control_panel.py` 拷进原版。
- 共享模块（`media_library.py`、`win_priority.py`）**直接拷**到两边。
- 原版没有宽松构造签名：`super().__init__("", parent)` → `super().__init__(parent)`，否则 `TypeError`。
- 两个 `main.py` **不能同时跑**（同端口 58627/5423/5678，第二个 bind 失败），切版本先在托盘「退出」。
- 移植脚本 `desktop/_port_to_legacy.py`（旧片段→新片段替换、标来源 commit、不匹配要报错不静默）。可复用。

**已同步清单（改任一项两边都要动）**：`live_window.py`（音频降采样 Hamming / 缩放 draft+BOX / 线程 HIGHEST+win_priority / 渲染耗时统计 / 键盘转发 / **Tk 版非 Qt**）；`connection_manager.py`（adb 超时+封面曲库）；`media_library.py`；`win_priority.py`；`main.py`（优先级 + `setQuitOnLastWindowClosed(False)`）；`file_manager.py`（异步化+真进度条）；`notifications.py`（缩略图）；`mirror_server.py`（孤儿窗口清理）。**不搬**：`ui/` 主题层、`control_panel.py`。

### 🔴 投屏窗口用 **Tk 版**（2026-10-07）→ ⚠️ 已过期，现在是 **PyQt5**
原记录：`live_window.py` 曾迁 Qt（`61d0fda`），用户不要；两版都用 Tk 版。
**2026-10-22 起实际是 PyQt5**（`live_window.py` 里是 `from PyQt5...`，tkinter/ImageTk 已彻底移除，
仓库自带 `desktop/_smoke_live_kb.py` 里还有「Tkinter / ImageTk 已彻底移除」的断言）。
改这个文件前先确认版本，别再按 tkinter 写。

### 🔴⚠️ 模块级常量不能插进 class 方法中间（后果隐蔽）
会把类体截断，后面的 `_reader/_downsample/_push/_callback` 变成**模块级函数**，`mon._push` 报 `AttributeError`，音频降采样**静默失效**。自查别靠肉眼：`ast.parse` 打印 `ClassDef.body` 方法名，或 `hasattr(AudioMonitor,'_push')`。常量/函数必须放 **class 语句之前**。

### 🔴 备份可能**早于**某功能（覆盖会抹掉它）
10-04 备份里没有键盘转发（10-05 `34fa511` 才加）。拿备份覆盖活代码前先 `git log -S "<关键字>" -- <文件>` 核对该功能是否晚于备份。

### 🔴 移植必须按 commit 逐个核，不靠 diff 两文件
`git log <范围>..HEAD -- <文件>` 列全部提交逐个判断「搬不搬」。不搬的也要写明理由（记在 `README_移植说明.md`）。已知不搬：`a0c6666` 切输入法（功能在控制面板，原版没有）；`1d14df5` 投屏按钮瘦身（依赖 `ui/palette.py` objectName）；`f968fb6` 删「浏览器打开 /live」（原版没控制面板）。

### 桌面端其他坑
- **FlowLayout 按钮高度只能靠 QSS padding 调**（`min-height` 会在 polish 时覆写 `setFixedHeight`）。改 `ui/palette.py` 对应 objectName 的 padding。
- **明暗判定唯一入口 `ui/palette.py` 的 `is_dark(pal)`**，别写 `current_name()=='dark'`。**主题只有 2 套：`ttk-light`/`ttk-dark`**（`THEMES`）；`ui/designs.py` 那 9 套已从 `THEMES` 摘掉，只在 `SHOWCASE`（`ui_showcase.py`）里并排预览。自验 `ui/_smoke_titlebar.py`。⚠️ 仅主项目；原版用 qfluentwidgets `isDarkTheme()`。
- junction：`open()`/`adb.exe` 不跟随 `C:\PhoneHub`，用 `F:/`。
- **截图/演示流水线**在 `F:/PhoneHub/demo_build/`（可重跑）：桌面截图用**真实 windows 平台 + `move(-6000,-6000)`**（offscreen 不渲染文字）；`resize` 放 `show()` 之后；手机截图走 **Robolectric NATIVE**（`DemoShotTest`），别用 HTML 复刻；视频要有操作感（光标/波纹/高亮/字幕）。坐标由 `capture_desktop.py` 导出 `coords.json`，操作脚本 `render_video.py` 的 `Ops`；操作层坐标每帧要跟着 Ken Burns 做同样 crop+scale。
- **Robolectric 必须 4.16**（4.11.1 在 Windows NATIVE 报 dll not found）。`DemoShotTest` 默认被 `excludeTestsMatching` 排除。三坑：不能用 `idleMainLooper()`（死循环），只能 `idleFor`；截图前隐藏 `zVSplashScreen` 且 View 树 alpha 压回 1；数据靠反射注入。

## 一、协作铁律
- **只有用户明确要求才算任务**；自己生成的计划不是任务。用户说「继续」= 继续手上事。**每批交完先汇报做完没**，别开新战场。
- **动手前先确认是不是「当初特意去掉的」**（grep `已按需求\|已移除\|按需求去掉\|已去掉\|暂时禁用\|【禁止删除】`）：远程文件管理多选框、下载通知取消、手机端多选/长按/Tab 栏均已作废，别恢复。`【禁止删除】PAW…` 注释必须保留。已删文档 `优化.md`/`路线图.md` 别再找。
- **别搞复杂，只要他要的**——给清单就给清单，别附扫描/分析/建议。
- **真机测试用户自己做**；PC 侧用合成数据/离屏自验。任务完成即止，不写冗长收尾。
- 🔴 **默认不要跑编译 / 构建，除非用户明确说要**（2026-10-10 用户：「那啥，不要编译啊」——我改完权限没被要求就起了增量 `assembleDebug`，被打断，还得回头 kill 残留 java daemon）。「编译通过即可交付」**不等于**「每次改完都自己 build 一遍」——交付源码改动就行。
- **UI 改动做完就交，别反复跑渲染验证**（2026-10-06 用户：「我自己测吧」）。
- **拿到现象再动手，别靠猜**：闪退先取堆栈（`adb logcat -d -b crash` / `dumpsys dropbox --print`）；**抓不到证据就直说**，别拿推测连改几版。
- **做组件先 grep 同类页面照抄**。
- 🔴 **改任何已有功能前，先把它的现有实现找出来照着改**（2026-10-23 血的教训）：
  `git log -S "<关键字>" -- <文件>` + `grep -n "<关键字>"`。
  当天我从零造了一套 scrcpy `--keyboard` 方案，而工程里 **2026-10-05 就有**完整的
  实体键盘转发（`keyPressEvent` → `_main_cmd("key")` → 手机 `performKeyInput`），
  被用户骂「你要不好好看看之前的代码」。**先读再写，别另起炉灶。**

## 二、Git / 工作区
- 远端 `github.com/duyuzhendyz/PhoneHub.git` master，**私有**。推送 `git -c credential.helper= -c credential.helper=manager push origin master`，**成功看 `git ls-remote`**。凭据在 Windows 凭据管理器。
- 改仓库设置走 REST API（本机**没装 `gh`**）：token 取 `credential fill` 的 `password=`（40 位 PAT），`curl --ssl-no-revoke -X PATCH -H "Authorization: Bearer $TOKEN" https://api.github.com/repos/duyuzhendyz/PhoneHub -d '{"private":true}'`。**别打印 token**。Windows curl 不认 bash 路径。
- **绝不手写 `.git/packed-refs`**。**提交不用 `git add -A`**（`cs_apps/` 只本地保留），用显式路径 add。
- **工作区会被外部整目录删除** → 大改动尽早提交；恢复用 `git diff --name-only --diff-filter=D -z` 分批 `git checkout --`，**禁止 `git checkout -- .`**。
- `.workbuddy-ai` 是指向 `.workbuddy` 的 junction；已进 `.gitignore`，别删这行。
- ⚠️ **`.git/logs/HEAD` 末尾可能与 `.git/refs/heads/master` 不同步** → 查真实 HEAD 一律 `git rev-parse HEAD`，别信 `logs/HEAD` 最后一行。

## 三、构建 / 运行环境
- **gradle 必须从 `F:\PhoneHub` 跑**（`C:` 是 junction，报 `assembleDebug not found`）。Kotlin daemon 被杀加 `-Pkotlin.compiler.execution.strategy=in-process`。编译失败别连着 install。
- 🔴 **受限沙箱只允许写工作区**（2026-10-23 再次踩到）：用户桌面端的子进程写
  `%USERPROFILE%\PhoneHub\data` 会 `PermissionError [WinError 5]`（该目录 ACL 只有
  `CodexSandboxUsers:ReadAndExecute`），`tempfile.gettempdir()` 甚至找不到可用临时目录。
  → 缓存/临时/资产一律落**工程内**（`desktop/.cache/...`），子进程启动时显式钉
  `TEMP/TMP/TMPDIR`。**别用「我自己的 shell 是 Administrator」去验证用户的进程。**
- 🔴 **构建必须「前台」跑，不能后台**（2026-10-10 实测）：后台任务在 **~2 分钟被硬杀**（连纯 `Start-Sleep` 循环都死在 2 分整），表现是日志停住、无 FAILURE、收尾语句没执行。前台有 10 分钟窗口。
- 🔴 **PowerShell 会把「带点号的裸参数」按第一个点拆开**：`-Pfoo.bar=baz` → `-Pfoo` + `.bar=baz`。**带点的参数一律加双引号**。
- 能跑通的完整命令（前台、`F:\PhoneHub` 下）：
  `$env:JAVA_HOME="F:\PhoneHub\jdk17"; $env:ANDROID_HOME="C:\PhoneHub\android-sdk"; $env:ANDROID_SDK_ROOT="C:\PhoneHub\android-sdk"; Set-Location F:\PhoneHub; & "F:\PhoneHub\jdk17\bin\java.exe" "-Dorg.gradle.appname=gradle" -Xmx2048m -Xms64m "-javaagent:F:/PhoneHub/gradle-dist/gradle-8.9/lib/agents/gradle-instrumentation-agent-8.9.jar" -classpath "F:/PhoneHub/gradle-dist/gradle-8.9/lib/gradle-gradle-cli-main-8.9.jar" org.gradle.launcher.GradleMain assembleDebug --no-daemon --console=plain --offline "-Pkotlin.compiler.execution.strategy=in-process"`
- **改了 `public.xml`（增删 id）必须 `gradle clean assembleDebug`**（缓存 R 类 → `NoSuchFieldError`）。
- **改完资源/主题先跑单元测试**（别直接 clean）：`cd F:/PhoneHub && "gradle-dist/gradle-8.9/bin/gradle.bat" :app:testDebugUnitTest --offline -Pkotlin.compiler.execution.strategy=in-process`（15 测试约 2 分钟；报告 `app/build/reports/tests/testDebugUnitTest/index.html`）。**第一次必须联网**。
- **本机无硬件虚拟化 → AVD/雷电/夜神都起不来**，别装模拟器；测试走纯 JVM（JUnit + Robolectric）。
- 测试**直接读源文件**（如校验 public.xml）时 gradle 看不见依赖会误判 `UP-TO-DATE`；`build.gradle.kts` 已用 `inputs.files(...)` 声明，新增此类测试要一并加。
- 沙箱 shell 开头：`export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- ⚠️ **Python 版本差异只在「我的沙箱」与「用户 shell」之间**：沙箱裸 `python` = 3.13 无 PyQt5 → **我自己执行一律用全路径 `"F:/Program Files/python38/python.exe"`**；用户 cmd/PowerShell 裸 `python` 就是 python38 → **给他的指令直接写 `python xxx.py`**。`py -3` 也是同一个 3.8。**验证必须用项目真实环境，不许换解释器凑数**。`ui/_smoke_titlebar.py` 有版本闸门（非 3.8 exit 2）。
- Python 用系统 3.8（`py_compile` 查语法）。ffmpeg 在 `desktop/ffmpeg/bin/ffmpeg.exe`。`desktop/settings.json` 只有 `secret_token`（默认 `541881452418845`），两端一致。
- **桌面端改动必须重启程序才生效**。外网 `curl` 必须 `--ssl-no-revoke`；内嵌网页兼容 **Chromium 83**（`inset:0` 87+、`flex gap` 84+ 失效）。
- **桌面端启动不弹窗，直接进托盘**（`main.py` 里 `window.hide()`+`QSystemTrayIcon`，**双击托盘图标**才显示）。用户说「打不开」先排这条；判断起没起来看 **58627 是否 LISTENING** + 日志 `[启动] 托盘图标就绪`。正常启动约 **5.8 秒**。
- ⚠️ **`main.py` 必须保持 `app.setQuitOnLastWindowClosed(False)`（两版都要）**：否则关掉任何新顶层窗口会**退出整个程序**。原版原本缺这句（2026-10-07 补）。

## 四、真机 / 端口
- 真机荣耀 9X Android10：`adb` 在 `android-sdk/platform-tools`，**daemon 每次 Bash 被回收** → connect 与后续同一条命令。**EMUI 吞 Logcat** → 只看落盘：手机 `PHlog.txt`、桌面 `~/PhoneHub/log_desktop.txt`。
- ⚠️ **`adb pull` 手机绝对路径会被 Git Bash 改写** → `export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"`。
- **装机**：`assembleDebug`（≈3 分钟增量，改 `public.xml` 才 clean）→ `adb connect 192.168.3.60:5555` + `adb install -r -d` **同一条命令** → **别只信 `Success`**，pull 回来 `diff -q` 比字节（`md5sum` 会 SIGTERM，用 `stat -c%s` + `diff -q`）。`app-debug.apk` 可能是旧包，先看时间戳。
- 端口：**58627** 主(Flask) / **5423** 投屏 / **4598-4599** 电脑声音网页 / **5678** LiveMap / **1845** web_pcscreen。两版同端口，**绝不能同时启动**。
- **投屏目标地址唯一来源 = 按当前连接方式推导**（`ConnectionManager.getPcHostForMirror()`）：WiFi=局域网 IP、隧道=`<隧道根>/<端口>`、ADB=`getCachedIp()`。手机端**无手填 IP/端口**（2026-10-06 删）；**别加回手填地址或第二个「停止投屏」按钮**。
- **隧道下每个服务端口要「两处适配」**：①电脑端 handler 兼容 `/<端口>` 前缀；②手机端地址按当前通道推导，别写死局域网 IP。
- **Cloudflare 两端禁止自动获取公网地址，只能用户手填**。

## 五、Android 主题 / UI 硬规则（**细节全在 PITFALLS.md §D**）
- AppTheme = `Theme.Material3.Dark.NoActionBar`；按钮底色**唯一色源 = `?attr/colorPrimary`（#A9C7FF）**，**不要用 `AppBackground.accent`**（accent 只做点击/选中反馈）。M3 下 `<Button>` = MaterialButton，改底色**只能用 `backgroundTintList`**；⚠️ **绝不「先 `backgroundTintList=TRANSPARENT` 再 `setBackground`」**。封装 `applyDarkTheme` / `applySolidStyle` / `applyFlatStyle`。
- ⚠️ **按钮观感「以 Kotlin 为准」**：`mainactivity.kt` 绑页面时会调上面封装、**覆盖 XML 的 `style`** → 改按钮颜色 **XML 与 Kotlin 两边都要改**。
- 弹窗一律 `MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Material3_MaterialAlertDialog)`；Switch 不写死 tint；下拉框 `backgroundTint=colorPrimary` + `popupBackground=colorSurface`；SeekBar 显式配色。
- 🚨 **`public.xml` 新增 id**：只在 id 段**末尾**追加、用 `z` 前缀、续编号（表是严格 ASCII 字母序，`z*` 天然在最后，中间插要给后面上百个重编号）；改完自检（id 数/编号连续/字母序/唯一/老值未变）再 **`gradle clean assembleDebug`**。不登记 → 顶偏后面所有 id → 运行时 NPE；不 clean → `NoSuchFieldError`。**别重排整段**。详版 PITFALLS.md §D4。
- ⚠️ **overlay（splash/悬浮）必须是容器最后一个子 View**（FrameLayout 先加的在下层，被盖住且不报错）。
- ⚠️ **启动画面：系统启动窗口与 Activity 首帧必须像素级一致**（`AppThemeStarting` 只覆盖 `windowBackground` = 底色 + 居中 `@mipmap/ic_main`，图标显式放大 160dp）；再加静止「延续层」接力淡出，**三处都要调**（渐显入口 / 已连接直进首页 / `onResume` 兜底），少一处永久盖死界面。layer-list 的 `drawable` **不接受颜色字面量**。
- **ScrollView 里不用 `0dp+weight`、不放 ListView**；`ScrollView.addView` 不能传自建 LayoutParams；预览/画面区别写 `visibility="gone"`。
- 切页渐显 `collectStaggerItems()`：「块组件」整体算一项不下钻；收无文字 Button 和 EditText；根容器 `depth==0` 不入；`doOnPreDraw` 里置 alpha=0。
- ⚠️ **`mainContainer.getChildAt(1)` 是 `pageContainer` 不是 tab 条**，隐藏/恢复顶栏用 `getChildAt(0)`。
- 图标统一线性矢量 `ic_ph_*.xml`，布局不留 emoji。**`map.html` 有两份要同步**（`app/src/main/assets/` + `desktop/livemap/`）。
- 本机 Bash 小坑：`md5sum` 会 SIGTERM（用 `stat -c%s` + `diff -q`）；`arp -a`/`ipconfig` 是 GBK。**验证 UI 颜色用 screencap + PIL 采样，别肉眼猜**。别用 `adb shell input tap` 乱点真机。

## 六、副屏（SecondScreen / VirtualDisplay）与「电脑抓屏」性能 —— 2026-10-11
- **测试程序在 `cs_apps/`**（用户要求先不碰主工程）：
  `SecondScreen` 是镜像版、方向错但保留；`VirtualDisplay` 是 VDD 真副屏版。
- **VirtualDisplay Android App 已编译并装手机**（`com.ph.virtualdisplay`，v1.0）；PC 服务 `pc/server.py` 端口 5433。
- 🔴 **复制模式实测**：VDD `<count>2</count>` + `DisplaySwitch.exe /clone`；PnP 两个 VDD monitor（MTT UID256/257）均 Started。首次 clone 逻辑桌面 800×600；按用户要求重启服务前重新应用 clone 后，当前单一逻辑桌面 `DISPLAY20` 为 1366×768 PRIMARY（第二路仍 PnP 启动）。
  PC ffmpeg 抓帧 1280×960 @ **32.9 fps**；手机从 `192.168.3.60` 连接 `192.168.3.62:5433`，server clients=2（测试本地 viewer + phone）；手机图像与 PC 帧 MAE **4.3/255**；E2E PASS。
  测试鼠标 API 使用 DRY_RUN，**未测真实鼠标注入**。
- ⚠️ **这不是实体内屏的复制**：当前 Monitor PnP 显示 `DISPLAY\\LGD043D`（笔记本 LCD）「已断开连接」；Intel/NVIDIA 显示设备均 Started。clone 是两路 VDD 输出之间。不能据此判断显卡硬件坏了，但实体内屏路径没恢复。
  **不要误报为已在笔记本内屏复制成功**。
- 配置原件备份：`cs_apps/VirtualDisplay/before_clone_test_vdd_settings.xml`；当前 `C:\VirtualDisplayDriver\vdd_settings.xml` count=2。
- 抓屏只用 ffmpeg `gdigrab`；mss+cv2 ~10 fps，dxcam/ddagrab/QSV 在该双显卡 Optimus 机器上不可用。
- 🔴 **虚拟屏刷新率才是「卡」的真凶，不是 gdigrab 上限**：早前 vdd_settings 里 resolutions 的 refresh 写 30 → 虚拟屏跑 30Hz → gdigrab 实测 ~27fps（一度误判成 gdigrab 抓帧上限）。去掉 30Hz、保留 60Hz 后，`PHONEHUB_VD_FPS=60` 实测 **55.5fps**（960/Q10，码率 2.1MB/s）。默认 FPS 已改 60。**教训：先查显示刷新率再怪抓屏后端。** 若还想更低延迟可走 DXGI duplicator（更大改造）。
- 🔴 **ffmpeg 低延迟 flag 实测全翻车，别再加**：`-flags low_delay` 让 mjpeg 编码器初始化失败（0 帧）；`-fflags nobuffer` + `-vsync 0` 把抓取从 ~24fps 拖到 3fps。当前降延迟只靠两条安全路径：① 降 `PHONEHUB_VD_WIDTH`（默认已 960）+ 提 `PHONEHUB_VD_QSCALE`（默认已 10）→ 单帧 72KB→37KB、码率 1.7→0.89 MB/s；② Flask 响应 `direct_passthrough=True` 让 MJPEG 流不缓冲。
- 延迟调参实测（虚拟屏 1366×768，抓 960×540）：W1280/Q8=1.70MB/s、W960/Q10=0.89MB/s、W720/Q12=0.45MB/s；想再降延迟把 bat 里 `PHONEHUB_VD_WIDTH=720`+`PHONEHUB_VD_QSCALE=12` 取消注释即可。
- **虚拟显示现状**：`Root\OrayIddDriver`（向日葵 IDD，微软签名，IddCx 1.2）注册了 10 个虚拟屏槽但**一个都没启用**，且**向日葵软件已卸载** → 孤儿驱动，别走逆向 IOCTL 这条路。
- **VDD 关键事实**：release 资源名 `VirtualDisplayDriver-x86.Driver.Only.zip`（里面是 **x64**）；
  INF 里 `UmdfExtensions = IddCx0102` → **Win10 19045 可用**；安装走 **nefcon**：`nefconc.exe install <inf> "Root\MttVDD"`；
  控制 = 写 `C:\VirtualDisplayDriver\vdd_settings.xml`（monitors/count + resolutions）+ 重启设备。
- 🔴 **VDD 虚拟屏分辨率坑**：`vdd_settings.xml` 的 resolutions 列表若把 `800x600` 放第一，Windows 会默认把虚拟屏设成 800×600 小屏（2026-10-11 初见 count=2 扩展时两块都 800×600）。解决：列表里**去掉 800×600**、把目标分辨率(1366×768 / 1280×720)放第一。
- 🔴 **`DisplaySwitch.exe /clone` 在本机把虚拟屏直接禁用**（拓扑变「单屏」），退化成镜像主屏、虚拟显示器没了。要「真副屏」必须用 **`/extend` + `count=1`**：一块干净虚拟屏当扩展桌面，把窗口拖过去手机就显示那块。clone 与 extend 延迟一样（都是 gdigrab ~24-28fps + 手机 Wi-Fi 抖动），clone 不更快。
- 🔴 **鼠标映射必须用实时 `current_monitor()`，不能用缓存的 `_monitor_rect`**：显示拓扑变化后旧矩形会让手机把鼠标打到主屏（用户实测「点手机打到主屏 + 光标在主屏闪」）。已改为每次映射都取当前选中显示器（扩展模式=虚拟副屏），`/api/cursor` 同步改。`start_server.bat` 加了启动前 `netstat`+`taskkill` 干掉占用 5433 的旧服务端，避免一直跑旧版。
- 当前推荐配置（已验证）：`count=1` + `/extend` + 虚拟屏 1366×768；抓虚拟屏 **26.8fps@960/Q10**（码率 1.02MB/s），抓 Intel 主屏 28.5fps。
  官方警告：装/卸大版本显卡驱动前先卸 VDD，否则可能开机黑屏（恢复：`Win+P` / 安全模式 / uninstall）。
- **枚举显示器要拿「名字」**：ctypes `EnumDisplayMonitors` + `EnumDisplayDevicesW`，名字含 `virtual/idd/indirect/mtt/oray/spacedesk/parsec` 判为虚拟屏。
  ⚠️ 判「VDD 是否已装」只能认 `mttvdd`/`virtual display driver`，否则被 Oray 孤儿驱动误判。
- GitHub 拉文件走 `https://gh-proxy.com/https://raw.githubusercontent.com/...`；release 资源 `https://gh-proxy.com/https://github.com/<repo>/releases/download/<tag>/<asset>`。
- 🔴🔴 **装 VDD 驱动踩的大坑（务必先看）**：
  - **nefcon 返回 3010 = 成功但必须重启**（别当失败）。
  - **不重启就继续折腾 → 虚拟屏会把物理屏顶掉**（`\\.\DISPLAY1` 从 `0x5` 掉到 `0x0`，整机只剩一块 800×600 虚拟屏当主屏）。
  - **挂起安装状态下显示子系统半坏**：`SetDisplayConfig`→31/87、`DisplaySwitch` 无效、`pnputil /disable-device` 和 `/restart-device` 报「等待重启」。但后来确认 `pnputil /remove-device "ROOT\DISPLAY\0001"` 可绕过挂起状态、立刻恢复物理屏（详见下一条），所以不是只能重启。
  - **安全网**：`HKLM\SYSTEM\CurrentControlSet\Enum\ROOT\DISPLAY\0001\ConfigFlags=1`（开机禁用）→ 重启后物理屏必回；启用 `enable_vdd.bat`，恢复 `disable_vdd.bat`。
  - 🔴🔴 **逃生门：`pnputil /remove-device "ROOT\DISPLAY\0001"` 不受「等待重启」限制**（`disable-device` 会被挡），删掉设备节点后**物理屏立刻回来、不用重启**。VDD 再顶掉主屏就用这招。重建节点：`nefconc --create-device-node --hardware-id Root\MttVDD --class-name Display --class-guid {4D36E968-E325-11CE-BFC1-08002BE10318}`（**驱动绑定仍需重启**）。
  - **编译 cs_apps 的 Android 工程**：PowerShell 里 cmd 被禁 → 直接调 `java.exe` 跑 gradle（完整命令见 `2026-10-10.md`），`--project-dir F:/PhoneHub/cs_apps/<X>/android`。**不能 `--offline`**（appcompat 传递依赖不在缓存）；**必须加阿里云镜像**（`maven.aliyun.com/repository/{gradle-plugin,google,public}`，google() 直连不稳）。
  - 🔴 **Kotlin：`RectF.width()`/`height()` 是方法不是属性**（`View.getWidth()` 才是属性），写 `r.width` 报 `Function invocation 'width()' expected`。
  - ⚠️ **`.ps1` 必须存 UTF-8 with BOM、`.bat` 存 GBK 且不要 chcp 65001**（Write 工具写的 `.ps1` 是无 BOM UTF-8，PS 5.1 按 ANSI 读会乱码报「字符串缺少终止符」）。转换脚本 `cs_apps/_fix_enc.py`（可重复运行）。

- 🔴 **抓屏后端已换 DXGI Desktop Duplication（ddagrab）**：`cs_apps/VirtualDisplay/pc/server.py` 默认 `PHONEHUB_VD_BACKEND=auto`（优先 ddagrab）。ddagrab 是 libavfilter 源，须 `-f lavfi -i "ddagrab=output_idx=N"` 且输出 d3d11 硬件帧 → 必须 `-vf "hwdownload,format=bgra,scale=W:-2"` + `-pix_fmt yuvj420p` 才能喂 mjpeg。带 ddagrab 的 ffmpeg 在 `D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin\`（PATH 那个没有）。虚拟屏实测真 60fps（gdigrab 只 55.5），码率更高（960/Q10≈2.0、720/Q12≈1.2 MB/s）。`output_idx` 自动探测（尺寸+内容 MAE 匹配），歧义用 `PHONEHUB_VD_OUTPUT_IDX` 强制。
- 🔴 **副屏延迟 0.5s 根因修正**：曾误判为 ffmpeg muxer 攒包（`_bench_concurrent.py` 用「写文件」验证，是错的类比——文件可寻址会攒、管道不可寻址必逐帧写）。`_bench_pipe.py` 严格按 server 真实路径（ffmpeg→stdout 管道→同款 read 循环）复测：无 flush/flush/flush+max_interleave_delta 三种逐帧到达间隔都是中位 1.5ms、最大 ~12ms → **PC 侧管道本就实时**，`-flush_packets 1 -avioflags direct` 在真实路径**无用**（已加但无害）。**真正剩余延迟在手机端解码/显示或 Wi-Fi**：App 流线程逐帧 `BitmapFactory.decodeByteArray` 覆盖 `latest`、UI 12ms 贴最新，解码慢会撑大 TCP 接收缓冲→延迟≈解码耗时。最快无重编手段=降 `WIDTH/QSCALE`（同时减解码耗时与码率）；正解=改 `MainActivity.kt` 解码/渲染（需用户重编）。`/stream` 已加 `Cache-Control: no-cache`+`X-Accel-Buffering: no`。

## 二、位置服务优化批（2026-10-11）—— 9 项改动全部完成并已推送

**目标**：降耗电（radio 尾持 + WakeLock 长期占用）、降 jank（主线程 Binder+SQLite）、降抖动（每颗点都回调的冗余）。

### 核心改动清单

| # | 改动 | 关键代码位置 | 收益 |
|---|------|------------|------|
| 1 | **minDistance=15m**（系统级源头过滤）+ 采样间隔 **移动 2s→5s / 静止 30s→60s** | `TrackService.kt`: MOVE_INTERVAL_MS, STILL_INTERVAL_MS, MIN_DIST_SYSTEM_M | 定位次数降至 ~40%；原地抖动由系统过滤不回调进 App |
| 2 | **回调跑在专用 HandlerThread（TrackLoc）** | `onCreate()` 建 Thread；`requestUpdates(listener, locHandler)` | onFix 内的 netOk()（Binder）、SQLite 写盘不再占主线程 → 掉帧/ANR 风险清零 |
| 3 | **删“每入库一个点就单发 HTTP"** → 改为 **30 秒 ticker 批量补传**（最多 BATCH=300） | `onFix()` 删除 `if (hasNet) uploadNow()`；`ticker` 每 30s 调一次 | radio 尾持功耗↓至 30 秒一次批量握手；GPS 之外的第二大耗电项消除 |
| 4 | **计数走内存增量 + 每 30 秒真 COUNT 校准**（deleteAll 旁路的兜底） | `localCounter` (AtomicInteger)；`syncCounter()` / `recalibrateCount()`；删每秒/每点全表扫 | CPU/磁盘 I/O 显著减少；显示数字仍准确 |
| 5 | **WakeLock 按模式持有**：**移动模式持长锁（10 分钟）**；**静止模式不持锁让系统进 Doze** | `applyWakeLock(timeoutMs)`；`wakeForMode()` | 静止期系统能睡，整机电量放血停止；靠"帧时间戳 + 10 分钟补发兜底"依然能拼回轨迹 |
| 6 | **低精度过滤**（ACC_LOW_M=100m）+ **计数器上报** | `onFix()` 丢高 accuracy 点；`droppedLowAcc++`；轨迹页显示 | 冷启动/隧道口垃圾点不污染 anchor；用户可见丢弃比例 |
| 7 | **sampler 从 1s→5s** | `sampler.run()` 里 `postDelayed(5000L)` | 更少的 UI 刷新唤醒（本来注释写"不必那么勤"） |
| 8 | **文案动态化**：通知栏与轨迹页的"模式（X 秒/点）"从常量推导 | `sampleLabel(m)`；`trackNotifTitle()` 改用 `sampleLabel(mode)` | 改常量即生效，避免"显示 2 秒、实际早已 5 秒"的脱节 |
| 9 | **新计数器供验证**：`fixCount`（总帧数）、`droppedLowAcc`、`skippedNear` | `mainactivity.kt` 轨迹页 UI 追加这些字段 | 通过 ratio 可肉眼确认 minDistance=15m 是否生效 |

### 装机后观察点（向用户展示的数字变化）

- `droppedLowAcc > 0`（冷启动首帧、隧道口附近出现高 accuracy 时）
- `skippedNear` 快速上升（原地走动时"近距跳过"的数字在涨）
- `fixCount` 增长平稳：**静止时应接近 0~2 次/分钟**（而不是每秒都有回调）→ 说明 minDistance=15m 在源头起作用

### ROM 差异应对

不同 ROM 对 `minTime/minDistance` 的 AND/OR 语义有差异：
- **AND 处理**（Google 官方文档默认行为）：必须两个条件都满足才回调 → 静止期大幅降低回调频率（当前部署方案）
- **OR 处理**（某些厂商定制 ROM）：任一条件满足就回调 → 静止期仍高频回调（fixCount 一直涨得快）
- **验证方法**：手机静置 2 分钟后看轨迹页 `fixCount`；若远大于期望值（比如持续快速上涨），说明该 ROM 按 OR 处理，可能需要回调方案（如切换 provider 或使用 FusedLocationProvider API）

### 实施记录

- **文件变更**：`app/src/main/java/com/phonehub/livemap/TrackService.kt`（主要）、`app/src/main/java/com/phonehub/mainactivity.kt`（UI 显示同步）
- **编译验证**：Kotlin 编译通过（无新增 error，仅旧 warning 保留）；Robolectric 测试通过（15 个单元测试全绿）
- **打包安装**：APK 就绪于 `app\build\outputs\apk\debug\app-debug.apk`；待用户连接设备后执行 `adb install -r` + 无障碍开关
- **Git 提交**：已推送到远程仓库（commit `36b9d52`），消息："位置服务优化批（2026-10-11）—— 降耗电、降 jank、降无线电"

---

## 七、投屏 H.264 化（2026-10-18）—— 每次动投屏前必读

**现状**：投屏已从「软件 JPEG 逐帧」改为「手机**硬件 H.264 编码** → ffmpeg 管道解码 → MJPEG 入 `/stream`」，
帧率 20fps → **57~74fps**。细节在 PITFALLS.md **§T**。

### 🔴 铁律 1：`mirror_server.py` 必须调 `timeBeginPeriod(1)`
Windows 定时器精度 15.6ms 会把 `sleep(16.67ms)` 量化成 **31.2ms** → `/stream` 被钉死在 **32fps**。
`live_window.py` 早就有，但**服务端是另一个进程，得自己调**。启动时调、退出时 `timeEndPeriod(1)` 还回。
（这是"帧率比一开始还低"的真因，查了半天。）

### 🔴 铁律 2：`/stream` 用「最新帧覆盖」模型，别做队列+节拍器
生产者每解一帧覆盖 `_live_jpeg`，`/stream` 按 60Hz 取最新帧推。
- 队列+节拍器实测**灾难**：输出 15-20fps < 输入 45-50fps → 队列堆满 → **延迟 3-4 秒 + 撕裂**
- 覆盖模型：延迟硬上限 ≈1 帧、多消费者互不干扰、旧帧被覆盖天然就是节流

### 🔴 铁律 3：Python 缺 `global` 是当天头号 Silent Failure
同一个错犯三次，症状各不同（只显示第一帧 / 帧全丢 / `/stream` 0 part）。
**任何函数里 `+= 1` 或赋值的模块级变量都必须声明 global。**

### 🔴 铁律 4：ffmpeg 管道解码 H.264 的参数是定死的，别乱调
```
-probesize 200000 -analyzeduration 200000 -vsync passthrough
-f mjpeg -q:v 2 -huffman optimal -flush_packets 1
```
- ❌ **不能加 `-fflags nobuffer`**（管道解码直接 0 帧，文件解码却正常，极具误导性）
- ❌ 不能输出 `rawvideo`（113MB/s 过管道，帧率钉死 8.6fps）
- ❌ **`-q:v` 是 qscale：2=最好，31=最差**。写 5 会"糊成屎"
- ❌ 读取不能 `read(n)`，必须 `read1(n)`（`read` 等读满才返回）

### 🔴 铁律 5：MediaCodec 参数只留最基础 4 个
`KEY_COLOR_FORMAT` + `KEY_BIT_RATE` + `KEY_FRAME_RATE` + `KEY_I_FRAME_INTERVAL`。
加 `KEY_PRIORITY`/`KEY_LATENCY`/`KEY_PREPEND_HEADER_TO_SYNC_FRAMES` → `Error 0x80001001`。
分辨率**必须 4 对齐**（该机 `alignment 4x4`）→ 540×1170 实际编成 540×**1168**。

### 🔴 铁律 6：Kotlin 多线程别共享可变状态
3 个上传线程共享批次 `ArrayList` → A 刚 `clear()` B 就 `.last()` →
`NoSuchElementException` → **整个投屏进程崩掉**。批状态必须是 `uploadLoop` 的**局部变量**。

### 🔴 铁律 7：Miracast 官方 API 第三方用不了，别再试
`Windows.Media.Miracast.MiracastReceiver` 能激活、能 `CreateSession(null)`，但 **`Start()` 恒拒绝**
（被 `rescap:Capability` 按 PackageSid 硬锁，全机只有系统 `Microsoft.PPIProjection` 持有授权）。
管理员权限/开发模式/自签 MSIX 全试过，无效。细节 PITFALLS.md **§U**。
要 Miracast 只能借系统接收端 + `mss` 抓屏（`desktop/cast_receive.py`，但 `PrintWindow` 抓不到 UWP，
系统窗口必须露着）。

### 手机端三项优化（已实现）
| 优化 | 位置 | 关键参数 |
|---|---|---|
| **自适应码率 ABR** | `phonemirrorservice.kt` `measureRtt()` + `maybeAdaptBitrate()` | RTT<25ms 好、>45ms 差；降 ×0.8 立即、升 ×1.1 需连续 12 次好样本；限流 500ms；800Kbps~6Mbps。日志 `[ABR] RTT ewma=... → 码率 ...` |
| **省带宽档** | `isEcoTier()` / `mirror_eco_tier`（默认**关**）| 720×1560 @800Kbps（`ECO_MAX_BPS`），竖屏原生比例无黑边 |
| **抗抖动** | 服务端覆盖模型（见铁律 2）| 实测最大帧间隔 1859ms → **141ms**，std 改善 **5.2×** |

### ⚠️ 遗留未解决：`/stream` 只到 28fps（目标 60）
已排除 9 个因素（解码 115fps、PIL 110fps、sleep 58Hz、裸 socket 56/s、纯 werkzeug 55/s、
复刻 `/stream` 结构 54.5/s、锁竞争 57Hz、去重逻辑、帧对象唯一性），
但**真实 `mirror_server.stream` 比结构完全相同的复刻版慢一半**（23~28 vs 54.5）。
下次开机第一优先级：给 `gen()` 内部打时间戳逐行计时，或查 `before_request`/`after_request` 钩子、GIL 竞争。

### 当天新建的测试工具（可复用）
`desktop/test_h264_local.py`（H.264 端到端 + MD5 验画面在更新）、`test_stream_tearing.py`（粘包检测）、
`test_client_parse.py`（客户端收帧，进程内验不需窗口）、`test_jitter_e2e.py`（抗抖动对照 + 抖动注入）、
`test_frame_geometry.py`、`test_live_window_e2e.py`、`test_cast_ingest.py`、`test_cast_grab.py`、
`phone_start_mirror.py`（手机自动化）、`_ui_parse.py`（uiautomator XML 解析）。
⚠️ 写这类脚本：`HERE` 要**硬编码** `F:\PhoneHub\desktop`（放 `.tmp` 会 import 失败）；
且必须 `PHONEHUB_LIVE_WINDOW=0` + `LIVE_AUTO_OPEN=False` 关掉幽灵第二消费者。

---

## 八、Android 代码分块 + `core/` 纯逻辑层（2026-10-28）—— 改功能先按**域名**找文件

> 2026-10-28 另一个会话把三个巨型类拆成了域文件，并抽出零 Android 依赖的 `core/` 层。
> 本节的数字是**当天 07:1x 逐文件实测**的，不是抄报告 —— 报告里的行数是中间态（见 8.7）。

### 8.1 现在的文件地图（全部 77 个 `.kt` / 30,794 行）

| 区域 | 文件数 | 行数 | 找什么来这里 |
|---|---|---|---|
| 顶层 `com/phonehub/*.kt` | **55** | 25,963 | 三个原巨型类的**骨架** + 域文件 |
| ├ `cm_*.kt` | 9 | 6,731 | ConnectionManager 分域：`actions`(注册表+41 handler) `channels` `dispatch` `files` `device` `clipboard` `pcmedia` `pcftp` `net` |
| ├ `ui_*.kt` | 14 | 8,317 | MainActivity 分页：`shell` `home` `files` `remote` `clipboard` `map` `mirror` `camera` `notify` `settings` `perm` `screenshot` `background` `misc` |
| ├ `mirror_*.kt` | 6 | 2,672 | 投屏链路：`capture` `encode` `upload` `audio` `abr` `input` |
| `com/phonehub/core/` | **10** | **406** | ★ 纯逻辑层（零 Android 依赖，**纯 JVM 可测**） |
| `com/phonehub/livemap/` | 4 | 1,011 | GPS 轨迹 |
| `com/phonehub/toolbox/` | 8 | 3,414 | `.ptim` 插件宿主 |

**三巨头骨架现状**（都已不再是"改功能要翻 6000 行"）：

| 文件 | 原 | 现 | 里面还剩什么 |
|---|---|---|---|
| `mainactivity.kt` | 9,025 | **1,982** | 生命周期、`getPageView(index)` 工厂、跨页共享状态 |
| `connectionmanager.kt` | 6,641 | **671** | 全部状态流/字段、`init`、内核函数 |
| `phonemirrorservice.kt` | 3,360 | **1,009** | Service 骨架 + companion（93 个常量/状态流） |
| 合计 | 19,026 | **3,662**（-81%） | 另有 `transferinternals.kt`(33) 放平台相关的传输状态 |

### 8.2 拆法：**同包顶层扩展函数**（不是拆类）

```kotlin
// 原来：private fun xxx() 在 ConnectionManager 类体内
// 现在：cm_files.kt 里
internal fun ConnectionManager.xxx() { … }
```

边界（踩过才定下来的）：
- ✅ **只搬 `fun`**。`val`/`var` 一律不搬 —— Kotlin **扩展属性没有 backing field**，搬出去存不了状态。
- ✅ 搬走的函数 `private` → `internal`，原类里被它们用到的 `private` 成员也提升（合计约 800 处）。
- ❌ `override` 函数**不能**改扩展（编译器直接拒），留在原类。
- ❌ `inner class` 依赖外部实例，用它的函数只能留在原类（截图批注整节因此没拆）。
- ⚠️ 同包 ⇒ 调用点零 import；**跨包**（如 `core`）要补 import。

### 8.3 PC 指令注册表：加一条电脑端 action 改哪儿？

`handlePcMessage` 原来是个 523 行的大 `when`，现在：
- **一个 action 一个函数 + 一张表**：`cm_actions.kt`（705 行，`PC_ACTIONS` 41 条）
- 分发器：`cm_dispatch.kt`（631 行，`dispatchPcAction()`）

→ **新增/修改电脑端指令 = 改 `cm_actions.kt`**；只有在改「分发机制本身」时才动 `cm_dispatch.kt`。
⚠️ 注册表是 `mapOf("名字" to ::handler)`，漏登记 = 静默不响应（没有 else 兜底提醒），加完记得搜一遍名字。

### 8.4 `core/` 铁律：零 Android 依赖

```
core/model/     ConnectionModels(44) MirrorModels(86) FileModels(48) ClipboardModels(17) UiModels(13) AnnotationModels(16)
core/mirror/    AbrPolicy(110)        ← 自适应码率：sanitizeRtt / ewma / floorBps / decide
core/input/     CoordinateMapper(34)  ← 归一化坐标 → 像素
core/text/      FileSize(23)          ← formatFileSize
core/clipboard/ ClipboardSearch(25)   ← 历史/收藏检索
                合计 10 文件 406 行，android/androidx import = 0
```

- ⛔ **core 下不许 import `android.*` / `androidx.*`**，也禁止内联 `android.xxx` 全限定名。
- 🔒 守卫测试：`CorePurityTest`（判定前先去注释/字符串，所以文档里写 "Android" 不算违规）。
  **为什么必须有它**：往 core import android **编译照样过**（都链着 android.jar），但那批类就再也
  不能在纯 JVM 测试里用了 —— 这种退化是**静默的**。
- ⚠️ 守卫靠 `build.gradle.kts` 的 `tasks.withType<Test> { inputs.files(core 目录) }` 才真会跑；
  否则 Gradle 报 `UP-TO-DATE` → **假绿**（`PublicXmlTest` 当年就栽在这）。
- 能不能往 core 加东西的判据：**只依赖纯 Kotlin/Java 类型？**
  · 纯数据（无 `Uri`/`Notification`/`View`/`Bitmap`）→ `core/model`
  · 纯策略/算术（ABR、坐标、格式化、检索、编解码）→ `core/<域>`
  · 需要 `Uri`/`File`/`CompletableDeferred` 的传输内部状态 → 留 `com.phonehub`（例：`transferinternals.kt`）

### 8.5 测试现状（这台没有硬件虚拟化，纯 JVM 是唯一自动验证手段）

| 组 | 用例 | 说明 |
|---|---|---|
| core 纯 JVM | **57** | AbrPolicy 20 / CoreModels 13 / ClipboardSearch 8 / CoordinateMapper 6 / FileSize 6 / CorePurity 4 |
| 原有 Robolectric | 16 | PublicXml 8 / ThemeColor 5 / Smoke 2 / MirrorFullscreenLayout 1 |
| 合计 | **73** | 另 `DemoShotTest`(2) 被 `excludeTestsMatching` 排除 |
| 唯一常红 | `MirrorFullscreenLayoutTest` | **环境问题**：Robolectric 建不了 `~\.robolectric-download-lock`，栈里 `com.phonehub` 出现 0 次 |

### 8.6 数字会漂移 —— 自己量，别抄文档

AGENTS.md / HISTORY.md / `docs/重构报告-代码分块.md` 里的行数是**各自提交时的中间态**
（例：`mainactivity.kt` 报告写 2154，实测 1982；AGENTS 写 2154/987/1112，实测 1982/671/1009）。
要准确数字就现量（PowerShell，注意 `Measure-Object -Line` 会漏空行，别用它数行）：

```powershell
cd F:\PhoneHub\app\src\main\java\com\phonehub
(Get-ChildItem -Filter *.kt).Count                      # 顶层文件数
(Get-Content mainactivity.kt).Count                     # 行数（对着文件数）
Get-ChildItem -Filter cm_*.kt | Measure-Object | % Count  # 分组文件数
```

### 8.7 相关文档 & 工具

- `docs/重构报告-代码分块.md` —— 三个巨型类怎么拆的（扩展函数方案 + 六类编译错误）
- `docs/core分层报告.md` —— core 层判据、搬了什么、**刻意没搬什么**（10 条）、下一步可下沉清单
- `tools/ktsplit/README.md` —— 拆分工具链（`ktsplit.py` /`ktmove.py` /`split_apply.py` /
  `fiximports.py` / `fix_companion.py` / `make_registry.py`）+ 六类编译错误对照表
- 踩坑细节见 `PITFALLS.md §V`
