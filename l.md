# PhoneHub 会话记录（2026-10-02）

> 工作目录：C:/PhoneHub
> 设备：荣耀 9X (HLK-AL10, Android 10)，192.168.3.60:5555
> 电脑 IP：192.168.3.9

---

## 一、会话任务清单

| # | 用户请求 | 结果 |
|---|---|---|
| 1 | 投屏支持 Cloudflare；切主题后组件不变；底栏焦点圈劣质；底栏切换动画方向；按钮主题换一个 | 完成 |
| 2 | 打包 | 完成（途中修 2 个编译错误） |
| 3 | 签名不一致，安装失败 | 完成 |
| 4 | 底部条焦点不对、切换动画不对 | 完成 |
| 5 | 底栏焦点纯绿盖图标、切换动画没了、主页进退太快、剪贴板改坏、组件渐显顺序、扩散动画层次 | 完成 |
| 6 | 安装 | 完成 |
| 7 | 组件在渐显前颜色不对 | 完成 |
| 8 | 底栏焦点飘最左、颜色不对、动画要 Q 弹 | 完成 |
| 9 | 底部条切换界面生硬 | 完成 |
| 10 | 加左右滑动切换 | 完成 |
| 11 | 滑动不跟手 | 先改真跟手，后按用户要求还原 |
| 12 | 动画没了 | 完成 |
| 13 | 依然没有动画 | 定位：改动未装上（设备离线） |
| 14 | 代码换回最一开始不跟手的版本 | 完成 |
| 15 | git（提交推送） | 完成 |
| 16 | 组件渐显有概率消失、卡一会闪现 | 完成 |
| 17 | 保存对话到 l.md | 本文件 |

---

## 二、核心修复详解

### 2.1 投屏支持 Cloudflare 隧道

问题：投屏原先只走局域网 http://<ip>:<port>，隧道地址（带协议和路径）塞不进去。

手机端 phonemirrorservice.kt：PcSender 新增 base 属性

    val base: String
        get() = if (ip.startsWith("http://") || ip.startsWith("https://"))
            "${ip.trimEnd('/')}/$port"
        else
            "http://$ip:$port"

/upload、/audio_start、/audio、/mode、/stop 五处全部改走 s.base。

目标列表：隧道地址带协议，塞不进 ip:port 集合，改为直接作为单目标。

connectionmanager.kt 的 getPcHostForMirror()：PAW 通道下返回隧道根（原来返回 null）。

probeMirrorServer() 探活 URL 支持隧道形式。

桌面端 screen_mirror.py：cloudflare 通道下下发隧道地址，而不是局域网 IP。

部署要求：cloudflared ingress 里要加一条 <公网地址>/5423 到本机 5423 的转发规则。

---

### 2.2 切换主题后旧配色残留

根因：各页面的内联 QSS 是构造时用当时的 _c() 拼成字符串设死的，切主题只换了 qfluentwidgets 全局主题，已建好的控件不会重算。

修复：settings.py 新增 _repolish_all()

    win = self.window()
    for w in win.findChildren(QWidget):
        w.style().unpolish(w)
        w.style().polish(w)
        w.update()
    for p in pages:
        fn = getattr(p, "refresh_theme", None)
        if callable(fn): fn()

给 dashboard.py、location_map.py、notifications.py、push_web.py、remote_control.py 补了 refresh_theme()。

---

### 2.3 底栏焦点（多个独立 bug）

① 位置贴栏底：selectBottomItem() 只设了 indicator.x，从没设过 y；XML 里 indicator 是 gravity=bottom + marginBottom=6dp。
修复：布局改 start|center_vertical，代码补 top = (bar.height - h) / 2。

② 盖住图标：XML 里 indicator 有 android:elevation=2dp —— FrameLayout 里带 elevation 的子 View 会被抬到同层无 elevation 的兄弟之上。
修复：去掉 elevation。

③ 焦点飘最左：bar.post {} 执行时子项可能还没测量完，target.width == 0，算出的 left 被 coerceAtLeast(0) 夹成 0。
修复：布局未就绪时 items.post { selectBottomItem(index, animate) } 重试。

④ 颜色：原来是 0x33（20%）不透明度，深色底上几乎看不见。
修复：改 0x40 填充 + 0x59 同色 1dp 描边。

⑤ 动画生硬：x 轴 OvershootInterpolator(1.35f) 380ms（Q 弹），y 轴 DecelerateInterpolator(1.6f) 260ms（不参与回弹）。

---

### 2.4 页面转场动画

底栏切换（slide=true）：联动推挤 —— 新页面从 ±width 滑到 0，旧页面向反方向滑出 30% 并淡出到 alpha=0.72，用 0.85 倍时长收尾。

方向规则：forward = index > fromTab（主页 0 到设置 16 从右往左，反之从左往右）。

主页进退（圆形揭示）：REVEAL_MS 480 改为 780ms，进出对称。

扩散层次感：新增 addRevealScrim()，在页面最底层（index 0）盖一层 colorBackground + alpha=0xC0 的深色底，跟着圆形裁切一起被裁。

关键：不能 bringToFront() —— 盖在组件上方会让组件淡入前的颜色不对、淡入后又被压暗。

---

### 2.5 组件渐显（staggerChildrenIn）

顺序：collectStaggerItems 是深度优先遍历，顺序取决于视图树结构。修复：按 getLocationOnScreen()[1] 排序，保证严格从上到下。

时长：单项 220ms，STAGGER_BUDGET_MS 1000ms，STAGGER_START_MS = REVEAL_MS * 55 / 100。

---

### 2.6 开关改 Material You

根因：布局写的是 <Switch>，在 Material 主题下被 inflate 成 android.widget.Switch，读的是老式 switchStyle。

修复：改成 com.google.android.material.materialswitch.MaterialSwitch（两处：page_remote.xml 的 swPcAudio、page_settings.xml 的 swShowInRecents）。

配色按 M3 语义：选中时轨道 = 强调色、滑块 = #10131A；未选中时轨道 = colorSurfaceContainerHighest、滑块 = colorOutline。

---

### 2.7 按钮观感

从「亮蓝实心 + 纯黑文字 + 26dp 圆角」改成 M3 tonal：

- styles_phonehub.xml：底色 ?attr/colorPrimaryContainer，文字 ?attr/colorOnPrimaryContainer，圆角 26 改 14dp，高度 52 改 48dp
- styles.xml 补 colorPrimaryContainer (#2b3a55)、colorOnPrimaryContainer (#a9c7ff)、colorOutlineVariant
- nativebuttonkt.kt 的 applyDarkTheme 同步走同一套容器色

---

### 2.8 剪贴板组件不显示

根因：AppBackground.softenChildren() 无差别递归，把卡片内部用 setBackgroundColor(colorBackground) 做的输入框背景也清成了透明 —— 那些控件的颜色值恰好等于 PAGE_BG。

修复：只在 depth <= 1 处理（参数从 isRoot: Boolean 换成 depth: Int）。

---

### 2.9 左右滑动切换

新增 SwipeFrameLayout.kt（最终版，不跟手）：

- 只在抬手时判定：横向位移 > 3 倍 touchSlop、横向 > 纵向 1.6 倍
- 通过 onSwipe(+1/-1) 回调方向
- swipeEnabled 只在首页(0)/设置(16) 开启

mainactivity.kt：handlePageSwipe(dir) 调 switchTab(target, forward, slide = true)。

曾尝试跟手版（拖拽时目标页跟手指走），用户反馈问题多，最终还原为非跟手版。

---

### 2.10 组件渐显有概率消失（最后一个修复）

根因：addRevealScrim() 往 newView 里 addView 会再次触发 requestLayout，于是 doOnPreDraw 的 lambda 再跑一遍 —— 整套入场序列被重复启动：

- 多个 scrim 叠加，颜色越来越深
- staggerChildrenIn 把已淡入一半的项重新置 0
- 两次 circularReveal 互相 cancel

表现：有概率渐显直接消失、卡一会再突然出现。

修复（3 处）：

① 一次性标志，整套序列只跑一次：

    val revealStarted = booleanArrayOf(false)
    newView.doOnPreDraw {
        if (newView.parent == null || revealStarted[0]) return@doOnPreDraw
        revealStarted[0] = true
        ...
    }

② 每项先 cancel 旧动画 + withEndAction 兜底 alpha=1

③ addRevealScrim 先清理残留 scrim（id: ph_reveal_scrim）

---

## 三、签名问题

现象：adb install 报签名不一致。

根因：手机上装的是 Android Debug 签名（CN=Android Debug，SHA-256 53D3C517...），对应 %USERPROFILE%/.android/debug.keystore。AGP 跑出来的 app-debug.apk 本来就是对的；打包时多此一举用 phonehub.keystore 又签了一遍，变成 CN=PhoneHub，对不上。

修复：用 debug key 重签（或干脆不重签）。

结论：以后打包直接用 app/build/outputs/apk/debug/app-debug.apk，不要用 phonehub.keystore 重签。

---

## 四、编译错误记录

| 错误 | 位置 | 修复 |
|---|---|---|
| Val cannot be reassigned | mainactivity.kt Spinner | popupBackground 在 Kotlin 里是只读属性，改用 setPopupBackgroundDrawable(...) |
| Unresolved reference: setPopupBackground | 同上 | 正确 setter 名是 setPopupBackgroundDrawable |
| 增量编译缓存根路径不一致（F: vs C:） | Kotlin IC | 清掉 app/build/snapshot 和 app/build/kotlin |

---

## 五、Git 记录

| commit | 说明 |
|---|---|
| 530b49c | 投屏支持 Cloudflare 隧道 + 主题/底栏/转场动画与 M3 控件修正（20 文件，+637/-191） |
| 3a88c1a | 修渐显动画有概率消失：doOnPreDraw 被重复触发导致入场序列跑多遍（2 文件，+37/-13） |

远端：https://github.com/duyuzhendyz/PhoneHub.git，分支 master，已同步。

工作区残留：未跟踪文件 bf.md（更早会话的总结文档，未入库）。

---

## 六、产物清单

| 文件 | 说明 |
|---|---|
| outputs/PhoneHub_reveal_fix_20261002.apk | 渐显动画修复版 |
| outputs/PhoneHub_swipe_nofollow_20261002.apk | 滑动还原为非跟手版 |
| outputs/PhoneHub_swipe_v4_20261002.apk | 跟手版（已弃用） |
| outputs/PhoneHub_M3switch_20261002.apk | M3 开关版 |
| app/build/outputs/apk/debug/app-debug.apk | 最新构建 |

签名：全部 CN=Android Debug，SHA-256 53d3c517c01f9eeb3803c2e3608b638b7f288bd763d3cd50d6fd0cc73d5ff2b8，可覆盖安装。

---

## 七、遗留问题

| 项 | 状态 |
|---|---|
| 手机无线调试 | 已离线（adb tcpip 5555 重启即失效），需重新开启才能装机 |
| 多次修复是否真机生效 | 未验证 —— 设备离线期间的所有改动都只过了编译，没在真机跑过 |
| bf.md | 未跟踪，未决定是否入库 |

---

## 八、调试经验

| 手法 | 用途 |
|---|---|
| findstr /n /c:"关键词" | 定位函数、字段、调用点 |
| read_file offset/limit | 大文件分段读 |
| edit_file + 唯一锚点 | old_string 加长到唯一，避免误替换 |
| Python 脚本替换 | edit_file 因缩进/转义反复失败时改用脚本 |
| git diff --stat / git log --oneline | 确认改动范围和历史 |
| apksigner verify --print-certs | 验证签名指纹 |

踩过的坑：

1. edit_file 报「未找到 old_string」但提示「去掉所有空白后能匹配上」—— 是 CRLF/LF 差异，改用 Python 脚本替换
2. 工具调用块格式写错（JSON 里混入非参数键）—— 该轮调用未执行，需重发
3. adb connect 超时（10060）—— 手机端无线调试已关闭，非网络问题
4. for /L %i in (...) 在 cmd 里百分号只写一个（不是 %%i）
5. write_file 写入超长内容（>20KB）会 JSON 解析失败 —— 改用 edit_file 分段追加
6. 命令行 gradlew 长时间无输出、被客户端判超时 —— 用 `start /b cmd /c "gradlew.bat assembleDebug > _ad.log 2>&1"` 后台跑，再轮询日志
7. `adb install -r` 报空错误 —— 是版本号不升反降，加 `-d` 允许降级即可装
8. 卡住时的正确姿势：先 `gradlew :app:compileDebugKotlin` 只验编译（快），别每次全量 assembleDebug

---

## 九、本轮续做（2026-10-02 晚）

### 9.1 页面入场动画丢失的真正原因

上一轮把渐显消失归到 doOnPreDraw 重复触发，但还有一层：addRevealScrim 往页面里
addView 一层 MATCH_PARENT 的深色 View。页面根是垂直 LinearLayout 时（剪贴板、首页、
文件传输等），这会挤走原有内容并重排版，正在跑的 circularReveal 被打断 ——
表现就是「除 FrameLayout 根的页面外，其它界面进入动画都没了」。

修复：不再往页面里 addView，改为**临时替换页面 background** 为深色 ColorDrawable；
揭示结束后用 TransitionDrawable 交叉淡回原背景，再 postDelayed 还原成原 drawable。
涉及 addRevealScrim / fadeOutRevealScrim / 新增 revealScrimColor()，页面根不变。

### 9.2 本轮结果

| 项 | 结果 |
|---|---|
| 编译 | :app:compileDebugKotlin BUILD SUCCESSFUL |
| 打包 | assembleDebug BUILD SUCCESSFUL（增量，5s） |
| 签名 | CN=Android Debug，SHA-256 53d3c517...2b8，与线上一致 |
| 归档 | outputs/PhoneHub_reveal_bg_20261002.apk (12.4 MB) |
| 安装 | adb install -r -d → Success（设备 192.168.3.60:5555 已重连） |
| 运行 | pid 12788 存活，mCurrentFocus=com.phonehub/.MainActivity，无 FATAL |
| Git | 1695117 已推送 origin/master |

### 9.3 遗留

| 项 | 状态 |
|---|---|
| 手机无线调试 | 本轮已重连成功；仍会在重启后失效 |
| 入场动画观感 | 已装机，待用户在真机确认 |
| bf.md | 仍未跟踪，未决定是否入库 |

---

## 十、动画速度滑动条（2026-10-02 深夜）

需求：把动画速度做成滑动条放到设置里，保存生效。

### 10.1 实现

**设置页**（page_settings.xml，放在「显示设置」卡片内、后台任务开关下方）：
SeekBar `seekAnimSpeed`（max=15）+ TextView `tvAnimSpeed` 显示当前倍率。

**倍率映射**：进度 0..15 → 0.5×..2.0×，步进 0.1×，1.0× 为默认（进度 5）。

**Kotlin（mainactivity.kt）**：
- 新增 `animScale()`：从 phonehub_prefs 读 float `anim_scale`，clamp 到 [0.5, 2.0]
- 新增 `animMs(base)`：base × 倍率，下限 60ms
- 把原来写死的常量改成 getter：REVEAL_MS(780)、SLIDE_MS(400)、STAGGER_START_MS、
  STAGGER_BUDGET_MS(1000)、BOTTOM_DEBOUNCE_MS(460)；单项淡入 220ms、深色底淡出
  220/260ms、每项间隔 64ms 也全部走 animMs()
- 设置页接 SeekBar：拖动实时更新文案，抬手 onStopTrackingTouch 落盘 + Toast

**立即生效的关键**：animScale() 每次取时长都现读 SharedPreferences，
所以正在缓存的页面下次进场就用新值，不用重启、不用清页面缓存。

### 10.2 踩的坑

SeekBar 的匿名监听器里 `Toast.makeText(this, ...)` 的 `this` 是监听器不是 Activity ——
Kotlin 报「None of the following functions can be called」。改成 `this@MainActivity`。

### 10.3 本轮结果

| 项 | 结果 |
|---|---|
| 编译 | :app:compileDebugKotlin BUILD SUCCESSFUL |
| 打包 | assembleDebug BUILD SUCCESSFUL（增量 18s） |
| 安装 | adb install -r -d → Success |
| 运行 | pid 22614 存活，无 FATAL/AndroidRuntime |
| 归档 | outputs/PhoneHub_anim_speed_20261002.apk |
| Git | 392c304 已提交 |

---

## 十一、拖动条被翻页手势吞掉（2026-10-02 深夜）

现象：设置页新加的动画速度滑动条拖不动 —— 一拖就被当成左右滑动切页，页面直接切走。

根因：左右滑动切页的容器 SwipeFrameLayout 在设置页(index 16)是 swipeEnabled 的，
而 SeekBar 也在设置页里。拖动滑块时产生的水平位移满足了「水平 > 垂直 1.6 倍」，
被 onInterceptTouchEvent 拦下，手势从 SeekBar 手里被抢走。

修复（SwipeFrameLayout.kt）：
- ACTION_DOWN 时用 hitChild() 找出起点压在哪个子 View 上，
  再 wantsHorizontalDrag() 沿父链判断它是不是「自己消费横向拖动」的控件
  （AbsSeekBar / HorizontalScrollView / ViewPager 系）—— 是就置 blockedByChild，
  整串手势都不拦截、不处理，完全让给子 View。
- hitChild 递归进子容器时坐标要减 left/top **再加 scrollX/scrollY**；
  漏了滚动偏移的话，页面(ScrollView)滚动过后命中会错位。

结果：编译/打包 BUILD SUCCESSFUL，装机 Success，pid 27088 存活无崩溃。
Git 4ae6273 已推送。归档 outputs/PhoneHub_swipe_seekbar_fix_20261002.apk。

---

## 十二、许多组件不渐显（2026-10-02 深夜）

现象：用户反馈「依旧有许多组件没有渐显」，只有按钮在动，标题、说明文字、卡片数值、
图标、开关、进度条这些直接出现。

根因：collectStaggerItems 只收 **isClickable** 的组件，纯展示控件全部漏掉；
而且硬上限 16 项，项数多的页面超出部分完全不参与。

修复（mainactivity.kt）：
- collectStaggerItems 放宽为三类都收：
  ① 可点击的容器/控件整体算一项（不下钻，图标+文字一起淡入）；
  ② 不可点击但有内容的可视叶子（非空 TextView、有 drawable 的 ImageView、
     ProgressBar、SeekBar、Switch）；
  ③ 其余容器继续下钻。
- 新增 isStaggerLeaf(v) 判定第 ② 类。
- 跳过 visibility != VISIBLE 的节点，深度上限 6→8。
- STAGGER_MAX_ITEMS 16→28（新常量），避免长页面被截断。

结果：编译/打包 BUILD SUCCESSFUL，装机 Success，pid 29847 存活无崩溃。
Git 79047f7 已推送。归档 outputs/PhoneHub_stagger_all_20261002.apk。

---

## 十三、UI 集中修复（2026-10-02 深夜，按清单）

### 13.1 渐显异常（所有页面的共同根因）

之前只有「主页→功能页」的圆形揭示分支调用了 staggerChildrenIn；
另外三条分支（滑动切换、反向返回、无旧页的首次显示）**完全没做渐显**，
而底栏/滑动是全局导航 —— 所以感觉「所有界面都没有渐显」。
修复：四条分支统一调用；新增 showNewPageWithStagger() 收敛「无旧页」那三处
（removeAllViews + addView + doOnPreDraw stagger），保证任何进入路径都有渐显。

### 13.2 逐项修复

| 页面 | 问题 | 修改 |
|---|---|---|
| 设置 | 显示设置卡片里的横向细线 | 直接删除该 View |
| 媒体控制 | 外层仍叫「远程控制」 | FuncInfo 名称改为「媒体控制」（页面标题早已是媒体控制）|
| 媒体控制 | 接受电脑声音开关动画太快 | 反射改 SwitchCompat.THUMB_ANIMATION_DURATION，×max(1.3, 全局倍率) |
| 文件传输 | 历史缩略图消失（文件还在）| 缓存图读不到时回退 loadOrMakeThumb 现场重建，而不是留白 |
| 剪贴板 | 内容过长无法下拖 | 当前剪贴板文本框限高 180dp + 内部滚动，长内容框内滚动，下方组件始终可见 |
| 投屏 | 无画面时投屏层穿透到透明页 | 进入时不预显示 mirrorFrame；收到首帧才 VISIBLE；无帧超时/离开页面时 GONE |
| 通知 | 分类组件无圆角、配色不对 | 分类条改圆角 18dp + 强调色/surfaceContainerHigh + outline 描边，全部引用主题变量 |
| 推送网页 | 上方提示文字用了卡片样式 | 去掉 bg_card，改正文/提示文本样式 |

### 13.3 说明

- 开关动画时长在 SwitchCompat 里是 private static final，无公开 API，只能反射；
  改的是类静态字段，对所有开关生效。
- 投屏层穿透：mirrorFrame 是 FrameLayout + SurfaceView + 黑底，全屏后压在页面最底；
  透明背景的推送网页会透出来。现在无画面就 GONE。

结果：编译/打包 BUILD SUCCESSFUL，装机 Success，pid 4887 存活无崩溃。
Git ef51c05 / 2a18cdc 已提交。归档 outputs/PhoneHub_ui_fix_20261002.apk、PhoneHub_ui_fix_v2_20261002.apk。