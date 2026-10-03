# PhoneHub 项目长期记忆（精简版）

## 一、协作铁律（最高优先级）
- **只有用户明确要求才算任务**；自己生成的计划 ⬜ 不是任务。用户说「继续」= 继续手上事。**每批交办做完先汇报做完没**，别开新战场。
- **动手前先确认是不是「当初特意去掉的」**（grep `已按需求\|已移除\|按需求去掉\|已去掉\|暂时禁用\|【禁止删除】`）：远程文件管理多选框、下载通知取消系列、手机端多选/长按/Tab 栏均已作废/移除，别擅自恢复。`【禁止删除】PAW…` 注释必须保留。已删文档（`优化.md`/`路线图.md`）别再找。
- **别搞复杂，只要他要的**——给清单就给清单，别附扫描/分析/建议。
- **真机测试用户自己做**；PC 侧用合成数据/离屏自验。任务完成即止，不写冗长收尾。

## 二、Git / 工作区
- 远端 `https://github.com/duyuzhendyz/PhoneHub.git` master。推送：`git -c credential.helper= -c credential.helper=manager push origin master`（凭据在 Windows 凭据管理器）。**成功一律看 `git ls-remote`**，`fetch`/本地不可信。
- **仓库已设为私有**（2026-09-26 用户要求）。本机**没装 `gh`** → 改仓库设置走 REST API：token 用
  `git -c credential.helper= -c credential.helper=manager credential fill` 取（返回的 `password=` 就是 40 位 PAT），
  再 `curl --ssl-no-revoke -X PATCH -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json"
  https://api.github.com/repos/duyuzhendyz/PhoneHub -d '{"private":true}'`。**别把 token 打印出来**（只 echo 长度）。
  坑①：Windows 的 curl 不认 bash 路径，`-o /c/...` 会写歪，直接管道处理响应最稳。
  坑②：私有仓库下**不带 helper 的 `git ls-remote` 会卡住等输密码**（最后被 SIGTERM），必须带 `-c credential.helper=manager`。
- **绝不要手写 `.git/packed-refs`**（Windows 文本模式 `\n`→`\r\n` git 不认 → 引用全废）；交给 `git fetch`/`git update-ref`。
- **提交不用 `git add -A`**：`cs_apps/` 只本地保留、云端不要（未跟踪），用显式路径 add。
- **工作区会被外部整目录删除**（非我删）→ 大改动尽早提交；恢复用 `git diff --name-only --diff-filter=D -z` 分批 `git checkout --`，**禁止 `git checkout -- .`**。
- `.workbuddy-ai` 是 `.workbuddy` 父级 junction；`.workbuddy-ai/` 已进 `.gitignore`，别删这行。

## 三、构建 / 运行环境
- **必须从 `F:\PhoneHub` 跑 gradle**（`C:\PhoneHub` 是 junction，报 `assembleDebug not found`）。Kotlin daemon 被杀 → 加 `-Pkotlin.compiler.execution.strategy=in-process`（**必须 `-P`**）；编译失败别连着 install。
- 沙箱 shell 开头：`export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- **Python 用系统 3.8**：`F:/Program Files/python38/python.exe`，`py_compile` 查语法。pip 关键坑见 daily logs（发行名 `PyQt-Fluent-Widgets`/`winsdk` pin/必须 `werkzeug==2.2.3`/opencv<4.12/Python3.9 可用）。
- ffmpeg 随工程走：`desktop/ffmpeg/bin/ffmpeg.exe`。`desktop/settings.json` 只有 `secret_token`（默认 `541881452418845`），两端一致。
- **Windows 中文用户名 → Qt 找不到平台插件**：`main.py` 已有 `_fix_qt_plugin_path()`；拆 Junction 用 `[System.IO.Directory]::Delete($link,$false)`（**别 `Remove-Item -Recurse`**）。
- 外网 `curl` 必须 `--ssl-no-revoke`；内嵌网页兼容 **Chromium 83**（`inset:0` 87+/`flex gap` 84+ 失效）；`AA_ShareOpenGLContexts` 在 `QApplication` 前。
- **桌面端改动必须重启程序才生效**；比 `psutil.Process(pid).create_time()` 与源码 `os.path.getmtime` 判断是否新代码。junction 坑：`open()`/`adb.exe` 不跟随 `C:\PhoneHub`，用 `F:/`。

## 四、真机 / 架构速查
- 真机荣耀 9X Android10：`adb` 在 `android-sdk/platform-tools`，**daemon 每次 Bash 被回收** → connect 与后续同一条命令；重启无线调试失效让用户重开。**EMUI 吞 Logcat** → 只看落盘：手机 `PHlog.txt`、桌面 `~/PhoneHub/log_desktop.txt`；崩溃 `adb shell dumpsys dropbox --print`。
- 端口：**58627** 主(Flask) / **5423** 投屏 / **4598-4599** 电脑声音网页(HTTP+WS) / **5678** 移动路线图 LiveMap / **1845** web_pcscreen。
- **电脑声音**：原始 48k 立体声 int16=1536kbps；**Cloudflare 自动切单声道 24k（384kbps）**（`set_low_bandwidth`），局域网/ADB 保持原始。改格式给已连 WS 补推 `config` 帧，网页按新采样率重建音频图（**清 pending/readPos**）。隧道下 WS 不通 → 纯 HTTP 拉流（只走 4598）：`/config` 取格式，**默认用 `/audio?ms=N` 分块拉取** —— `/audio/stream` 的 chunked 流式在 Android WebView + Cloudflare 下 `reader.read()` 会卡死、`AbortController` 打不断（一度彻底没声），2026-09-25 `a581a95` 起隧道不再首选流式。流式端点仍在，`end_headers()` 后必须 `wfile.flush()`（否则响应头卡缓冲、fetch 永不 resolve）。**HTTP 拉流/流式无 config 推送** → 网页**每 2s 回查 `/config`** 格式变就 `applyConfig` 重建（`startConfigWatch`）；同一时刻只一条流式连接消费 `_http_buf`（`_active_stream` 顶掉旧连接）。**`set_low_bandwidth`**：首次通道判定需**立即生效**（不要加启动期 48k→24k 切换），后续真实抖动才走 5s 防抖；隧道转发到本机 `127.0.0.1` 偶发缺 `X-Channel` 被误判成 ADB/WiFi → 通道抖动令格式反复横跳静音，防抖吸收抖动，目标态稳定 5s 才切。
  - **WebAudio 铁律：永不重建 AudioContext**（`index.html` 的 `ensureCtx` 删掉 rate 变化时 `new AudioContext` 那段）。一旦在「用户手势窗口之外」（定时器/轮询回调）重建，新 context 永久 suspended、`resume()` 唤不醒、`onaudioprocess` 不触发 → **静音且无法自恢复**（2026-09-25 `3647060` 踩坑：5s 防抖引入启动期 48k→24k 切换触发重建→静音）。格式变化只改 `cfg`+`scriptNode`，context 速率不匹配最多音高偏移、不会静音。
- **Cloudflare 两端禁止自动获取公网地址，只能用户手填**。三份 `map.html` 同步后重编 APK。详细 Android/桌面坑见 daily logs（2026-09-1x.md）。
- **隧道下每个服务端口都要「两处适配」**，漏一处就是「局域网能用、换 Cloudflare 就废」：①**电脑端 handler 必须兼容 `/<端口>` 前缀**（把 `/5678/api/x` 归一成 `/api/x`），否则代理没剥前缀时全部 404 —— `audio_web_player`（`/4598`）与 `livemap_server._norm_path`（`/5678`）都这么做；②**手机端地址按当前通道推导**（PAW → `<隧道根>/<端口>`，ADB → `127.0.0.1:<端口>`，WiFi → `<电脑IP>:<端口>`），别写死局域网 IP —— 见 `getPcAudioWebUrl` / `getLiveMapBaseUrl`。

## 五、Android 主题/UI 硬规则（2026-10-02 定，反复踩）
- **AppTheme = `Theme.Material3.Dark.NoActionBar`**，全局按钮规范 = `materialButtonStyle → Widget.PhoneHub.Button`（`backgroundTint=?attr/colorPrimary` + `textColor/iconTint=#FF000000`，浅底黑字）。
- **按钮底色只有一个色源 = `?attr/colorPrimary`（#A9C7FF）**。`applyDarkTheme()` 也必须用它（`themeColor(context, colorPrimary, …)`），**不要用 `AppBackground.accent`** —— accent 的定位是「点击/选中反馈颜色」（底栏指示块、选中图标、主题色预览色块），不刷按钮底。混用会出现「同屏两种底色」。
- **M3 下 `<Button>` 会被 inflater 换成 MaterialButton，它用 `backgroundTint` 自绘背景**。所以：
  - 动态 `Button(this)` 想改底色**必须用 `backgroundTintList`**，`setBackgroundColor()`/`setBackgroundResource()` 会被整片 tint 吃掉 → 表现为「所有按钮同一个浅蓝 + 浅底浅字看不清」。
  - ⚠️ **千万不要「先 `backgroundTintList=TRANSPARENT` 再 `background=xxx`」**：设 background 时系统会把当前 tint 重新涂到新 drawable 上（SRC_IN），背景整片消失、只剩一行字（2026-10-02 用户报「一进入的那个连接按钮炸了」就是这个）。顺序反过来也救不回（tint 一旦落在 drawable 上，再把 View 的 tint 设 null 并不会清掉）。**正确做法：不设 background，只设 tint。**
  - 已封装：普通按钮 `Button.applyDarkTheme(primary=)`；**选中/未选中两态的小按钮**（通知页应用筛选条、截图批注工具条）用 `Button.applySolidStyle(bgColor, textColor)`。
  - 想在**叠加层**保留自己的半透明底色（如投屏全屏控件），要显式 `android:backgroundTint="@null"`。
- **开关（Switch）不要写死 `thumbTint`/`trackTint`**：单一颜色会让开/关两态一样。AppTheme 的 `switchStyle` 已是 `Widget.Material3.CompoundButton.Switch`，**删掉覆盖**即可。
- **弹窗一律 `MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Material3_MaterialAlertDialog)`**，别用 `android.app.AlertDialog.Builder`（走系统对话框主题，不跟 AppTheme）。
- 下拉框：`android:backgroundTint="?attr/colorPrimary"` + `android:popupBackground="?attr/colorSurface"`；ListView 统一 `android:divider="?attr/colorOutlineVariant"`。
- 图标统一线性矢量 `res/drawable/ic_ph_*.xml`，按 `tabIndex` 经 `funcIconRes()` 映射；**布局里不要留 emoji / 颜文字**。
- **路线图 `map.html` 有两份要同步**：`app/src/main/assets/map.html`（App 内 `TrackViewActivity` 走 `file:///android_asset/`）与 `desktop/livemap/map.html`（手机浏览器开 `<电脑IP>:5678` 时走这份）。改完记得 cp 过去。
- 本机 Bash 小坑：`md5sum` 会 SIGTERM（比对文件用 `stat -c%s` + `diff -q`）；`arp -a`/`ipconfig` 是 GBK，要 `iconv -f GBK -t UTF-8` 再 grep。
- **验证 UI 颜色别靠肉眼猜**：`adb shell screencap -p /sdcard/x.png` + `adb pull`，再用 PIL 采样指定坐标的 RGB 对比期望值。实测一次就锁定了「背景整片透明」（采样值 = 页面底色 `(17,19,24)` 而不是 `#A9C7FF`）。**adb.exe 不认 `/f/...` 这种 bash 路径，pull 的目标要写 `F:/...`。**
- **别用 `adb shell input tap` 乱点真机**：坐标估错会点到别的 App（实测把抖音点起来了）。要抓「入场页」这类一闪而过的界面，用 `am force-stop` + `monkey LAUNCHER 1` + `sleep 3` + `screencap` 抢拍。
- **切页渐显 `collectStaggerItems()` 收集规则（2026-10-02 定，动了它就会牵连所有页面的观感）**：
  - **「块组件」= 整体算一项，不许下钻**。判据：`isClickable` / **带背景的容器**（`hasBlockBackground()`：
    CardView、ColorDrawable、alpha≥64 的 GradientDrawable、LayerDrawable 任一层不透明）/ 预览面
    （`isPreviewSurface()`：SurfaceView/TextureView/PreviewView/GLSurfaceView）。
    早期只收 `isClickable` → 卡片被拆成「标题/输入框/每个按钮」各自淡入、底色瞬间出现；
    `AdapterView` 整棵子树直接 return → 列表框硬出现、跟整页节奏对不上。**用户报「所有块组件渐显不对」就是这两条。**
  - `isStaggerLeaf` 必须收**无文字的 Button**（设置页主题色备选色块 btnAccent0..7 是空 Button）
    和 **EditText**（搜索框是空的）。
  - 根容器以 `depth==0` 传入、靠 `depth > 0` 守住，别把它也收成一项。
  - 动画必须在 `doOnPreDraw` 里置 alpha=0（首帧绘制前），否则「出现→被抹掉→再淡入」地闪。
- ⚠️ **反射改 `private static final` 编译期常量 = 无效**（2026-10-02 实测）：
  `SwitchCompat.THUMB_ANIMATION_DURATION` 在 `animateThumbToCheckedState()` 里已内联成
  `ldc2_w 250l`（javap 可证），运行时 `setInt` 改了没用 → 开关动画「怎么调都快」。
  正确做法是拿 `mPositionAnimator`（`ObjectAnimator`，`onAttachedToWindow` 时创建）改它的
  `setDuration()`，且必须 `view.post { }` 等挂载后再改。**以后想调任何库的动画时长，先 javap 确认
  常量是否已内联，别先写反射。**
- **ScrollView 里不能用 `layout_height=0dp + weight=1`**：ScrollView 只测一次子 View，weight 不生效、
  0dp 会被压成 0 高（剪贴板页历史列表就这么消失过）。改固定 dp 高度 + 列表自身滚动。
- **给页面根容器做全屏/沉浸时，要把 `pageContainer` 里其它子 View 摘掉**：切页动画期间旧页面还留在里面，
  背景透明的页面（推送网页等）会叠在下面透出来。缓存页 `removeView` 不销毁，退出时再 `addView` 装回。
- ⚠️ **`ScrollView.addView(view, layoutParams)` 不能传自建 LayoutParams**（2026-10-03 踩到，直接闪退）：
  ScrollView 只认自己 `generateDefaultLayoutParams()` 生成的 `FrameLayout.LayoutParams`，
  传别的进去要么整页塌成 0 高、要么 `ClassCastException`。要设尺寸就改子 View 自己的 params。
- ⚠️ **`mainContainer.getChildAt(1)` 是 `pageContainer`，不是 tab 条**（2026-10-03）：
  子 view 顺序 = titleBar(0) / pageContainer(1) / bottomBar(2)。代码里写
  `getChildAt(1) as? HorizontalScrollView` 会 cast 成 null、静默什么都不做；
  更糟的是有人拿它当「tab 条」设 GONE → pageContainer 消失 → LinearLayout 里只剩
  bottomBar，**底部条被顶到页面最上面**。隐藏/恢复顶栏一律用 `findViewById(R.id.mainContainer)` +
  `getChildAt(0)`，**永远别碰 getChildAt(1)**。
- **转场纯黑空档**（2026-10-03 修）：`addRevealScrim` 的 scrim 若等 stagger 全淡入完才淡出，
  中间就是整页纯黑 0.几秒。修法两条：scrim 透明度 0xC0 → 0x38；淡出时机提前到
  `REVEAL_MS * 40 / 100`，与组件淡入**重叠**。
- **图片铺满预览区用 cover（`maxOf`）不是 contain（`minOf`）**（2026-10-03）：
  投屏预览 `mirrorBaseScale` 原来用 `minOf` → 16:9 画面进竖屏窄长条，上下各留一大截黑边。
  预览窗口的语义就是「看画面」，要铺满并让 ImageView 自己裁掉溢出部分。
- **SeekBar 一定要显式配色**（2026-10-03）：AppTheme 走 M3，默认轨道色在深色卡片上几乎看不见，
  表现为「一条莫名其妙的横向细横线」。补 `progressTint` / `progressBackgroundTint` /
  `thumbTint` / `backgroundTint`（accent + colorSurfaceContainerHighest）。
- ⚠️ **别在 ScrollView / NestedScrollView 里放 ListView**（2026-10-03 闪退两版才修对）：
  两个都能滚 + 嵌套测量冲突，页面一进去就崩。正确结构 = 根 LinearLayout(match_parent)，
  只有**上方内容区**套 NestedScrollView，ListView 直接挂根、用 `height=0 + weight=1` 吃满剩余
  （根不是 ScrollView 时 weight **是生效的**）。列表要设上限/独立滚，别指望外层滚。
- ⚠️ **`collectStaggerItems` 的可见性判定**（2026-10-03）：
  原来 `visibility != VISIBLE → return` 会把「进页面时 GONE、之后才开」的块整个跳过 ——
  投屏预览区 `mirrorFrame` 就是这种（等第一帧才 VISIBLE），于是它成了整页唯一硬出现的块。
  现在收集阶段只跳过 **GONE**（放行 INVISIBLE），并把这些块初始 visibility 设为
  `INVISIBLE`（保留占位不显示，又能参与交错）；**真正设 alpha=0 之前必须再 filter 一遍
  `== VISIBLE`**，否则给不可见视图设 0 会让它之后可见时卡在透明（= 组件不见了）。
- 🔧 **方法论：拿到现象再动手，别靠猜**（2026-10-03 教训）。剪贴板闪退我连改两版都是猜
  （先猜 `addView` 的 LayoutParams、再猜「ScrollView 套 ListView」），两次都没修对，
  而真实原因从来没验证过。**下次遇到「依旧 / 还是」类反馈，第一件事是问清具体现象**
  （用 AskUserQuestion 给几个具体选项，比自己脑补快得多）；真机调试先 `adb logcat -b crash`
  + `dumpsys dropbox --print` 取堆栈。注意 EMUI 吞 logcat、adb daemon 会被回收，
  设备经常 `offline`/`10060` 掉线 —— 抓不到证据就**直说抓不到**，别拿推测当结论交付。
- 🔧 **做「预览区 / 画面区」这类组件，先去找项目里已有的同类页面照抄**（2026-10-03）：
  投屏预览区我先后试过 GONE 占位、INVISIBLE 占位、2 秒自动收起，都不对；
  用户一句「参考摄像头的相同组件」直接定了案 —— `page_camera.xml` 的 `FrameLayout`
  就是 **VISIBLE + `0dp` + `weight=1`、不写 visibility、状态靠叠在中间的文字表达**。
  **别自己发明方案，先 grep 同类页面。**
- ⚠️ **预览/画面区千万别写 `visibility="gone"`**（2026-10-03 两个连环坑）：
  ① GONE 的 View 被 `collectStaggerItems` 跳过 → 整页唯一硬出现的块（"没有渐显"）；
  ② 不占位 → 页面 `weight=1` 分配失衡，下面按钮全被顶到页面顶部。
  空画面就让它显示黑底 + 状态提示文字，和摄像头页一致。
- 🚨🚨 **`res/values/public.xml` 是锁死的资源 ID 表 —— 新增任何 id 必须在里面登记，否则必崩**（2026-10-03 踩过）。
  它把 733 个 id 全部固定成 `0x7f080000` 起的连续值（如 `tokenInput=0x7f0802a8`）。
  新增一个 id（如 splash 的三个控件）却不登记 → AAPT 自行分配、**把它后面所有已锁定 id 顶偏**，
  运行时 `findViewById(R.id.tokenInput)` 拿到别的 id 的视图 → **NPE 崩在 onCreate**：
  `java.lang.NullPointerException: findViewById(...) must not be null`。
  **症状极具有误导性**（报错行指向一个跟新代码毫无关系的老控件），不知道这张表就查不出来。
- **往 public.xml 加 id 的正确姿势**（别重排整段！）：
  1. 只在 **id 段末尾追加**，续编号（原 730 个的 ID 一个都不动）；
  2. 新 id 用 **`z` 前缀**（`zSplashIcon`/`zSplashScreen`/`zSplashTitle`）—— 这张表是
     **严格字母序**的，`z*` 天然排在 `x_right` 之后，插中间就得给后面 100+ 个全部重编号；
  3. 三条之间也要按字母序（`zSplashIcon` < `zSplashScreen` < `zSplashTitle`，
     注意大写 `S` > 小写 `i`），并**按这个顺序分配连续编号**；
  4. 改完用脚本自检：id 数、编号连续、字母序、全表 id 唯一；
  5. ⚠️ **千万别写脚本把整个 id 段按字母序重排** —— 编号是按**原文件出现顺序**连续分配的，
     一重排就是几百处编号不连续（我踩过，`0x7f0802da` 之后全错位），`git checkout --` 回退重来。
- **闪退/异常一定要先取堆栈再动手**（2026-10-03 的教训，配合上一条方法论）：
  `adb logcat -d -b crash | tail -60` 或 `adb shell dumpsys dropbox --print`。
  有了堆栈 3 秒定位；没有堆栈就**直接说抓不到**，别拿推测当结论连续改几版。
- ⚠️ **改了 `public.xml`（增删 id）必须 `clean` 再重编**（2026-10-03 踩过）：
  增删 id 后 `processDebugResources` 会正确生成新的 `R.jar`（`R$id` 里字段齐全），
  但 **Kotlin 增量编译仍用缓存的 R 类** → 运行时
  `java.lang.NoSuchFieldError: No field xxx of type I in class Lcom/phonehub/R$id;`。
  看到这个报错**先怀疑增量缓存**，别去查 public.xml 写没写对：
  `gradle clean assembleDebug` 一次就好（耗时约 10~20 分钟，耐心等）。
  校验手段：`zipfile` 读 `app/build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar`
  里的 `com/phonehub/R$id.class`，确认新字段在不在。
- ⚠️ **判断「要不要播入场动画」不能只看 `visibility != VISIBLE`**（2026-10-03 踩过）：
  `setupScreen`（连接页）在 XML 里**默认就是 VISIBLE**，判据恒为 false，
  渐显一次都没播出来。**用显式的 `xxxStaggerPending` 闸门 + 幂等的 play 函数**，
  并在 `doOnPreDraw` 之外补一层 `post { }`（页面含 EditText 时 preDraw 可能被
  输入法/焦点变化打断而迟迟不来）。「自上而下」由 `staggerChildrenIn` 内部
  按屏幕 y 排序天然保证，不用另写排序逻辑。
- 🎨 **「点桌面图标 → splash」之间有 0.5~1s 空档是系统行为，改不掉**（2026-10-03 结论）。
  正确做法：**启动画面就等于「系统启动窗口（windowBackground）」这一层，不要在 Activity 里
  再叠 splash**（叠了反而多一次淡入淡出、图标也偏小 —— 用户 2026-10-03 最终定的案）。
  给对应 Activity 单独一个启动主题 `AppThemeStarting`
  （parent=`AppTheme`，**只覆盖 `android:windowBackground`** 指向一个 layer-list：
  纯黑 + 居中 `@mipmap/ic_main`），Manifest 里该 Activity 加
  `android:theme="@style/AppThemeStarting"`（`application` 保持原主题，其它 Activity 不受影响）。
  - 图标要**显式放大**：`@mipmap/ic_main` 在 xxxhdpi 下只有 192px（=64dp），
    不加 `android:width/height` 会显得很小；用 `item android:width="160dp" android:height="160dp" android:gravity="center"`。
  - ⚠️ `windowBackground` 是**整个生命周期**都生效的，不只在启动时 ——
    所以它必须视觉上等于普通页面背景，否则从启动窗口切到页面时会看到背景跳变。
  - ⚠️ layer-list 的 `android:drawable` **不接受颜色字面量**（AAPT 报
    `incompatible with attribute drawable`），要么引 `@color`，要么用独立 shape drawable
    （别往 colors.xml 加，那要同步维护 public.xml 固定 ID 表）。
- 🎨 **`@mipmap/ic_main` 是黑底白图案的方形 PNG**（192×192，四角也是纯黑、alpha=255，
  **不是圆角图标**）—— 放在深灰界面上就是一个突兀的黑方块。
  任何要「显示图标」的地方（splash 等）背景得用**纯黑 `#FF000000`** 才融得进去。
  想确认图标真实配色：`zlib` 解 PNG 的 IDAT（颜色类型 6 = RGBA，逐行做 PNG 反滤波）。
- ⚠️ **overlay（splash / 悬浮控件 / 加载遮罩）必须放成容器「最后一个子 View」**（2026-10-03 踩过）：
  FrameLayout 的绘制顺序是「**先加的在下层，后加的在上层**」，
  把 splash 放在 `rootFrame` 第一个子 View 会被后面的 drawer/setupScreen **整个盖住** →
  表现是「启动时纯黑闪一下直接进主界面，splash 完全没出现」，
  而且不会报错、logcat 也看不出异常，极易误判成「动画没播」。
  遮挡关系由**子 View 顺序**决定，跟写在文件的哪个位置无关；不确定就 `bringToFront()`。
- ⚠️ **改 public.xml 的标准顺序**（2026-10-03 定的，照做能一次过）：
  ① **先**改 public.xml（末尾 + z 前缀 + 续编号）→ ② 脚本自检
  （id 数 / 编号连续 / 字母序 / 全表 id 唯一 / 老 id 值未变）→ ③ 再动布局和 Kotlin
  → ④ **`gradle clean assembleDebug`**（改了 public.xml 必须 clean）。
  顺序反了或漏 ④ 就会 NoSuchFieldError。splash 淡出结束记得复位
  `splash.alpha / icon.scale / title.alpha / translationY`，避免 Activity 重建时残留 alpha=0。
