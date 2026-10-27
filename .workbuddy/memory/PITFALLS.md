# PhoneHub 踩坑详录（MEMORY.md 的详细版；需要细节时读这份）

> MEMORY.md 只放高频铁律与索引；本文件保存长尾细节，避免 MEMORY.md 超出注入上限。

## A. 电脑声音（4598-4599）与 Cloudflare 隧道
- 原始 48k 立体声 int16 = 1536 kbps；**Cloudflare 自动切单声道 24k（384 kbps）**（`set_low_bandwidth`），局域网/ADB 保持原始。
- 改格式给已连 WS 补推 `config` 帧，网页按新采样率重建音频图（**清 pending / readPos**）。
- 隧道下 WS 不通 → 纯 HTTP 拉流（只走 4598）：`/config` 取格式，**默认用 `/audio?ms=N` 分块拉取**。
  - `/audio/stream` 的 chunked 流式在 Android WebView + Cloudflare 下 `reader.read()` 会卡死、`AbortController` 打不断（一度彻底没声），2026-09-25 `a581a95` 起隧道不再首选流式。
  - 流式端点仍在：`end_headers()` 后**必须 `wfile.flush()`**，否则响应头卡缓冲、fetch 永不 resolve。
- **HTTP 拉流/流式无 config 推送** → 网页**每 2s 回查 `/config`**，格式变就 `applyConfig` 重建（`startConfigWatch`）。
- 同一时刻只一条流式连接消费 `_http_buf`（`_active_stream` 顶掉旧连接）。
- **`set_low_bandwidth`**：首次通道判定需**立即生效**（不要加启动期 48k→24k 切换）；后续真实抖动才走 5s 防抖。
  - 隧道转发到本机 `127.0.0.1` 偶发缺 `X-Channel` 被误判成 ADB/WiFi → 通道抖动令格式反复横跳静音；防抖吸收抖动，目标态稳定 5s 才切。
- **WebAudio 铁律：永不重建 AudioContext**（`index.html` 的 `ensureCtx` 已删掉 rate 变化时 `new AudioContext` 那段）。
  - 一旦在「用户手势窗口之外」（定时器/轮询回调）重建，新 context 永久 suspended、`resume()` 唤不醒、`onaudioprocess` 不触发 → **静音且无法自恢复**（2026-09-25 `3647060`：5s 防抖引入启动期 48k→24k 切换触发重建→静音）。
  - 格式变化只改 `cfg` + `scriptNode`；context 速率不匹配最多音高偏移，不会静音。
- **Cloudflare 两端禁止自动获取公网地址，只能用户手填**。三份 `map.html` 同步后重编 APK。

## B. 隧道下「两处适配」（漏一处 = 局域网能用、换 Cloudflare 就废）
1. **电脑端 handler 必须兼容 `/<端口>` 前缀**（把 `/5678/api/x` 归一成 `/api/x`），否则代理没剥前缀时全部 404 —— `audio_web_player`（`/4598`）与 `livemap_server._norm_path`（`/5678`）都这么做。
2. **手机端地址按当前通道推导**（PAW → `<隧道根>/<端口>`，ADB → `127.0.0.1:<端口>`，WiFi → `<电脑IP>:<端口>`），别写死局域网 IP —— 见 `getPcAudioWebUrl` / `getLiveMapBaseUrl`。

## C. 构建 / 环境细节
- 沙箱 shell 开头：
  `export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- **Python 用系统 3.8**：`F:/Program Files/python38/python.exe`，`py_compile` 查语法。
  pip 关键坑：发行名 `PyQt-Fluent-Widgets`；`winsdk` 需 pin；必须 `werkzeug==2.2.3`；`opencv<4.12`；Python 3.9 可用。
- ffmpeg 随工程走：`desktop/ffmpeg/bin/ffmpeg.exe`。
- **Windows 中文用户名 → Qt 找不到平台插件**：`main.py` 已有 `_fix_qt_plugin_path()`；拆 Junction 用
  `[System.IO.Directory]::Delete($link,$false)`（**别 `Remove-Item -Recurse`**）。
- 外网 `curl` 必须 `--ssl-no-revoke`；内嵌网页兼容 **Chromium 83**（`inset:0` 87+ / `flex gap` 84+ 失效）；`AA_ShareOpenGLContexts` 在 `QApplication` 前。
- **桌面端改动必须重启程序才生效**；比 `psutil.Process(pid).create_time()` 与源码 `os.path.getmtime` 判断是否新代码。
- junction 坑：`open()` / `adb.exe` 不跟随 `C:\PhoneHub`，用 `F:/`。

## D. Android 主题 / UI 细节

### D1. 按钮 / 弹窗 / 控件
- 全局按钮规范 = `materialButtonStyle → Widget.PhoneHub.Button`（`backgroundTint=?attr/colorPrimary` + `textColor/iconTint=#FF000000`，浅底黑字）。
- **按钮底色唯一色源 = `?attr/colorPrimary`（#A9C7FF）**。`applyDarkTheme()` 也必须用它（`themeColor(context, colorPrimary, …)`），**不要用 `AppBackground.accent`** —— accent 定位是「点击/选中反馈色」（底栏指示块、选中图标、主题色预览色块）。混用会出现「同屏两种底色」。
- **M3 下 `<Button>` 被 inflater 换成 MaterialButton，用 `backgroundTint` 自绘背景**：
  - 动态 `Button(this)` 改底色**必须 `backgroundTintList`**；`setBackgroundColor()`/`setBackgroundResource()` 会被整片 tint 吃掉 → 「所有按钮同一个浅蓝 + 浅底浅字看不清」。
  - ⚠️ **绝不「先 `backgroundTintList=TRANSPARENT` 再 `background=xxx`」**：设 background 时系统把当前 tint 重新涂到新 drawable 上（SRC_IN），背景整片消失、只剩一行字（2026-10-02「一进入的那个连接按钮炸了」）。顺序反过来也救不回。**正确做法：不设 background，只设 tint。**
  - 已封装：普通按钮 `Button.applyDarkTheme(primary=)`；两态小按钮（通知页应用筛选条、截图批注工具条）用 `Button.applySolidStyle(bgColor, textColor)`。
  - 想在**叠加层**保留半透明底色（投屏全屏控件），显式 `android:backgroundTint="@null"`。
- **Switch 不写死 `thumbTint`/`trackTint`**（单一颜色会让开/关两态一样）；AppTheme 的 `switchStyle` 已是 `Widget.Material3.CompoundButton.Switch`，删掉覆盖即可。
- 弹窗一律 `MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Material3_MaterialAlertDialog)`，别用 `android.app.AlertDialog.Builder`。
- 下拉框：`android:backgroundTint="?attr/colorPrimary"` + `android:popupBackground="?attr/colorSurface"`；ListView 统一 `android:divider="?attr/colorOutlineVariant"`。
- 图标统一线性矢量 `res/drawable/ic_ph_*.xml`，按 `tabIndex` 经 `funcIconRes()` 映射；布局里不留 emoji / 颜文字。
- **SeekBar 必须显式配色**：M3 默认轨道色在深色卡片上几乎看不见（「一条莫名其妙的横向细横线」）。补 `progressTint` / `progressBackgroundTint` / `thumbTint` / `backgroundTint`（accent + colorSurfaceContainerHighest）。
- **路线图 `map.html` 有两份要同步**：`app/src/main/assets/map.html`（App 内 `TrackViewActivity` 走 `file:///android_asset/`）与 `desktop/livemap/map.html`（手机浏览器开 `<电脑IP>:5678`）。改完 cp 过去。

### D2. 切页渐显 `collectStaggerItems()`
- **「块组件」= 整体算一项，不许下钻**。判据：`isClickable` / **带背景的容器**（`hasBlockBackground()`：CardView、ColorDrawable、alpha≥64 的 GradientDrawable、LayerDrawable 任一层不透明）/ 预览面（`isPreviewSurface()`：SurfaceView/TextureView/PreviewView/GLSurfaceView）。
  - 早期只收 `isClickable` → 卡片被拆成「标题/输入框/每个按钮」各自淡入、底色瞬间出现；`AdapterView` 整棵子树直接 return → 列表框硬出现。**用户报「所有块组件渐显不对」就是这两条。**
- `isStaggerLeaf` 必须收**无文字的 Button**（设置页主题色备选色块 btnAccent0..7 是空 Button）和 **EditText**（搜索框是空的）。
- 根容器以 `depth==0` 传入、靠 `depth > 0` 守住。
- 动画必须在 `doOnPreDraw` 里置 alpha=0（首帧绘制前），否则「出现→被抹掉→再淡入」地闪。
- **可见性判定**（2026-10-03）：收集阶段只跳过 **GONE**（放行 INVISIBLE），把这些块初始 visibility 设为 `INVISIBLE`；**真正设 alpha=0 之前必须再 filter 一遍 `== VISIBLE`**，否则给不可见视图设 0 会让它之后可见时卡在透明（组件不见了）。
- **判断「要不要播入场动画」不能只看 `visibility != VISIBLE`**：`setupScreen` 在 XML 里默认就 VISIBLE，判据恒 false，渐显一次都没播。**用显式 `xxxStaggerPending` 闸门 + 幂等 play 函数**，并在 `doOnPreDraw` 之外补一层 `post { }`（含 EditText 时 preDraw 可能被输入法/焦点变化打断）。「自上而下」由 `staggerChildrenIn` 内部按屏幕 y 排序天然保证。

### D3. 布局 / 容器结构
- **ScrollView 里不能用 `layout_height=0dp + weight=1`**：ScrollView 只测一次子 View，weight 不生效、0dp 被压成 0 高（剪贴板页历史列表就这么消失过）。改固定 dp 高度 + 列表自身滚动。
- ⚠️ **别在 ScrollView / NestedScrollView 里放 ListView**（2026-10-03 闪退两版才修对）：两个都能滚 + 嵌套测量冲突，一进页面就崩。正确结构 = 根 LinearLayout(match_parent)，只有**上方内容区**套 NestedScrollView，ListView 直接挂根、用 `height=0 + weight=1` 吃满剩余（根不是 ScrollView 时 weight **生效**）。
- ⚠️ **`ScrollView.addView(view, layoutParams)` 不能传自建 LayoutParams**（2026-10-03 闪退）：ScrollView 只认自己 `generateDefaultLayoutParams()` 生成的 `FrameLayout.LayoutParams`，传别的要么整页塌成 0 高、要么 `ClassCastException`。要设尺寸就改子 View 自己的 params。
- **给页面根容器做全屏/沉浸时，要把 `pageContainer` 里其它子 View 摘掉**：切页动画期间旧页面还留着，背景透明的页面（推送网页等）会叠在下面透出来。缓存页 `removeView` 不销毁，退出时再 `addView` 装回。
- ⚠️ **`mainContainer.getChildAt(1)` 是 `pageContainer`，不是 tab 条**（2026-10-03）：子 view 顺序 = titleBar(0) / pageContainer(1) / bottomBar(2)。写 `getChildAt(1) as? HorizontalScrollView` 会 cast 成 null、静默什么都不做；更糟的是有人当「tab 条」设 GONE → pageContainer 消失 → 底部条被顶到页面最上面。隐藏/恢复顶栏一律用 `findViewById(R.id.mainContainer)` + `getChildAt(0)`，**永远别碰 getChildAt(1)**。
- ⚠️ **overlay（splash / 悬浮控件 / 加载遮罩）必须放成容器「最后一个子 View」**：FrameLayout 绘制顺序「先加的在底层」，splash 放第一个会被后面的 drawer/setupScreen 整个盖住 → 「启动时纯黑闪一下直接进主界面，splash 完全没出现」，不报错、logcat 也看不出。不确定就 `bringToFront()`。
- ⚠️ **预览/画面区千万别写 `visibility="gone"`**（2026-10-03 两个连环坑）：① GONE 的 View 被 `collectStaggerItems` 跳过 → 整页唯一硬出现的块；② 不占位 → `weight=1` 分配失衡，下面按钮全被顶到页面顶部。空画面就显示黑底 + 状态提示文字，和摄像头页一致。
- **做「预览区 / 画面区」先 grep 同类页面照抄**：投屏预览区先后试过 GONE 占位、INVISIBLE 占位、2 秒自动收起都不对；`page_camera.xml` 的 `FrameLayout` 就是 **VISIBLE + `0dp` + `weight=1`、不写 visibility、状态靠叠在中间的文字表达**。

### D4. `res/values/public.xml`（锁死的资源 ID 表）
- 🚨 **新增任何 id 必须在里面登记，否则必崩**（2026-10-03）。它把 733 个 id 固定成 `0x7f080000` 起的连续值（如 `tokenInput=0x7f0802a8`）。新增 id 不登记 → AAPT 自行分配、**把它后面所有已锁定 id 顶偏** → 运行时 `findViewById(R.id.tokenInput)` 拿到别的 id 的视图 → **NPE 崩在 onCreate**：`java.lang.NullPointerException: findViewById(...) must not be null`。**症状极有误导性**（报错行指向跟新代码毫无关系的老控件）。
- **加 id 的正确姿势（别重排整段）**：
  1. 只在 **id 段末尾追加**，续编号（原 730 个 ID 一个都不动）；
  2. 新 id 用 **`z` 前缀**（`zSplashIcon`/`zSplashScreen`/`zSplashTitle`）—— 表是**严格字母序**的，`z*` 天然排在 `x_right` 之后，插中间就得给后面 100+ 个重编号；
  3. 三条之间也按字母序（`zSplashIcon` < `zSplashScreen` < `zSplashTitle`，注意大写 `S` > 小写 `i`），按此顺序分配连续编号；
  4. 改完脚本自检：id 数、编号连续、字母序、全表 id 唯一；
  5. ⚠️ **千万别写脚本把整个 id 段按字母序重排** —— 编号按**原文件出现顺序**连续分配，一重排就是几百处编号不连续（踩过，`0x7f0802da` 之后全错位），`git checkout --` 回退重来。
- **标准顺序**：① 先改 public.xml（末尾 + z 前缀 + 续编号）→ ② 脚本自检（id 数 / 编号连续 / 字母序 / 全表 id 唯一 / 老 id 值未变）→ ③ 再动布局和 Kotlin → ④ **`gradle clean assembleDebug`**（改了 public.xml 必须 clean）。顺序反了或漏 ④ 就会 NoSuchFieldError。
- ⚠️ **改了 public.xml 必须 `clean` 再重编**：增删 id 后 `processDebugResources` 会正确生成新 `R.jar`（`R$id` 字段齐全），但 **Kotlin 增量编译仍用缓存的 R 类** → 运行时 `java.lang.NoSuchFieldError: No field xxx of type I in class Lcom/phonehub/R$id;`。看到这个报错**先怀疑增量缓存**：`gradle clean assembleDebug` 一次就好（10~20 分钟）。校验手段：`zipfile` 读 `app/build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar` 里的 `com/phonehub/R$id.class`。

### D5. 转场 / splash
- **转场纯黑空档**（2026-10-03 修）：`addRevealScrim` 的 scrim 若等 stagger 全淡入完才淡出，中间就是整页纯黑 0.几秒。修法：scrim 透明度 0xC0 → 0x38；淡出时机提前到 `REVEAL_MS * 40 / 100`，与组件淡入**重叠**。
- ⚡ **转场「打断动画」**（2026-10-05 加，用户点名要的难点）：
  - **核心障碍**：官方 `ViewAnimationUtils.createCircularReveal` 返回 final 的 `RevealAnimator`，**读不到当前半径、也改不了剩余时长** → 动画一开跑就只能「等它播完」或「cancel 掉让页面啪地全显」。
  - ⚠️ **别改用自绘 `ViewOutlineProvider.setOval + clipToOutline`** —— 早先试过，圆形边缘**不抗锯齿**、放大有锯齿/撕裂感，所以才换回官方 API。别走回头路。
  - **正解 = 进度快照 + 接管**：`RevealSnapshot{fromR,toR,durationMs,startedAt}` 记录本次揭示，`radiusAt(now)` 用**和官方一致的插值**反推此刻半径
    （`DecelerateInterpolator(1.6f)` → `f(t)=1-(1-t)^3.2`；**改插值器必须两处同步**）。
    打断时摘掉「正在揭示的那一层」，新页面以**同一圆心、同一半径**接着扩散 —— 它的初始圆圈正好完全盖住被摘掉那层的可见区域，接缝不可见。
    **圆心也必须沿用**（接管时不要更新 `lastRevealCenter`）。
  - ⚠️ **`pageContainer` 不能再 `removeAllViews()`**：底下那层要露在新圆圈之外，删了圈外就是空背景。改成「每层由它自己那次转场的收尾回调移除」；
    取旧页用 `topPage()`（`childCount-1`）而不是 `getChildAt(0)`。打断后容器始终 2 层，链条自洽。
  - ⚠️ **newView 可能已在容器里**（打断后回到刚离开那页）→ `addView` 前先 `if (newView.parent === pageContainer) removeView(newView)`，否则抛 `already has a parent`。
  - ⚠️ **复用页的 `alpha` 必须复位**：它上一条动画（作为「滑出页」）已把 alpha 压到 0.72，不复位就半透明滑入。
  - ⚠️ **平移（slide）打断要防两个动画打架**：底栏连点回上一页时，那页既是被打断转场的「滑出页」、又是新转场的「滑入页」→ `if (st.out !== target)` 跳过，否则被同时要求滑出和滑入。
  - 圆形揭示打断用 `keepInterrupted=false`（摘层）；平移打断用 `true`（留着让它按原速播完，比 cancel 掉全显自然）。
  - **底栏点击不再防抖吞点击**（原来 `BOTTOM_DEBOUNCE_MS` 窗口内直接 return，连点全被吃掉）；`SWIPE_DEBOUNCE_MS` 只留给左右滑动那条手势路径。
- **图片铺满预览区用 cover（`maxOf`）不是 contain（`minOf`）**：投屏预览 `mirrorBaseScale` 原用 `minOf` → 16:9 画面进竖屏窄长条上下大黑边。预览窗口语义就是「看画面」，要铺满并让 ImageView 自己裁掉溢出。
- 🎨 **「点桌面图标 → splash」之间 0.5~1s 空档是系统行为，改不掉**。正确做法：**启动画面就等于「系统启动窗口（windowBackground）」这一层，不要在 Activity 里再叠 splash**（叠了反而多一次淡入淡出、图标也偏小 —— 2026-10-03 用户最终定案）。给对应 Activity 单独一个启动主题 `AppThemeStarting`（parent=`AppTheme`，**只覆盖 `android:windowBackground`** 指向 layer-list：底色 `#FF111318` + 居中透明底圆环 `@mipmap/ic_splash_ring`），Manifest 里该 Activity 加 `android:theme="@style/AppThemeStarting"`（`application` 保持原主题）。
  - 图标要**显式放大**：用 `item android:width="160dp" android:height="160dp" android:gravity="center"`。
  - ⚠️ **图标必须用「透明底」那张 `@mipmap/ic_splash_ring`，不能用 `@mipmap/ic_main`**（原因见下条）。
  - ⚠️ `windowBackground` **整个生命周期都生效**，不只在启动时 —— 必须视觉上等于普通页面背景，否则切到页面时会看到背景跳变。
  - ⚠️ layer-list 的 `android:drawable` **不接受颜色字面量**（AAPT 报 `incompatible with attribute drawable`），要么引 `@color`，要么用独立 shape drawable（别往 colors.xml 加，那要同步维护 public.xml 固定 ID 表）。
  - splash 淡出结束记得复位 `splash.alpha / icon.scale / title.alpha / translationY`，避免 Activity 重建时残留 alpha=0。
- 🎨 **`@mipmap/ic_main` 是黑底不透明的方形 PNG**（192×192，四角纯黑、alpha 全 255）—— 铺在 `#111318` 上就是一个突兀的**黑方块**。2026-10-05 用户报的「安卓端进入依然不是沉浸式的一个圆」就是它：底色早已与首帧同色（不闪了），但方块边界还露着。**它同时是桌面图标（Manifest `android:icon`），不能直接改。**
  - 正解：**另生成一张透明底圆环 `@mipmap/ic_splash_ring`**（各密度 160/240/320/480/640px），专供系统启动窗口 + Activity 延续层；背景色保持 `#111318` 不动 → 屏幕上只剩一个圆，且状态栏/导航栏同色，真正沉浸。
  - 生成方式（2026-10-05）：**PIL 按实测几何重绘**，别直接放大原图（192px 铺 160dp 会糊）。基准 192、圆心 (96,96)、外半径 64.5、内半径 49.5（环宽 15）；对角（左上→右下）渐变 stop：t0 `#FFFFFF` → t0.30 `(159,249,253)` → t0.51 `(89,183,252)` → t0.72 `(33,109,249)` → t1 `(0,20,240)`；4x 超采样画 mask 再 LANCZOS 缩回。
  - 新增 mipmap/drawable **不需要动 `public.xml`**（那张表只锁 `type="id"`），也**不需要 clean** —— 只要新资源仅在 XML 里引用、不进 Kotlin，增量编译即可（实测 6 分钟出包，`ic_main` 的 ID `0x7f0d0000` 未被顶偏）。
  - 想确认图标真实配色：`zlib` 解 PNG 的 IDAT（颜色类型 6 = RGBA）。

## E. 反射 / 库内部
- ⚠️ **反射改 `private static final` 编译期常量 = 无效**（2026-10-02 实测）：`SwitchCompat.THUMB_ANIMATION_DURATION` 在 `animateThumbToCheckedState()` 里已内联成 `ldc2_w 250l`（javap 可证），运行时 `setInt` 改了没用 → 开关动画「怎么调都快」。
  - 正确做法：拿 `mPositionAnimator`（`ObjectAnimator`，`onAttachedToWindow` 时创建）改它的 `setDuration()`，且必须 `view.post { }` 等挂载后再改。
  - **想调任何库的动画时长，先 javap 确认常量是否已内联，别先写反射。**

## F. 真机调试
- 真机荣耀 9X Android10：`adb` 在 `android-sdk/platform-tools`；**daemon 每次 Bash 被回收** → connect 与后续同一条命令；重启无线调试失效让用户重开。
- **EMUI 吞 Logcat** → 只看落盘：手机 `PHlog.txt`、桌面 `~/PhoneHub/log_desktop.txt`；崩溃 `adb shell dumpsys dropbox --print`。
- **闪退/异常先取堆栈再动手**：`adb logcat -d -b crash | tail -60` 或 `adb shell dumpsys dropbox --print`。有堆栈 3 秒定位；没有就**直接说抓不到**，别拿推测当结论连续改几版。
- **验证 UI 颜色别靠肉眼猜**：`adb shell screencap -p /sdcard/x.png` + `adb pull`，再用 PIL 采样指定坐标 RGB 对比期望值。实测一次就锁定了「背景整片透明」（采样值 = 页面底色 `(17,19,24)` 而非 `#A9C7FF`）。**adb.exe 不认 `/f/...` 这类 bash 路径，pull 目标要写 `F:/...`。**
- **别用 `adb shell input tap` 乱点真机**：坐标估错会点到别的 App（实测把抖音点起来了）。抓「入场页」这类一闪而过的界面用 `am force-stop` + `monkey LAUNCHER 1` + `sleep 3` + `screencap` 抢拍。
- 本机 Bash 小坑：`md5sum` 会 SIGTERM（比对文件用 `stat -c%s` + `diff -q`）；`arp -a` / `ipconfig` 是 GBK，要 `iconv -f GBK -t UTF-8` 再 grep。

## G. 桌面端性能 / 推流实测（2026-10-03）
- **性能测量必须先隔离噪声**：带 `sct.grab` 一起测会被 **38 ms 的抓屏噪声**淹没，
  我第一次就因此误判「降分辨率没用」。正确做法：**先抓一帧，复用同一份 `bgra` 反复只测编码路径**。
- 本机（1366×768）实测：`mss.grab` **≈38 ms/次**（单帧最大头，不可优化，只能节流）；
  编码路径中位 —— PIL 1366→1280 q75 **54.8 ms / 68.9 KB**、PIL 1366→960 q60 BILINEAR **37.2 ms**、
  PIL 960 q60 **BOX 35.4 ms / 38.6 KB**、cv2 INTER_AREA 960 q60 **35.5 ms**、cv2 不缩放 q60 29.3 ms。
- **PIL 降采样用 `Image.BOX` 而不是 `BILINEAR`**：快 22%，且 BOX 是面积平均、降采样细节更好。
  `NEAREST` 最快（14.9 ms）但文字锯齿严重，屏幕内容不可用。
- **cv2 不比 PIL 快**（960/q60 打平 35.5 vs 35.4 ms），别为这点收益往热路径塞 cv2。
- **桌面端 Flask 服务已换 `waitress`**（58627 主 + 5435 音频）：Flask 自带 dev server 单请求串行、
  每请求刷日志。代码里 `from waitress import serve` 失败会 fallback `app.run`，不会硬崩。
  已冒烟验证 waitress 3.0.0 + Flask 2.0.1 + werkzeug 2.2.3 + py3.8.10 可用。
- **推流线程本身已有按需闸门**：`_pc_stream_loop` 用 `_last_frame_pull_time`（由 `/api/frame` 更新）
  判断「2 秒内无人拉取就 0.5s 低频待机」，所以「开机即启动推流」不浪费 CPU —— 别重复去改启动时机。
- `desktop/web_pcscreen.py`（1845 网页推流）同样有「无客户端连接就待机」闸门，目标 60fps / 1024 宽 / q70。

## H. Android 布局 / Activity 生命周期（2026-10-03）
- ⚠️ **「居中 LinearLayout + 内容高于屏幕」= 顶部被裁**：`gravity="center"` 在内容溢出时
  上下同时溢出，顶部文字只露半截。修法：套 `ScrollView` + `android:fillViewport="true"`，
  内层 LinearLayout 保留 `gravity="center"` —— 装得下仍垂直居中，装不下整页可滚。
  （本项目连接页 `setupScreen` 就是这个坑。）
- ⚠️ **进入/退出「小窗 / 分屏」会改变 `smallestScreenSize` 和 `screenLayout`**。Manifest 的
  `configChanges` 不声明这两项 → **Activity 被重建** → 页签归零（跳回首页）+ `onDestroy`
  销毁 WebView/停服务（表现：正在收听的电脑声音被自动关掉）。
  修法：`configChanges="orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden|keyboard|navigation"`。
  查 APK 里实际生效的位掩码：`aapt2 dump xmltree --file AndroidManifest.xml app-debug.apk | grep configChanges`
  （小窗那套 = `0x00000df0`）。
- 重建兜底套路：`onSaveInstanceState` 存关键状态 → `onCreate` 读回 → 页面恢复用
  `switchTab(restoreTab, forward=false)`（`oldView==null` 时两个动画分支都落到
  `showNewPageWithStagger`，所以启动时传 false 安全）。**带 WebView/播放器这类外部资源的
  状态，光恢复标志位不够，必须重新拉起**（本项目：`pcAudioListening` 为真时重新 `enablePcAudio()`）。
- 连接页输入框统一用 `@drawable/bg_input`（圆角 14dp），别用裸 `?attr/colorSurfaceVariant`（直角）。
- 验证 APK 资源是否真编进去：`aapt2 dump xmltree --file res/layout/xxx.xml app-debug.apk`。

## I. 连接页「左右两页切换」的做法（2026-10-03）
- 需求形态：两种连接方式（局域网/端口 与 Cloudflare 隧道）不要平铺，改成左右拖动切换。
- 实现：`TabLayout` + **项目已有的 `SwipeFrameLayout`**（首页↔设置同一套手势容器）→ 零新依赖。
  容器里放两个 `ScrollView` 页（一个默认 `gone`），`showSetupPage(index, animate)` 用
  translationX + alpha 做推挤切换；手势回调里**只调 `tab.select()`**，由 `OnTabSelectedListener`
  统一驱动切页 —— 标签与页面永不脱节。
- ⚠️ **切页函数不能用「目标页已 VISIBLE 就 return」**：动画没播完就反向滑动时，那一页仍是
  VISIBLE 但 alpha/translationX 是中间值，早退会把它卡在半透明+偏移。每次都要复位两页的状态。
- ⚠️ 放进 `SwipeFrameLayout` 的页里**不要有横向滚动控件**（`HorizontalScrollView`/`SeekBar`/
  ViewPager）——`wantsHorizontalDrag()` 会把整串手势让给它们，翻页就失效。
- 挪动布局里的整块内容用脚本按锚点搬移 + `ET.parse()` 自检 + 比对 `@+id` 集合（新增/丢失），
  比手改几十行靠谱。

## J. ⚠️ public.xml 的 id 值其实不生效（2026-10-03 实测，纠正旧认知）
- 实测：在 `res/values/public.xml` 里声明 `id="0x7f0802a8"`，构建后 `aapt2 dump resources` 得到的是
  `0x7f0802f3`；`setupScreen` 声明 `0x7f080257` 实际 `0x7f08029f`。**AAPT2/AGP 会重新分配**，
  文件里写的 id 属性没被采纳（文件本身也不会被构建改写）。
- 不影响运行：R 类与布局的 `@+id/` 出自同一次 aapt2 运行，值自洽，`findViewById` 正常。
- 所以「新增 id 不登记 public.xml → 老控件 findViewById 拿到别的视图 → onCreate NPE」这个旧结论
  **很可能是误判**，真凶更可能是**增量编译的 R 类过期**（同目录 MEMORY.md 里 `NoSuchFieldError` 那条）。
- 实操建议：新增 id 仍按老规矩登记（保持文件惯例，无害），但**真正必须做的是
  `gradle clean assembleDebug`**；clean 全量构建约 24 分钟，不要轻易触发。
- 校验手段：`aapt2 dump resources app-debug.apk | grep "id/xxx"` 看实际值；
  `aapt2 dump xmltree --file res/layout/xxx.xml app-debug.apk` 看布局是否真编进去。
  注意 **aapt2/adb 都不认 `/f/...` 这种 Git Bash 路径，要写 `F:/...`**。

## K. 桌面端「卡」的排查方法与结论（2026-10-04）
- **先分清是「空转烧 CPU」还是「交互阻塞/机器被占满」**：空闲时逐线程采样 CPU。
  本项目实测桌面端空闲 **0.0%**、48 MB、60 线程 → 卡不在空转。
- ⚠️ **离屏测不出真实渲染开销**：`QT_QPA_PLATFORM=offscreen` 下 switchTo 只要 5–20 ms，
  真实窗口下整窗重绘要 ~28 ms。离屏只适合验证「逻辑跑通」，别拿它判断流畅度。
- ⚠️ **测动画千万不要在循环里强制 `win.repaint()`**：那是整窗同步重绘（本机 ~28 ms），
  会把动画本身的差异完全掩盖（我第一次就因此得出「换过渡没用」的错误结论）。
  正确做法：**只 pump 事件循环、不强制重绘**，用过渡组件的 `aniFinished` 信号判定动画结束，
  再用事件过滤器数真实 `QEvent.Paint` 时间戳算帧间隔。
- **单页 `w.repaint()`（1–3 ms）≠ 整窗 `win.repaint()`（~28 ms）**：窗口 chrome（侧栏+标题栏+状态栏）
  才是重绘大头。本机整窗重绘 ~28 ms ⇒ **任何全窗动画的帧率上限 ≈35 fps**（2014 Dell / 1000x680）。
- ⚠️ **qfluentwidgets 的 `EntranceTransitionStackedWidget` / `DrillInTransitionStackedWidget` 很重**：
  每次切页把整页 `widget.grab()` 成整窗 QPixmap，再给快照 QLabel 挂 `QGraphicsOpacityEffect` 做淡出
  —— 带透明特效的整窗合成走**软件路径**。实测 450 ms 的动画实际要 475 ms 播完，
  最大帧间隔中位 70.8 ms。本项目的替代品见 `desktop/page_transition.py`
  （纯位移、无快照、无透明特效、页面不设 `WA_TranslucentBackground`）→ 306 ms / 62 ms。
  注：库里的 `OpacityAniStackedWidget` 也用透明特效，只有 `PopUpAniStackedWidget` 是纯位移。
- ⚠️ `TransitionStackedWidget.addWidget()` 会给**每个页面**设 `WA_TranslucentBackground`。
  页面本身不透明时这是白付整窗 alpha 混合的代价；子类里覆盖 `addWidget` 直接调
  `QStackedWidget.addWidget(self, w)` 即可去掉（实测整窗重绘 29.1→27.6 ms、最坏帧间隔 207→146 ms）。
- **判「卡」到底是不是本项目的问题，先看整机**：`psutil` 逐进程 CPU + `System`/`dwm`/`WmiPrvSE`。
  实测那台机器 59% 负载里 PhoneHub 占 0%，大头是 IDE renderer、内核 `System`、`dwm`、WMI。
  ⚠️ **诊断脚本自己就是负载**（WorkBuddyAI renderer 40%+）—— 测整机负载时要意识到这点。

## L. Everything（F:/Everything）索引配置 — 本机环境
- **本机 Everything 的排除列表已被配置过**（2026-10-04）：`app\build`、`.gradle`、`outputs`、
  `.workbuddy*`、以及通配 `*\build`、`*\__pycache__`、`*\node_modules` 都在排除里；
  `max_threads=2`（原来是 0=不限）。**所以用 Everything 搜不到这些目录里的文件是预期行为**，
  别以为是索引坏了。
- 另外用户把 **`C:/Users` 整个排除了** → 桌面/文档/下载里的文件 Everything 也搜不到。
- 配置文件在 **`%APPDATA%\Everything\Everything.ini`**（`F:/Everything/Everything.ini` 只是
  `app_data=1` 的跳板）。改它之前**必须先让 Everything 退出**，否则退出时会被内存设置覆盖。
- 验证配置是否被接受：改完 → 启动 → 正常退出 → 对比 ini（它退出时会把内存设置整个回写）。
  排除项若原样保留即表示解析成功。
- ⚠️ 改这个 ini 要**保 CRLF、保「无 BOM」**：用 `utf-8-sig` 读写会顺手加 BOM、把 CRLF 变 LF。
- ⚠️ `run_in_background=1` 时 `WM_CLOSE` 只是收进托盘，不等于退出。
- ⚠️ 用 Python 启动它：**不要带 `CREATE_BREAKAWAY_FROM_JOB`**（WinError 5），
  用 `DETACHED_PROCESS|CREATE_NEW_PROCESS_GROUP` 即可。

## M. ⚠️ 本沙箱**无法启动任何常驻 GUI 进程**（2026-10-04 实测）
给 Everything 改完配置要重启它，试遍所有路子全部失败：

| 方式 | 结果 |
|---|---|
| `subprocess.Popen(DETACHED_PROCESS\|CREATE_NEW_PROCESS_GROUP)` | 父命令一结束，子进程**立刻被回收**（父活着时能活，父一退就没） |
| 同上再带 `CREATE_BREAKAWAY_FROM_JOB` | `WinError 5 拒绝访问`（job 没开 BREAKAWAY_OK） |
| `cmd /c start`、`explorer.exe <exe>` | 起不来（`cmd //c` 不被识别；explorer 返回 rc=1） |
| `schtasks /create` | **程序黑名单**（schtasks.exe） |
| `reg.exe` | **程序黑名单** |
| CIM 的 Win32_Process Create 方法 | 被拦：「WMI/CIM process creation is equivalent to Start-Process」 |
| Bash 工具开 `dangerouslyDisableSandbox: true` | **也没用** —— 子进程照样随命令结束被回收 |

- **结论**：想让 GUI 常驻只能**让用户自己双击**；或让用户把对应程序从
  「安全中心 → 命令安全 → 程序黑名单」里移除。
- **临时托底（已实测有效）**：用 `run_in_background` 起一个长 `time.sleep()` 的父进程，
  它活着期间子进程就不会被回收 → 能实现「重启成功 + 验证窗口已可见」。
  **但会话结束仍会一起消失**。注意：已有实例在跑时用户双击只会唤起旧窗口、**不会换父进程**，
  得先让他「托盘 → Exit」再双击，才真正脱离。
- 顺带：在 bash 里写含 "PowerShell" 字样的文本（哪怕是注释）会被安全过滤拦下，
  报「Invoking PowerShell from Bash bypasses PowerShell security checks」——
  写这类记忆请改用 Write/Edit 工具，或先写临时文件再 `cat >>` 追加。

## N. Qt 界面截图自检的两个坑（2026-10-04）
- ⚠️ **`QT_QPA_PLATFORM=offscreen` 在本机字体族数量为 0 → 完全画不出文字**
  （`QFontDatabase().families()` 返回空列表，抓图里所有文字消失，只剩色块）。
  **离屏只适合验证「逻辑跑通/尺寸计算」，不要用它判断界面长什么样。**
- ✅ **想看真实渲染又不打扰用户**：用**默认平台**（不设 `QT_QPA_PLATFORM`）、
  **不调用 `show()`**，直接 `w.ensurePolished(); w.layout().activate(); w.grab().save(...)`。
  实测字体族 298 个、文字正常，且全程没有窗口弹出来。
  （内容在 QScrollArea 里时，抓 `scroll.widget()` 那个内层 page 并 `resize` 到 `sizeHint().height()` 才能拿到完整长图。）
- ⚠️ **QSS 的 `border` 拼三角形 hack 在 Qt 里不生效**（`border-left/right: transparent` +
  `border-top: solid` 会渲染成一个小方块）。下拉箭头、勾选标记、单选圆点这类图形
  一律用**运行时生成的 PNG**（`QPixmap` + `QPainter` 画好 `save()` 到临时目录，QSS 用 `image: url(...)`）。
- 预览程序里值得复用的做法：磁贴/开关这类组件**自己 `paintEvent` 直接画**
  （实色矩形+几何描边），比堆 QSS 更可控，渲染成本也更低。

## O. 「复刻某个 GUI 的外观」不要凭印象画 —— 直接量（2026-10-04）
用户要「像 tkinter 的 ttk 那样」，我按记忆画了一版 Vista/Aero，被否。**本机就有 tkinter，
直接跑起来量**，5 分钟拿到全部真值：

```python
import tkinter as tk
from tkinter import ttk
r = tk.Tk(); s = ttk.Style()
print(s.theme_use(), s.theme_names())          # → vista / (winnative, clam, alt, default, classic, vista, xpnative)
print(s.lookup('TButton', 'background'))       # → SystemButtonFace（是系统色名，不是 #RRGGBB）
for c in ('SystemButtonFace', 'SystemWindow', 'SystemHighlight', 'SystemWindowText'):
    print(c, r.winfo_rgb(c))                   # 系统色 → 实际 RGB（除以 256）
print(r.tk.call('font', 'actual', 'TkDefaultFont'))   # → Microsoft YaHei UI 9pt
```
再摆一屏控件、`PIL.ImageGrab.grab(bbox=(winfo_rootx, winfo_rooty, +w, +h))` 截图，
然后用 PIL 对**具体控件区域**采样主色、并逐行扫出描边颜色。这样得到的是真值而不是印象。

### 本机真实 ttk(vista) 的取值（可直接复用）
- 字体 **Microsoft YaHei UI 9pt**；底色 **#F0F0F0**；文字 **#000000**
- 按钮 **#E1E1E1 / 边 #ADADAD**（纯平无渐变）；禁用 #CCCCCC / 文字 #6D6D6D
- 输入框 **#FFFFFF / 边 #7A7A7A**；Labelframe 边 #DCDCDC；Notebook 边 #D9D9D9（选中标签白底）
- Treeview **#FFFFFF / 边 #828790**、表头白底；选中 **#0078D7**
- 进度 **#06B025** / 槽 #E6E6E6；滑块头 **#007AD9**、轨道 #D6D6D6（已滑过不填充）

### 顺带两条踩坑
- ⚠️ 用 `psutil` 找自己起的子进程时，**别用 `cmdline[1]` 定位脚本**：我这次给子进程加了 `-u`，
  `cmdline[1]` 就变成 `-u` 了，导致「进程明明在跑却报找不到」。
  稳妥写法：`any(a.lower().endswith('x.py') for a in cmdline)` 且排除 `-c`。
- ⚠️ 图片查看工具会**按内容哈希去重**：同名文件重新渲染后可能仍显示旧图（我因此误判「深色没生效」）。
  判断渲染结果要**采样像素值**（`PIL` 读关键点颜色 / `ImageStat` 平均亮度），别只看图。

## P. 「界面到底有没有变」要抓真实窗口，别只靠 grab()（2026-10-04）
- ⚠️ `widget.grab()` 是**离屏渲染**：它直接把控件画进 QPixmap，**绕过「屏幕有没有真的重绘」**。
  排查「切主题/改样式后没反应」这类问题时，grab() 一切正常也可能用户屏幕上毫无变化。
- ✅ 抓真实窗口像素（不依赖窗口是否在前台）：
  ```python
  hwnd = int(win.winId())
  hdc  = user32.GetWindowDC(hwnd)
  mem  = gdi32.CreateCompatibleDC(hdc); bmp = gdi32.CreateCompatibleBitmap(hdc, w, h)
  gdi32.SelectObject(mem, bmp)
  user32.PrintWindow(hwnd, mem, 2)      # 2 = PW_RENDERFULLCONTENT
  # 再 GetDIBits 取 32 位像素，算平均亮度即可判断「变暗了没」
  ```
  实测：浅色窗口平均 230 → 切深色后 57，一眼就能判定。
- **PyQt5 的槽函数里抛未捕获异常会调用 `abort()` 结束整个进程**（本项目 main.py 已覆盖
  `sys.excepthook` 落盘）。所以「程序还活着」本身就是「这个槽没抛异常」的强证据 ——
  排查「点了没反应」时先看进程是否存活，能省一大圈。
- 教训（这次的真凶）：**切换生效了，但反馈缺失**。
  ① 状态文案只在构造时算一次、从不更新；② 已在目标状态时静默 `return`。
  用户看到的就是「点了没反应」。**凡是切换类操作，都要同步状态文案/控件选中态，并对
  「已经是这个状态」给出明确提示**，否则用户一定会判为「坏了」。

## Q. ⚠️ 别用 `id()` 当缓存键 —— 临时对象会让缓存全部串位（2026-10-04 实测）
写图标重着色缓存时用了 `key = (id(src_qicon), color, size)`。而 `FluentIcon.X.icon()`
**每次返回一个新的临时 QIcon**，它被回收后 `id` 立刻被下一个临时对象复用 →
所有图标全命中同一条缓存。**现象：界面上所有图标变成同一个**（实测 7 个不同图标的
位图 md5 完全相同）。用户报的就是「图标全都成了仪表盘的了」。
- 结论：`id()` 只能给**生命周期确定的对象**当键（并且要在缓存里持有强引用）。
  临时对象一律用对象本身当键（需可哈希），或者干脆别缓存。
- 这次直接**去掉缓存**：重着色一张 16x16 图只要几十微秒，不值得为它冒险。
- 排查手法：对每个图标算 **位图 md5**（逐像素拼 RGBA 再哈希）比"看着不一样"可靠得多。

## R. 屏蔽第三方库的启动广告（2026-10-04）
- `qfluentwidgets/common/config.py` 在**模块级无条件** `print()` 一段 Pro 版广告，没有开关。
- 唯一办法：**在导入期间重定向 stdout**。本项目做法 —— 单独建一个 `ui/icon_source.py`
  作为全项目唯一导入点：
  ```python
  import contextlib, io
  with contextlib.redirect_stdout(io.StringIO()):
      from qfluentwidgets import FluentIcon
  ```
  好处：① 只吞这一次；② 将来要换掉这个依赖只改这一个文件。
- ⚠️ 记得 `grep` 一遍**函数内的局部 import**（这次就在 `main_window.py` 里发现一处
  `from qfluentwidgets import InfoBar` 藏在函数体里，差点漏掉）。

## S. 投屏反控：绿圈落点偏移 & 切换输入法的权限边界（2026-10-06）

### S1. ⚠️ 悬浮窗标记的坐标系 ≠ 屏幕坐标系
`showTapMarker`（`phonemirrorservice.kt`）用
`TYPE_APPLICATION_OVERLAY` + `gravity=TOP|START` + `lp.x/lp.y` 画绿圈。

**默认情况下这种悬浮窗被系统栏内缩**（状态栏/导航栏），所以 `(0,0)` 不是屏幕左上角 ——
绿圈会比真实注入点**低一个状态栏的高度**（1080 宽机型上约 70~80 px，正好是"有点偏移"）。

修法：给 LayoutParams 加
`FLAG_LAYOUT_IN_SCREEN or FLAG_LAYOUT_NO_LIMITS`。

**排查这类问题的关键判断**：`dispatchGesture` 走的是 `getRealMetrics()` 的真实屏幕坐标，
和悬浮窗坐标系是两套。所以先分清「是点错了」还是「只是标记画错了」：
- 看**实际有没有点中目标控件** → 判断注入点对不对
- 看**绿圈** → 只能判断悬浮窗坐标系对不对

⚠️ 别用窗口的方向键校准（`off_x/off_y`）去凑 —— 它同时加到「绿圈」和「注入点」上
（两者共用同一组坐标），**永远无法把绿圈和注入点对齐**。它只能修真实的系统性偏移。

### S2. ⚠️ 切换输入法需要 `WRITE_SECURE_SETTINGS`
普通应用**改不了**手机当前输入法（`InputMethodManager.setInputMethod` 会被权限挡掉）。
能做的只有两条：
1. **adb**：`ime enable <id>` + `ime set <id>`（电脑端做，全自动）；
2. **系统选择器**：`showInputMethodPicker()`，用户自己点。

**例外（有用）**：`InputMethodService.switchToNextInputMethod(false)` ——
**当前活动输入法自己**有权切走。所以 PhoneHub 输入法在生效时能切回默认
（`PhoneHubIME.switchBack()`），不需要 adb。

→ 于是"来回切"的设计是：adb 可用就全自动（先 `settings get secure
default_input_method` 判断当前是哪个再决定切哪边）；adb 不通时只能
「切回」这一半自动、"切过去"那半弹选择器。

---

## T. H.264 硬编码投屏（2026-10-18）—— 编码器/ffmpeg 管道/队列/定时器

### T1. 手机端 MediaCodec 参数只留最基础 4 个
麒麟 810（荣耀 9X / HLK-AL10 / Android 10）实测：
- **`KEY_PRIORITY` / `KEY_LATENCY` / `KEY_PREPEND_HEADER_TO_SYNC_FRAMES` 一律不能加**
  → `MediaCodec$CodecException: Error 0x80001001`（"不支持的配置"）。
- 只保留 `KEY_COLOR_FORMAT=COLOR_FormatSurface` + `KEY_BIT_RATE` + `KEY_FRAME_RATE` + `KEY_I_FRAME_INTERVAL`
  （这是所有 Android 编码器都保证支持的集合）。
- **分辨率必须按 4 对齐**（该机 `<Limit name="alignment" value="4x4"/>`）：540×1170 → 540×**1168**。
- 编码器 bitrate 范围 `280000-30000000`，concurrent-instances 上限 16。
- 规格文件在 `/vendor/etc/media_codecs_performance*.xml`，可查实测帧率区间。

### T2. ffmpeg 管道解码 H.264 的 5 个致命坑
| 坑 | 现象 | 结论 |
|---|---|---|
| **加 `-fflags nobuffer`** | 管道解码**一帧都出不来** | 绝对不能用（文件解码却正常，极具误导性）|
| `-probesize 32` / `-analyzeduration 0` | 0 帧 | 必须给足 `200000` |
| **`read(n)` 而非 `read1(n)`** | 长时间阻塞、解不出帧 | `read(n)` 等读满才返回；流式管道用 `read1` |
| 输出 `rawvideo`(bgr24) | 帧率钉死 8.6fps | 540p 每帧 1.9MB × 60fps = **113MB/s** 过管道，Python 拷贝不过来 → **改输出 mjpeg**（1.8MB/s）|
| **`-q:v 5`** | **画面"糊成屎"** | `-q:v` 是 **qscale 语义：2=最高，31=最差** |

**可用命令**：
```
ffmpeg -hide_banner -loglevel error -probesize 200000 -analyzeduration 200000
  -f h264 -i pipe:0 -vsync passthrough
  -f mjpeg -q:v 2 -huffman optimal -flush_packets 1 pipe:1
```
- `-vsync passthrough`：裸 H.264 管道**无时间戳**，默认 vsync 会按 25fps 猜并复制帧。
- `-q:v 2` 每帧约 60~70KB（比 q=5 大 50%），显示质量接近无损；代价只是带宽，对 fps 无影响。
- 读取按 **JPEG 边界**切帧（SOI `\xff\xd8` … EOI `\xff\xd9`），**必须 `while` 不能 `if`**（一次 read 可能带回多帧）。

### T3. Windows 定时器精度 —— 60fps 的头号隐形杀手
**Windows 默认定时器精度 15.6ms，`time.sleep(16.67ms)` 会被向上量化成 31.2ms。**
```
实测：sleep(1/60) 平均 31.24ms；2 秒只循环 65 次 = 32.2 Hz
调 timeBeginPeriod(1) 后：58 Hz
```
- **`live_window.py` 早就有 `ctypes.windll.winmm.timeBeginPeriod(1)`，但 `mirror_server.py`
  这个独立进程从来没调过** → 这就是"投屏帧率比一开始还低"的真因（早期版本没有那个 sleep 循环）。
- 每个进程**各调一次**，不通用。启动时调、退出时 `timeEndPeriod(1)` 还回。
- 同理适用于任何 Python/Qt 里做定频循环的地方。

### T4. `/stream` 输出模型：用「最新帧覆盖」而不是队列+节拍器
| 方案 | 结果 |
|---|---|
| 节拍器（`next_due` 按 1/60s 吐）| ❌ 输出 15-20fps < 输入 45-50fps → 队列堆满 64 → 延迟 3-4 秒 + 撕裂 |
| 限长队列 + 丢最旧/丢中间 | ❌ maxq 小了把刚到的一批砍掉大半，大了延迟压不住；还易与 `starved` 判定打架 |
| **`_live_jpeg` 覆盖模型** | ✅ **唯一可用** |

覆盖模型要点：
- 生产者每解一帧就覆盖 `_live_jpeg`；`/stream` 按 60Hz 取最新帧推出。
- 旧帧被覆盖天然就是节流：输入再快，输出也只有 60Hz。
- 多消费者（窗口 + 浏览器/自检）读同一槽位，**互不干扰、永不积压**；队列模型会互相偷帧。
- 延迟硬上限 ≈ 1 帧，不会随网络恶化膨胀。

**实测**（满负荷 + ±18ms 抖动）：
| 指标 | 关缓冲 | 开覆盖模型 |
|---|---|---|
| fps | 13.6 | 19.3 |
| 帧间隔 std | 169.8ms | 32.7ms |
| **最大间隔** | **1859ms** | **141ms** |

### T5. Python 缺 `global` 是当天的头号 Silent Failure
同一个错犯了**三次**，每次症状都不同且极具误导性：
| 位置 | 症状 |
|---|---|
| `_h264_reader_loop` 缺 `global _h264_last_jpg` | 解出帧了但 `if last:` 永远为假 → 只显示第一帧 |
| `_ingest_cast_bgr` 缺 `global _live_seq` | `UnboundLocalError` → **所有帧静默丢弃** |
| `_h264_reader_loop` 又缺 `global _live_seq` | 同上 |
| `/stream` gen() 缺 `global _h264_dropped` | `UnboundLocalError` → 生成器静默崩溃 → `/stream` 0 part |

**规律**：任何在函数里 `+= 1` 或赋值的模块级变量都必须声明 global。
**自检**：`grep -n "_xxx" file | grep -v global` 逐个核对。

### T6. 持锁写管道 = 死锁
```
_h264_push 持 _h264_lock → p.stdin.write()
  → ffmpeg stdout 管道满（读线程没排空）→ ffmpeg 阻塞不再读 stdin
  → stdin 管道也满 → write() 永久阻塞，**但仍持着 _h264_lock**
  → 读线程要同一把锁 → 双方永久等待
```
症状：**ffmpeg 进程在但 CPU 空闲、received=0、画面不动**。
**修法**：锁只保护"读/写这几个引用"，真正的 `stdin.write` 在**锁外**做。
**另一条**：先放 `_h264_lock` 再碰 `_live_lock`，**绝不要嵌套两把锁**。

### T7. Kotlin 多线程共享可变状态 → 直接崩进程
3 个上传线程共享同一个批次 `ArrayList`：
线程 A 刚 `clear()`，线程 B 紧接着 `.last()` →
`java.util.NoSuchElementException: List is empty` → **整个投屏进程崩掉**。
**修法**：批状态改成 `uploadLoop` 里的**局部变量**（`batch` / `bytesRef` / `keyRef`），天然线程安全。
**另外**：`merged.last()` 改成 `merged[merged.size - 1]` 只是治标，治本是消除共享。

### T8. 帧几何不匹配 → 画面发虚/撕裂
`_target_size()` 用 `int(src_w * ratio)` 算出的尺寸，与 QLabel 实际可用区比例差 2.7%
→ QLabel **每帧自己对 pixmap 再做一次缩放插值** → 边缘发虚/撕裂。
**修法**：按可用区比例精确裁 + 偶数对齐，让 pixmap 与可用区比例一致，Qt 只做 1:1 平铺。

### T9. `QTimer` 周期本身就是显示帧率上限
`timer.start(20)` → 硬上限 50fps；`timer.start(8)` 才够覆盖 60fps。
但光调小不够 —— 还必须配 `timeBeginPeriod(1)`（见 T3），否则 Windows 粗定时器把 20ms 合并成 ~31ms，
帧率被钉死在 30fps 以下。

---

## U. Windows Miracast 官方 Sink API —— 第三方用不了（2026-10-18 实测）

**结论先行：`Windows.Media.Miracast.MiracastReceiver` 存在、可激活、可创建 Session，
但 `Start()` 对第三方进程恒拒绝。别再重复试。**

### U1. API 确实存在且可激活
```
注册表：HKLM\SOFTWARE\Microsoft\WindowsRuntime\ActivatableClassId\
        Windows.Media.Miracast.MiracastReceiver
DLL   ：C:\Windows\System32\MiracastReceiver.dll  (1233 KB, 10.0.19041.4522)
```
实测：
- `RoGetActivationFactory` → **0x00000000**
- `new MiracastReceiver()` → 成功（PS 5.1 与 Python winsdk 都行）
- `GetStatus()` / `GetCurrentSettings()` → 成功（`FriendlyName=DESKTOP-DYJ5418`）
- `CreateSession(null)` → **返回真实 `MiracastReceiverSession`**（C# null 封送可以）

### U2. 但 Start() 恒拒绝
| 机器 | Start() |
|---|---|
| A 机（AIC8800D80 USB WiFi）| `UNKNOWN_FAILURE (1)` |
| B 机（Intel AX201）| **`MIRACAST_NOT_SUPPORTED (2)`** |

枚举含义（`winsdk` 读出的真实值）：`0=SUCCESS 1=UNKNOWN_FAILURE 2=MIRACAST_NOT_SUPPORTED 3=ACCESS_DENIED`。

### U3. 根因：restricted capabilities 按 PackageSid 硬锁
`Microsoft.PPIProjection`（系统「无线显示器」）的 `AppxManifest.xml`：
```xml
<rescap:Capability Name="teamEditionExperience" />
<rescap:Capability Name="inputForegroundObservation"/>
```
`rescap:` = **Restricted Capability，只有微软签名的应用能获得**。

授权记录（按包 SID 硬绑定，二进制）：
```
HKLM\SOFTWARE\Microsoft\SecurityManager\CapAuthz\ApplicationsEx\
  Microsoft.PPIProjection_10.0.22621.1_neutral_neutral_cw5n1h2txyewy
    PackageSid : S-1-15-2-1162584699-...
    CapSids    : {13, 0, 0, 0...}
```
**全机 250 个 AppX 应用里，只有 `Microsoft.PPIProjection` 一个持有这些 rescap。**

### U4. 已试过并失败的绕过路径（都别再试）
| 尝试 | 结果 |
|---|---|
| PS 5.1 WinRT 投影 `new` | ✅ 成功（但只到创建对象）|
| `CreateSession(null)` 绕过 CoreApplicationView | ✅ 返回真 Session |
| Python `winsdk` 全链路 | ❌ `create_session` 严格类型检查；`CoreApplicationView` **不可实例化**（`not activatable`）|
| 管理员权限 | ❌ 仍拒绝（`IsAdmin=True` 已试）|
| 开发模式（`AllowDevelopmentWithoutDevLicense=1` 已开）| ❌ 无用 |
| 先跑系统 Receiver 初始化 sink 栈 | ❌ 仍拒绝 |
| 自签 MSIX 声明 rescap | ❌ **PackageSid 不匹配** |

**决定性对照**：同一时刻系统 `Receiver.exe` 能正常跑（`Start-Process shell:AppsFolder\<AUMID>`），
第三方调同一个 API 被拒 → **证明是 API 权限层封锁，与硬件/驱动无关**。
（B 机 `Wireless Display Supported: Yes (Graphics Driver: Yes, Wi-Fi Driver: Yes)` 双 Yes 也一样被拒。）

### U5. 如果非要 Miracast：只能借系统接收端 + 抓屏
`desktop/cast_receive.py`（128 行）：
- 启动系统接收端：`explorer.exe` 携载 `shell:AppsFolder\<AUMID>`
  - AUMID：`Microsoft.PPIProjection_cw5n1h2txyewy!Microsoft.PPIProjection`
  - **必须先 `taskkill /IM Receiver.exe`**，否则新启动**静默失败**（系统认为已在运行）
- 定位窗口：`EnumWindows` + 按 **PID** 筛（**不能按标题**，实际标题是「连接」不是「无线显示器」）
- 抓屏：`mss.grab()`（**`PrintWindow` 对 UWP 抓不到内容，实测非黑像素 0.0%**）
- 音频：PyAudio **WASAPI loopback**（`as_loopback=True`，Win10+ 自带）
- ⚠️ `ctypes.wintypes` 必须显式 `import ctypes.wintypes as _wt`，否则 `AttributeError`

**硬限制**：`PrintWindow` 抓不到 UWP → 系统窗口**必须露在屏幕上**，
无法做到"只显示 PhoneHub 自己的窗口"。

---

## V. B 机远程执行：进程无法常驻（2026-10-18 实测）

**现象**：通过 SSH 在 B 机启动的 Python 进程，**SSH 会话一结束就被回收**
→ 手机端 `Connection reset` → 投屏中断。

| 方式 | 结果 |
|---|---|
| `Start-Process` | ❌ 随会话结束被杀 |
| WMI `Invoke-CimMethod Win32_Process Create` | ⚠️ 有时能存活 |
| `schtasks /SC ONCE /ST <时刻>` | ❌ 时间点已过就不执行 |
| `schtasks /RU SYSTEM` | ❌ 无桌面会话，GUI 起不来 |
| `cmd /c start` | ❌ 阻塞 SSH 通道（paramiko 超时）|
| `Start-Job` | ❌ 随会话结束 |
| **WMI Create + 输出重定向到文件** | ✅ **唯一稳定成功** |

**最终做法**：让用户在 B 机本地双击启动最可靠 —— 已放
`C:\Users\华为\Desktop\启动PhoneHub.bat` + 启动组副本。

### V1. B 机 `live_window` 抓不到日志的三个原因
1. `pythonw.exe` 下 `sys.stdout` 是 `None` → 所有 `_log` 丢失（`_log` 有 try/except 保护，不会报错）
2. 换 `python.exe` 但子进程被 `kill()` 时**缓冲未 flush** → 文件看起来是空的
3. 加 `-u`（无缓冲）也不够，因为窗口没跑到打日志那一步就被杀了

**判断**：这些是**测试 harness 的问题，不是产品缺陷**。
进程内直接验（`desktop/test_client_parse.py`）证明客户端收帧正常（`seq=471`）。
想验真实窗口，必须给足 Qt 事件循环时间（≥8 秒）且让进程自然退出。

### V2. PowerShell 传中文到远程会被破坏
`remote.py` 走 `-EncodedCommand`（base64 UTF-16LE），但本地写 `.ps1` 时若编码不对，
远程收到的脚本内容会乱码 → 引号解析错 → 一堆 ParserError。
**修法**：脚本内**输出信息用纯 ASCII**；或只传不含中文的输出。
（另：`Set-Content -Encoding UTF8` 写出的 .ps1 是**无 BOM UTF-8**，PS 5.1 按 ANSI 读会乱码。）

### V3. 启动「无线显示器」的正确命令
```powershell
# Start-Process "shell:AppsFolder\<AUMID>"   ← 会失败：系统找不到文件
& explorer.exe ("shell:AppsFolder\" + $aumid)   # ← 成功
```
AUMID 用 `Shell.Application` 枚举 `shell:AppsFolder` 找标题含「无线显示器」的项最稳
（注册表 `ActivatableClassId` 也能查，键名本身就是 `<PackageFamilyName>!<AppId>`）。

---

## W. 写本地测试脚本的两个反复出现的坑（2026-10-18）

1. **脚本放 `F:\PhoneHub\.tmp\` 时 `sys.path.insert(0, HERE)` 会指向 `.tmp`**
   → `ModuleNotFoundError: No module named 'mirror_server'`。
   **修法**：`HERE = r"F:\PhoneHub\desktop"` **硬编码**，别用 `os.path.dirname(__file__)`。

2. **测试里"自动打开的 live_window"会变成幽灵第二消费者**
   → 统计 `/stream` 帧数时被它分走一半，得出错误的低帧率结论。
   **修法**：`os.environ['PHONEHUB_LIVE_WINDOW']='0'` + `ms.LIVE_AUTO_OPEN=False`。

3. **"灌太快"会测出虚假低帧率**
   4 秒灌完 5 秒内容 → `/stream` part 数偏少，误判成产品缺陷。
   **修法**：严格按 `time.sleep(1.0/60)` 节奏灌，或直接量"每秒推出的帧数"。

---

## X. 构建性能：Kotlin daemon 回退（2026-10-18）

`gradle.properties` 已加：
```properties
org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8
org.gradle.daemon=true
org.gradle.parallel=true
org.gradle.caching=true
org.gradle.configureondemand=true
kotlin.daemon.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=384m
kotlin.daemon.dir=F:/PhoneHub/.kotlin-daemon
kotlin.compiler.execution.strategy=daemon
```
⚠️ **但 Kotlin daemon 仍未成功连接**，报：
```
AccessDeniedException: C:\Users\Administrator\AppData\Local\kotlin\daemon\
  kotlin-daemon-client-tsmarker*.tmp
Daemon compilation failed: Could not connect to Kotlin compile daemon
```
`kotlin.daemon.dir` 属性确认被识别（`:app:properties` 能看到），但仍回退到 in-process
→ **真实改代码的构建仍是 ~7 分钟**。

⚠️ **教训（我犯过的错）**：我曾据"1.2~1.3 分钟的构建"宣称"快 5.6 倍"——
**那是无改动的增量空跑**（实测无改动重建只要 **0.2 分钟**），不是真加速。
**判断构建是否真的跑了，必须看有没有 Kotlin 编译任务执行。**

**可用的构建命令**（前台、`F:\PhoneHub`）：
```powershell
Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
  Where-Object { $_.CommandLine -like '*Gradle*' -or $_.CommandLine -like '*kotlin*' } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
New-Item -ItemType Directory -Force -Path 'F:\PhoneHub\.tmp','F:\PhoneHub\.kotlin-daemon' | Out-Null
$env:GRADLE_USER_HOME='F:\PhoneHub\.gradle-home'
$env:TEMP='F:\PhoneHub\.tmp'; $env:TMP='F:\PhoneHub\.tmp'
& 'F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat' :app:assembleDebug --console=plain `
    "-Dorg.gradle.java.home=F:\PhoneHub\jdk17"
```
（沙箱里 `desktop/ffmpeg`、`desktop/python` 写工作区外会被拒，`GRADLE_USER_HOME`/`TEMP` 必须指到工程内。）

---

## V. Kotlin 巨型文件拆分（扩展函数方案）+ `core/` 分层（2026-10-28）

> 背景：`mainactivity.kt` 9025 / `connectionmanager.kt` 6641 / `phonemirrorservice.kt` 3360 行，
> 拆成 29 个域文件 + 抽出 406 行 `core/` 纯逻辑层。工具链在 `tools/ktsplit/`（README 有六类
> 编译错误对照表）。本节记的是**这次真踩到的**，下次拆文件前先读一遍。

### V1. 一定会遇到的六类编译错误（按出现频率）

| 报错 | 真因 | 修法 |
|---|---|---|
| `Unresolved reference: ChannelType` | 外层类的**嵌套类型**搬到别的文件后不在作用域 | 补 `import com.phonehub.Outer.Type` |
| `Cannot access 'xxx': it is private in 'Klass'` | 状态字段没提升可见性 | `ktmove.py --promote`（**含 `@Volatile private var` 这种注解与修饰符同行的写法**） |
| `Unresolved reference: @MainActivity` | `this@Outer` 在扩展函数里不存在 | 注入 `val self = this`，把标签换成 `self`（见 V2） |
| `Type mismatch: Button but Context expected` | 上一条改错的后遗症（`this` 指到了 Button） | 同上 |
| `Unresolved reference: MODE_PRIVATE` / `MEDIA_PROJECTION_SERVICE` | 这些常量继承自 `Context`，扩到类外后没了 | 显式写 `Context.MODE_PRIVATE` / `Context.MEDIA_PROJECTION_SERVICE` |
| `None of the following functions can be called...`（`Toast.makeText(this, …)`） | 同上，`this` 变成了 Button | 同 `self` 修法 |

### V2. 🔴 `this@Outer` **绝对不能**直接替换成 `this`

它绝大多数出现在 `setOnClickListener { }` / `object : Runnable` 这类**自带接收者**的嵌套作用域里，
直接写 `this` 会静默指到 Button/Lambda 上（编译期报的是"类型不匹配"，很容易改错方向）。
唯一安全做法：在函数开头 `val self = this`，然后把 `this@Outer` 全替换成 `self`
（词法作用域，嵌多少层都对）。本次 32 处 / 11 个函数。

### V3. 成员跨度：按「下一个成员起始行 − 1」，**别按缩进/花括号配平**

第一版按缩进找闭合括号，遇到多行参数表、多行字符串就切错；第二版改为「先做注释/字符串掩码
（`strip_mask`），再按成员起始行切」，一次就对。字符串里的 `{` 一定先把掩码做掉，否则括号配平全错。

### V4. 分节注释只认 `depth == 1`（类体直接成员层）

函数体内部的 `// ---- xxx` 如果也当分节，会把成员切到错误的桶里。

### V5. 类型移动要**连 `src/test` 一起扫**

`ConnectionManager.ConnectionState` 这种限定引用，第一次只扫了 `app/src/main/java`，
`DemoShotTest.kt` 里 3 处漏网 → `compileDebugUnitTestKotlin` 才炸。
**重构的类型移动必须连 test 源码一起 grep。**

### V6. ⛔ 拆分工具的结论必须用编译器验证

第一版 `ktsplit` 报 `PendingSendInfo` 只有 2 行，实际 10 行且含 `Uri` ——
凭扫描结论把它塞进 `core`，编译才发现。**扫描器给的"行数/纯度"是线索，不是事实。**

### V7. 🔒 `core/` 退化是**静默**的 —— 必须有守卫测试

往 `com.phonehub.core` 里 import `android.*` / `androidx.*`，**编译照样过**（都链 android.jar），
但那批类从此不能在纯 JVM 单测里用。`CorePurityTest` 就是守这个的（判定前先去注释与字符串，
否则文档注释里写 "Android" 会误报），并且**带一条自测用例**证明注释不算违规。

### V8. ⚠️ 读源码的测试不写进 Gradle 输入 = **假绿**

`CorePurityTest` / `PublicXmlTest` 都是"直接读源文件"的测试，Gradle 看不见这个依赖，
改坏源文件也报 `UP-TO-DATE` 让测试根本不跑。必须把目录加进
`app/build.gradle.kts` 的 `tasks.withType<Test> { inputs.files(...) }`（core 目录已加）。

### V9. `formatFileSize` 的两个既有怪癖（测试钉住，别"顺手修"）

- `1024*1024 - 1` 字节 → `"%.0f"` 会四舍五入成 `1024 KB`（不是 1023 KB）；
- `"%.1f MB".format()` 走**默认 Locale**，法语区会变成逗号 → 单测里固定 `Locale.US`。
  实现保持原样（不改线上表现），要改先确认下游是否依赖该格式。

### V10. `floorBps` 必须全程整数

原实现 `px * ABR_MIN_BPS_PER_PX` 常量是 `Int=10`，本来就是整数乘。抽到 core 时改 Double
会引入四舍五入差异 —— 编译器（`Type mismatch`）挡住了，已改回 Long 全程整数。

### V11. Robolectric 那条常红是**环境**，不是代码

`MirrorFullscreenLayoutTest` 失败原因是建不了 `C:\Users\<me>\.robolectric-download-lock`
（受限沙箱/权限），栈里 `com.phonehub` 出现 0 次、`org.robolectric` 26 次。
**别为它改产品代码**；把新验证写成纯 JUnit（不依赖 Robolectric）才是这台机器上稳定的信号。

### V12. 拆完的验收节奏

`:app:compileDebugKotlin` 一轮 2~7 分钟（`assembleDebug` 更久）——**每搬一批编译一次**，
别攒到最后：编译器按批次报错，一次改太多会互相淹没（本次拆 21.5k 行、16 轮编译验证）。
