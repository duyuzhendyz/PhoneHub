# PhoneHub 项目长期记忆

> 详细踩坑见同目录 **`PITFALLS.md`**。本文件只放「每次动手前必须过一遍」的高频铁律。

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

### 🔴 投屏窗口用 **Tk 版**（2026-10-07 用户明确要求）
`live_window.py` 曾迁 Qt（`61d0fda`），用户不要；两版都用 Tk 版（继承 10-04 备份 + 后续修复）。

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

## 二、Git / 工作区
- 远端 `github.com/duyuzhendyz/PhoneHub.git` master，**私有**。推送 `git -c credential.helper= -c credential.helper=manager push origin master`，**成功看 `git ls-remote`**。凭据在 Windows 凭据管理器。
- 改仓库设置走 REST API（本机**没装 `gh`**）：token 取 `credential fill` 的 `password=`（40 位 PAT），`curl --ssl-no-revoke -X PATCH -H "Authorization: Bearer $TOKEN" https://api.github.com/repos/duyuzhendyz/PhoneHub -d '{"private":true}'`。**别打印 token**。Windows curl 不认 bash 路径。
- **绝不手写 `.git/packed-refs`**。**提交不用 `git add -A`**（`cs_apps/` 只本地保留），用显式路径 add。
- **工作区会被外部整目录删除** → 大改动尽早提交；恢复用 `git diff --name-only --diff-filter=D -z` 分批 `git checkout --`，**禁止 `git checkout -- .`**。
- `.workbuddy-ai` 是指向 `.workbuddy` 的 junction；已进 `.gitignore`，别删这行。
- ⚠️ **`.git/logs/HEAD` 末尾可能与 `.git/refs/heads/master` 不同步** → 查真实 HEAD 一律 `git rev-parse HEAD`，别信 `logs/HEAD` 最后一行。

## 三、构建 / 运行环境
- **gradle 必须从 `F:\PhoneHub` 跑**（`C:` 是 junction，报 `assembleDebug not found`）。Kotlin daemon 被杀加 `-Pkotlin.compiler.execution.strategy=in-process`。编译失败别连着 install。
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
