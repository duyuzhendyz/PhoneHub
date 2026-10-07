# PhoneHub 项目长期记忆（精简版）

> 详细踩坑记录见同目录 **`PITFALLS.md`**（音频/隧道、UI 细节、public.xml、splash、反射、真机调试）。
> 本文件只放「每次动手都必须先过一遍」的高频铁律。

## 一、协作铁律（最高优先级）
- **只有用户明确要求才算任务**；自己生成的计划 ⬜ 不是任务。用户说「继续」= 继续手上事。**每批交办做完先汇报做完没**，别开新战场。
- **动手前先确认是不是「当初特意去掉的」**（grep `已按需求\|已移除\|按需求去掉\|已去掉\|暂时禁用\|【禁止删除】`）：远程文件管理多选框、下载通知取消系列、手机端多选/长按/Tab 栏均已作废/移除，别擅自恢复。`【禁止删除】PAW…` 注释必须保留。已删文档（`优化.md`/`路线图.md`）别再找。
- **别搞复杂，只要他要的**——给清单就给清单，别附扫描/分析/建议。
- **真机测试用户自己做**；PC 侧用合成数据/离屏自验。任务完成即止，不写冗长收尾。
- **UI 改动做完就交，别自己反复跑渲染验证**（2026-10-06 用户明确：「我自己测吧，你不用帮我测试UI了」）。编译通过即可交付。
- **拿到现象再动手，别靠猜**：遇到「还是 / 依旧」类反馈，先问清具体现象；闪退先取堆栈（`adb logcat -d -b crash` / `dumpsys dropbox --print`）；**抓不到证据就直说抓不到**，别拿推测当结论连续改几版。
- **做组件先 grep 同类页面照抄**，别自己发明方案。

## 二、Git / 工作区
- 远端 `github.com/duyuzhendyz/PhoneHub.git` master，**仓库已私有**（2026-09-26）。推送：`git -c credential.helper= -c credential.helper=manager push origin master`；**成功一律看 `git ls-remote`**（私有仓库下不带 helper 会卡住等密码）。凭据在 Windows 凭据管理器。
- 改仓库设置走 REST API（本机**没装 `gh`**）：token 从 `credential fill` 返回的 `password=`（40 位 PAT）取，`curl --ssl-no-revoke -X PATCH -H "Authorization: Bearer $TOKEN" https://api.github.com/repos/duyuzhendyz/PhoneHub -d '{"private":true}'`。**别打印 token**。Windows curl 不认 bash 路径（`-o /c/...` 会写歪）。
- **绝不要手写 `.git/packed-refs`**（`\n`→`\r\n` 会毁掉全部引用）。**提交不用 `git add -A`**：`cs_apps/` 只本地保留（未跟踪），用显式路径 add。
- **工作区会被外部整目录删除**（非我删）→ 大改动尽早提交；恢复用 `git diff --name-only --diff-filter=D -z` 分批 `git checkout --`，**禁止 `git checkout -- .`**。
- `.workbuddy-ai` 是指向 `.workbuddy` 的 junction；`.workbuddy-ai/` 已进 `.gitignore`，别删这行。

## 三、构建 / 运行环境
- **gradle 必须从 `F:\PhoneHub` 跑**（`C:\PhoneHub` 是 junction，报 `assembleDebug not found`）。Kotlin daemon 被杀 → 加 `-Pkotlin.compiler.execution.strategy=in-process`（必须 `-P`）；编译失败别连着 install。
- **改了 `public.xml`（增删 id）必须 `gradle clean assembleDebug`**（增量编译缓存 R 类 → `NoSuchFieldError`）。
  💡 但**校验**不用 clean —— 跑 `:app:testDebugUnitTest`（见下）秒级出结果，2-3 分钟 vs clean 的 30 分钟。
- 💡💡 **改完资源/主题先跑单元测试，别直接 clean assembleDebug**（2026-10-05 建）：
  ```
  cd F:/PhoneHub && "gradle-dist/gradle-8.9/bin/gradle.bat" :app:testDebugUnitTest --offline -Pkotlin.compiler.execution.strategy=in-process
  ```
  15 个测试约 2 分钟（这台 i5-4210U 上），报告 `app/build/reports/tests/testDebugUnitTest/index.html`。
  覆盖 `public.xml` 五项自检 + 深色主题关键值。**第一次必须联网**（依赖不在离线缓存里），之后 `--offline` 即可。
  ⚠️ **本机无硬件虚拟化（i5-4210U 无 VT-x）→ 官方 AVD / 雷电 / 夜神全部起不来，别再考虑装模拟器**，
  测试一律走纯 JVM（JUnit + Robolectric）。
  ⚠️ 若测试**直接读取源文件**（如校验 public.xml），gradle 看不见这个依赖，会误判 UP-TO-DATE
  导致**测试根本不跑却报 BUILD SUCCESSFUL**（实测踩过）。`build.gradle.kts` 里已用
  `tasks.withType<Test>().configureEach { inputs.files(...) }` 声明，新增此类测试时**必须一并加进去**。
- 沙箱 shell 开头：`export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- ⚠️⚠️ **Python 版本差异只存在于「我的沙箱」和「用户的 shell」之间**（2026-10-07 用户纠正）：
  - **我的沙箱**：PATH 被 WorkBuddy 插了它自带的 python 到最前面 → **裸 `python` = 3.13，没装 PyQt5**，
    跑 GUI 必然 `ModuleNotFoundError: No module named 'PyQt5'`。
    → **我自己执行脚本一律写全路径：`"F:/Program Files/python38/python.exe" xxx.py`。**
  - **用户的 cmd / PowerShell**：裸 `python` **就是** `F:\Program Files\python38`（注册表 3.8 装在这）。
    → **给用户写的操作指令可以直接用 `python xxx.py`，别塞一堆全路径**（那是我环境的问题，不是他的）。
  - `py -3` 指向的也是同一个 python38（`py -0` 只有 3.8 + Astral 3.12），与绝对路径是同一解释器。
  - 2026-10-05 我拿裸 `python` 跑失败后自己换成 `py -3` 就当结论汇报，被当场揪出环境不对
    —— **验证必须用项目真实环境，不许「换个能跑的解释器」凑数**。
  - `desktop/ui/_smoke_titlebar.py` 开头有**版本闸门**：非 3.8 直接 exit 2 并提示正确命令。
- **Python 用系统 3.8**：`F:/Program Files/python38/python.exe`，`py_compile` 查语法。ffmpeg 在 `desktop/ffmpeg/bin/ffmpeg.exe`。`desktop/settings.json` 只有 `secret_token`（默认 `541881452418845`），两端一致。
- **桌面端改动必须重启程序才生效**。外网 `curl` 必须 `--ssl-no-revoke`；内嵌网页兼容 **Chromium 83**（`inset:0` 87+ / `flex gap` 84+ 失效）。
- ⚠️ **桌面端启动后不弹窗口，直接进系统托盘**（`main.py` 里 `window.hide()` + `QSystemTrayIcon`，**双击托盘图标**才显示主窗口）。
  用户说「程序打不开」时先排除这一条 —— 很可能只是没找托盘图标。判断真有没有起来看 **58627 是否 LISTENING** + 日志有没有 `[启动] 托盘图标就绪`。
  正常启动约 **5.8 秒**（日志里 `[启动] QApplication … | MainWindow … | 合计 …` 会写耗时）；明显变慢就是机器被别的进程占满了。
- ⚠️ **`main.py` 必须保持 `app.setQuitOnLastWindowClosed(False)`**：程序是托盘常驻的，
  主窗口启动就 hide()，所以**任何新加的顶层窗口都可能是"唯一可见窗口"** ——
  不关这个开关，用户一关那个窗口就会**退出整个程序**（2026-10-07 加控制面板时踩到，
  表现为"关掉面板后程序就没法用了"+ `RuntimeError: cannot schedule new futures after shutdown`）。
- ⚠️ **`FlowLayout` 里的按钮，高度只能靠 QSS 的 padding 调**：`_do_layout()` 按 `item.sizeHint()` 直接 `setGeometry`，而 QSS 的 `min-height` 会在 polish 时覆写 `setMinimumHeight/setFixedHeight`（实测设 27 仍渲染 21）。想改高度就改 `ui/palette.py` 里对应 objectName 的 padding（如 `QPushButton#flat`）。
- ⚠️ **桌面端明暗判定只有一个入口：`ui/palette.py` 的 `is_dark(pal=None)`**（按 `window` 底色亮度 `_luma <= 140`）。
  **绝对不要再写 `current_name() == 'dark'` 或 `'light' in get_theme()`** —— 主题键是 `ttk-light`/`ttk-dark`
  外加 win11/macos/m3/shadcn/github/vscode/nord/linear/aero 共 10 套，那些判断对 `ttk-dark` 都**恒为假**，
  曾导致深色主题下标题栏一直是白底黑字（2026-10-05 修）。自验跑 `desktop/ui/_smoke_titlebar.py`（离屏，DWM 真调用）。
- junction 坑：`open()` / `adb.exe` 不跟随 `C:\PhoneHub`，用 `F:/`。
- 💡 **截图 / 演示视频流水线**在 `F:/PhoneHub/demo_build/`（2026-10-06 建，可重跑）。
  铁律：①桌面端截图必须用**真实 windows 平台 + `move(-6000,-6000)`**，
  `QT_QPA_PLATFORM=offscreen` 下**文字完全不渲染**（只剩图标和边框）；
  ②窗口 `resize` 要放在 `show()` **之后**，否则被 1366x768 屏幕压到工作区大小；
  ③**手机端截图一律走 Robolectric NATIVE 真实渲染**（`DemoShotTest`，见下），
  不要再用 HTML 复刻 —— 用户明确说过"和真实画面一点也配不上"；
  ④演示视频必须有**操作感**（光标移动 / 点击波纹 / 控件高亮 / 随操作切换的字幕），
  纯截图配缩放会被当成"堆图片"。控件坐标由 `capture_desktop.py` 导出到 `coords.json`
  （Qt 的 `mapTo` 自己报，别肉眼估），操作脚本见 `render_video.py` 的 `Ops` 类。
  ⚠️ 操作层坐标是「内容坐标系」，每帧必须跟着 Ken Burns 做同样的 crop+scale，否则光标错位。
- ⚠️ **Robolectric 必须是 4.16**（4.11.1 在 Windows 上开 NATIVE 会报 native dll not found；
  只覆盖 nativeruntime-dist-compat 到 1.0.19 会因 JNI 不匹配让测试进程直接崩 0xC0000409）。
  `DemoShotTest` 已默认被 `excludeTestsMatching` 排除，要生成素材时注释掉那行。
  **三个必踩坑**：①不能用 `idleMainLooper()`（自我投递任务 → 死循环），只能 `idleFor(固定时长)`；
  ②截图前必须隐藏 `zVSplashScreen` 并把整棵 View 树 alpha 压回 1；③数据全靠反射注入
  （连接状态写 `ConnectionManager` 的私有 StateFlow，投屏画面反射拿 `mirrorImageView`）。
  细节见 `2026-10-06.md`。

## 四、真机 / 端口
- 真机荣耀 9X Android10：`adb` 在 `android-sdk/platform-tools`，**daemon 每次 Bash 被回收** → connect 与后续同一条命令。**EMUI 吞 Logcat** → 只看落盘：手机 `PHlog.txt`、桌面 `~/PhoneHub/log_desktop.txt`。
- ⚠️ **`adb pull` 手机上的绝对路径会被 Git Bash 改写**（`/data/app/...` → `C:/Users/.../data/app/...`，报
  `failed to stat remote object`）。必须 `export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"`。
- **装机流程**：`assembleDebug`（≈3 分钟增量；**改了 public.xml 才需要 clean**）→ `adb connect 192.168.3.60:5555`
  + `adb install -r -d` 同一条命令 → **别只信 `Success`**，`adb pull` 回来 `diff -q` 比字节（本机 `md5sum` 会 SIGTERM，用 `stat -c%s` + `diff -q`）。
  ⚠️ `app-debug.apk` 可能是几天前的旧包，装机前先看时间戳。
- 端口：**58627** 主(Flask) / **5423** 投屏 / **4598-4599** 电脑声音网页 / **5678** LiveMap / **1845** web_pcscreen。
- **投屏目标地址只有一个来源：按当前连接方式自动推导**（`ConnectionManager.getPcHostForMirror()`）——
  WiFi=局域网 IP、隧道=隧道根（服务拼 `<隧道根>/<端口>`）、ADB=`getCachedIp()` 缓存的局域网 IP。
  **手机端不再有手填 IP/端口**（2026-10-06 删）；`PhoneHubMirrorService` 也只认 intent 传入的地址
  （原来会被已保存的电脑列表盖掉，多 PC 扇出早已 CUT）。**别再加回手填地址或第二个"停止投屏"按钮。**
- **隧道下每个服务端口都要「两处适配」**：①电脑端 handler 兼容 `/<端口>` 前缀；②手机端地址按当前通道推导（PAW → `<隧道根>/<端口>`、ADB → `127.0.0.1:<端口>`、WiFi → `<电脑IP>:<端口>`），别写死局域网 IP。
- **Cloudflare 两端禁止自动获取公网地址，只能用户手填**。

## 五、Android 主题 / UI 硬规则（详版见 PITFALLS.md §D）
- AppTheme = `Theme.Material3.Dark.NoActionBar`；按钮底色**唯一色源 = `?attr/colorPrimary`（#A9C7FF）**，**不要用 `AppBackground.accent`**（accent 只做点击/选中反馈）。
- M3 下 `<Button>` = MaterialButton，改底色**只能用 `backgroundTintList`**；⚠️ **绝不「先 `backgroundTintList=TRANSPARENT` 再 `setBackground`」**（背景整片消失、只剩一行字）。封装：`applyDarkTheme(primary)`（实心）/ `applySolidStyle()`（自定义两色）/ `applyFlatStyle()`（文字按钮：透明底+强调色字+无描边，2026-10-06 加）。
- ⚠️ **按钮观感「以 Kotlin 为准」**：`mainactivity.kt` 绑页面时会对按钮调上面那几个封装（按角色 tag 存起来，好跟随设置页取色器实时刷新），**会覆盖 XML 里的 `style`**。所以改按钮颜色/实心与否，**XML 与 Kotlin 两边都要改**，只改一边等于没改（首帧用 XML、随后被 Kotlin 覆盖，看起来「改了没反应」）。查法：`grep -n "applyDarkTheme\|applyFlatStyle" mainactivity.kt`。
- 弹窗一律 `MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Material3_MaterialAlertDialog)`。Switch 不写死 `thumbTint`/`trackTint`。下拉框 `backgroundTint=colorPrimary` + `popupBackground=colorSurface`。SeekBar 必须显式配色。
- **新增 id 的正确流程**（2026-10-04 定，**务必照做**）：⚠️ id 段**不保证「z 前缀都在末尾」**
  —— 可能已有 `zSetup*` 之类占着靠后的编号，「z 前缀天然排最后」这个想当然的认知会让编号顶乱、
  甚至造成 id 值重复（2026-10-04 实测踩中）。
  1. 先 `grep 'type="id"' public.xml | tail -8` **确认真实末尾**；
  2. 新 id **接在末尾 + 续编号**；
  3. 名字必须**真的排在最后一个已有 id 之后**（末尾若是 `zSetup*` 就用 `zTone*`，T > S）；
  4. **字母序与编号顺序要同时递增**（`zToneHue=e1, zToneLum=e2, zTonePreview=e3, zToneSat=e4, zToneSwatch=e5`），
     不能名字递增而编号乱排；
  5. 改完跑脚本自检**五项**：id 数 / 编号连续 / 字母序无乱序 / 全表 id 唯一 / 老 id 值未变。
  另外：改了 `public.xml` 必须 **`gradle clean assembleDebug`**（增量编译缓存 R 类 →
  `NoSuchFieldError`）。**千万别重排整段。** clean 全量构建 30 分钟左右，别随便触发。
- **overlay（splash / 悬浮控件）必须放成容器最后一个子 View**（FrameLayout 先加的在底层，否则被整个盖住且不报错）。
- ⚠️ **启动画面：`系统启动窗口` 与 `Activity 首帧` 必须「像素级一致」**，否则交接那一帧必闪
  （2026-10-04 用户两次反馈「依然会闪」）。做法：
  - 用**启动主题** `AppThemeStarting`（parent=`AppTheme`，**只覆盖 `android:windowBackground`**
    指向 layer-list：底色 + 居中 `@mipmap/ic_main`），Manifest 里该 Activity 加
    `android:theme="@style/AppThemeStarting"`（`application` 保持原主题）。
  - **两处必须逐像素对齐**：① 底色（启动窗口曾用 `#000000`，首帧是 `PAGE_BG #FF111318`）；
    ② **图标**（启动窗口有、首帧 rootFrame 没有 → 图标突然消失，这才是主因）。
  - 所以还要加一层**静止的「延续层」**（rootFrame 最后一个子 View，底色+图标与启动窗口
    相同、**不播动画**），等页面渐显开始时淡出接力。
    ⚠️ 延续层**必须三处都调淡出**，少一处会永久盖死界面（App 不可用）：
    渐显入口 / 已连接直接进首页的分支 / `onResume` 延时兜底；淡出结束复位 alpha。
  - 图标要**显式放大**到 160dp（`@mipmap/ic_main` 在 xxxhdpi 只有 192px=64dp，直接铺太小）。
  - ⚠️ layer-list 的 `android:drawable` **不接受颜色字面量**（AAPT 报 incompatible），
    用独立 shape drawable（别往 colors.xml 加，那要同步维护 public.xml 固定 ID 表）。
  - ⚠️ 图片/虚化背景要在 `onCreate` 里 **`setContentView` 之前** `AppBackground.load+warmUp()`，
    否则解码+模糊几百毫秒，首帧先顶一帧默认深灰再换图（又一次闪）。
  - ⚠️ `windowBackground` **整个生命周期都生效**，不只在启动时 —— 它必须视觉上等于
    正常页面背景，否则从启动窗口切到页面时仍会跳变。
- ⚠️ **public.xml 的 id 段按 ASCII 字母序**（别凭直觉）：`zToneHexText` 的 `e` < `zToneHue` 的 `u`，
  所以 HexText 排在 Hue **之前**。
- **预览/画面区千万别写 `visibility="gone"`**（会被渐显收集跳过 + 占位失衡），空画面显示黑底 + 状态文字。
- **ScrollView 里不用 `0dp+weight`、不放 ListView**；`ScrollView.addView` 不能传自建 LayoutParams。
- 切页渐显 `collectStaggerItems()`：「块组件」整体算一项不下钻（isClickable / 有背景容器 / 预览面）；收无文字 Button 和 EditText；根容器 `depth==0` 不入；`doOnPreDraw` 里置 alpha=0。
- ⚠️ **`mainContainer.getChildAt(1)` 是 `pageContainer` 不是 tab 条**，隐藏/恢复顶栏用 `getChildAt(0)`。
- 图标统一线性矢量 `ic_ph_*.xml`，布局不留 emoji。**`map.html` 有两份要同步**（`app/src/main/assets/` + `desktop/livemap/`）。
- 本机 Bash 小坑：`md5sum` 会 SIGTERM（用 `stat -c%s` + `diff -q`）；`arp -a`/`ipconfig` 是 GBK。**验证 UI 颜色用 screencap + PIL 采样，别肉眼猜**（adb pull 目标写 `F:/...`）。别用 `adb shell input tap` 乱点真机。
