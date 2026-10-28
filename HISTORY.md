# HISTORY.md — PhoneHub

## 2026-10-28（第七轮）：破解「解码→MJPEG 重编码」瓶颈（最大熵下 hd/native 26/28 → 54 fps）

**用户诉求**：上一轮压测定位到瓶颈是 PC 端「H.264 解码 → MJPEG 重编码」
（噪声帧 q2 压完 182KB/帧），要我给解决方案。

**根因（离线实测，i5-4210U，888×1920 噪声码流 90 帧）**
| 组合 | fps | 说明 |
|---|---|---|
| 全分辨率 `-q:v 2` | **54.8** | 现状：瓶颈就是这一步 |
| 只解码不编码 | 193 | ⇒ **解码完全不是瓶颈** |
| 缩到 720 高再编 | **102.8** | 像素少 4 倍 → 解放 1.9 倍算力 |

而「手机屏幕」窗口平时只有 ~420×517：按 888×1920 全分辨率重编码，
等于把 4~8 倍算力白烧在两个环节上（编完还要在窗口里缩掉）。

**做法**
1. `mirror_server`：新增 `POST /live_target?w=&h=`，窗口把自己的画布尺寸报上来；
   解码时先 `-vf scale=...:flags=bilinear,format=yuvj420p` 缩到该尺寸再编 MJPEG
   （`_eff_live_size()` / `_apply_live_target()`；只缩不放；**像素收益 ≥6 倍才缩**）。
   `/status.pipeline` 新增 `live_target` / `decoder_out` 便于自检。
2. `live_window`：`_maybe_report_live_target()`（1Hz、尺寸变 ≥24px 才报）在 `tick()` 里调用。
3. 顺带把窗口画布与源尺寸的关系写成「装进画布」语义（取 max 缩放比）——
   用 min 会变成"铺满"，高度超出画布、多烧 1.8 倍像素。

**结果（最大熵噪声，60 秒，显示端 420×517）**

| 档位 | 优化前 `/stream` | 优化后 | MJPEG 单帧 | 解码输出 |
|---|---|---|---|---|
| eco 540×1168@3M | 52.2 fps | **52.5** | 42 KB | 540×1168（不缩） |
| hd 888×1920@8M | 25.9 fps | **54.0** | 65 KB | 231×500 |
| native 1080×2336@8M | 27.6 fps | **54.0** | 73 KB | 239×517 |

**两个反直觉的实测（写在代码注释里，别再走回头路）**
1. **缩放算法不是越平滑越好**：噪声下 `area` 反而比 `bilinear` 的 JPEG 更大
   （area 111fps/66KB vs bilinear 86fps/62KB），因为 `/stream` 是"每帧一次 socket 写"，
   **字节数比编码速度更关键**。
2. **缩得太少反而更慢**：缩小引入混叠 → 高频更多 → 噪声 JPEG 变大
   （540×1168 缩到 238×516：45KB→58KB，端到端 52→47fps）。所以设了 6 倍门槛。

**遗留**：`/stream` 的投递本身还有 ~50fps 的天花板（生产端 60/s、消费端 ~50/s，每帧一次 socket 写）。
再往上要改结构：把 H.264 **原样**推给窗口、由窗口自己解（去掉 MJPEG 这一段，线上只需 ~33KB/帧）。
`sim_phone.py` 新增 `--live-target`（模拟窗口画布）与 `--pattern blocks`（真实内容对照）。

## 2026-10-28（第六轮）：最大熵投屏压力测试（模拟手机端，60 秒）

**用户要求**：写个 py 自测程序，完整模拟手机端投屏画面，持续 60 秒，**每一帧的每一小块
颜色都不一样**（最坏情况画面），然后测试。

**新增** `tools/mirror/sim_phone.py`：把自己当**一台假手机**——
按清晰度档的分辨率/码率生成"每 8×8 像素一个随机色块、每帧重新随机"的画面，
用和手机**完全相同**的协议（`POST /upload` + `X-H264/X-Key/X-Frame-WH/X-Seq/X-Gen/X-Ts-Us`，
多帧合并成批次、本地队列满就丢最旧）推给 PC，同时消费 `/stream` 统计**端到端显示帧率**。

- 两阶段实现（关键）：本机 libx264 软件编码 1080×2336 跑不到 60fps，边编边发的瓶颈会落在
  模拟器自己身上 → 先编码 `--prep-frames` 帧到 `.tmp/sim/*.h264`（缓存复用），再按 60fps 回放。
  每帧本来就是随机噪声，循环回放在负载上与"每帧都不一样"等价。
- 顺带**自动化**了 `/fallback?on=1`（否则 `SCRCPY_ONLY=True` 会把画面帧丢弃）。

**实测基线**（i5-4210U / loopback / 每档 60 秒 / 每档 3600 帧）：

| 档位 | 分辨率 @码率 | 模拟器发送 | 服务端 H.264 解码 | `/stream` 端到端 | MJPEG 单帧 |
|---|---|---|---|---|---|
| eco | 540×1168 @3M | 59.4 fps / 3.9Mbps | 60 fps | **52.2 fps**（最低 44） | 40 KB |
| hd | 888×1920 @8M | 52.4 fps / 8.8Mbps | 51 fps | **25.9 fps** | 110 KB |
| native | 1080×2336 @8M | 49.7 fps / 7.1Mbps | 46 fps | **27.6 fps** | 182 KB |

**结论**：省流量档在**最坏画面**下仍有 52fps（≥50 达标）；hd/native 的上限在
「PC 解码 → MJPEG 重编码」这一段（1080p 噪声帧 182KB/帧，光写 `/stream` 就 5.2MB/s），
**不是网络、也不是 H.264 解码**（解码 46~60fps 都还在）。这是**自研回退链**的上限；
日常 scrcpy 走硬件/GPU 渲染、不经 MJPEG，不受这条限制。
⛔ 不要为了这个数字去调 `-q:v`（qscale 调大就"糊成屎"，用户实测投诉过）。

**顺手修掉一个测试台的错**：`rig_pc.py` 绕过 `start_server_thread()` 直接起 waitress，
漏了 `_raise_timer_resolution()` → Windows 15.6ms 粗定时器把 `/stream` 的 sleep 量化成 ~31ms，
**测出来只有 39fps**，看上去像链路很卡，其实是测试台自己造成的（补上后同条件 52fps）。

## 2026-10-28（第五轮）：scrcpy 窗口"收养为子窗口" + 三档清晰度命令行

**用户三条要求**
1. 「scrcpy 模式投屏下的窗口要随着窗口的移动而移动」
2. 「投屏下的画面要随着窗口大小的变化而改变」
3. 清晰度三档按给定命令行改：
   `标清 -m 1080 -b 4M` / `高清 -m 1920 -b 8M` / `原生 -m 2340 -b 8M --video-encoder=c2.android.avc.encoder`
   （三者都带 `--video-codec=h264 --stay-awake -K --no-clipboard-autosync`）

**做法（结构性修复，不是又打一个补丁）**
以前 scrcpy 是**独立顶层窗口**，靠 20ms 定时器 + 一堆启发式追几何
（`_decide_sync_src` / `_scrcpy_selfresized` / `_user_resized` / owner 补挂 / 画布重排 / 屏幕夹取），
追不准还互相打架（这正是 10-24、10-25、10-26 反复被报"窗口不跟手"的根因）。

现在 `SCRCPY_CHILD_MODE = True`：`SetParent` 把 scrcpy 窗口变成 `scrcpy_host` 的**子窗口**
（`WS_CHILD` + `SWP_FRAMECHANGED`）。于是
1. **移动**：子窗口坐标相对父窗口 → 父窗口动，画面 0 延迟跟着动，一行跟随逻辑都不需要；
2. **缩放**：容器 `resizeEvent` → 立刻按视频比例摆一次（`_scrcpy_child_place`），画面随之缩放；
3. 定时器只剩"发现 scrcpy 自己改回它自己的尺寸 → 拉回来"（0.5s 核一次）。

**⚠️ 推翻了 2026-10-22 的历史结论**：那次判定"SetParent 会让 SDL/GL 停止绘制 → 纯黑"，
实测是**当时只 SetParent、没把窗口样式改成 `WS_CHILD`**。现在按正确姿势收养，
direct3d / opengl / software 三个 render driver **都正常出画**（截图存证，见探针）。

**scrcpy 3.3.3 的一个坑（决定了几何策略）**：窗口被**外部** SetWindowPos 改尺寸后，
它会拿旧的内容矩形去画新窗口 → 画面**拉伸**（顶层窗口也一样，实测 300x600→267x587 正确，
改成 480x600 后变 400x587）。所以：
- 子窗口**始终按视频比例**摆放（等比缩放就看不出来变形，黑边由容器黑底提供）；
- 容器明显变大（>12%）/变小（>30%）且稳定 0.9s 后 → **按新尺寸重建 scrcpy**
  （`_maybe_restart_scrcpy_for_size`，静默重启，沿用清晰度热重启那条收尾链 + 5s 看门狗）。

**三档命令行**（`SCRCPY_CLARITY_TIERS`，key 改为 sd/hd/native，默认 hd）：

| key | 标签 | -m | -b | 额外 |
|---|---|---|---|---|
| sd | 标清 1080p | 1080 | 4M | — |
| hd | 高清 1920p | 1920 | 8M | — |
| native | 原生 2340p | 2340 | 8M | `--video-encoder=c2.android.avc.encoder`（软件编码器） |

- 代码固定补上的参数：`-s <serial>`、`--no-audio`（Android 10 给不了音频）、`--max-fps=60`、
  `--window-borderless`、`--window-title=PhoneHubScrcpy`、`--window-width/height`。
- **`-K` = `--keyboard=uhid`**（用户给定）：PC 键盘以虚拟 HID 注入手机。代价是 Android 认为
  接了物理键盘、部分 ROM 上手机软键盘不再自动弹。不想这样时**不用改代码**：
  设 `PHONEHUB_SCRCPY_KEYBOARD=disabled`（或 `sdk`）即可。
- 老 key（low/medium/high）自动迁移：low/medium→sd、high→hd；也接受 "标清/高清/原生" 和数字。
- `_video_wh()` 的长边也按 8 对齐了（`-m 2340` 实际是 2336，与真机一致）。

**验证脚本（新增，都可复跑）**
- `desktop/_smoke_scrcpy_geom.py`：真机 + 真窗口探针（收养/铺满/居中/拖动跟随/放大/缩小/抓屏确认在渲染）。
- `desktop/_smoke_scrcpy_tiers.py`：离屏自验命令行拼装 + key 迁移（不需要手机）。

**同步**：旧版副本 `F:\PhoneHub_backups\PhoneHub_legacy\desktop\live_window.py` 整份拷贝、
`pages/settings.py` 只替换清晰度那三处（UI 层各写各的）。

## 2026-10-28（第四轮）：投屏性能调优 —— 省流量档达标（有画面变化时 51~56fps）

**用户诉求**：原始投屏（非 scrcpy）下，省流量档在画面大幅变化（切应用/播视频）时
帧率稳定 ≥50fps，原生档 ≥30fps。报告：`docs/投屏性能调优报告.md`。

**用户报的三个症状与真因**
1. **「每帧都有花屏」** → 省流量档原来是 **720×1560 @ 800kbps** =
   0.012 bit/像素/帧（正常需 0.1~0.3，差 10~25 倍），必然大块马赛克。
   改为 **540×1168 @ 3Mbps 固定**。
2. **「更卡」** → 我上一轮加的 IDR 请求逻辑误判：① 把「批次序号不连续」当丢包
   （`X-Seq` 是**帧**序号，一批含 1~3 帧，不连续是正常的）；② 把「静止画面 age 变大」
   当解码断供（静止时 MediaProjection 本来就不产帧）。结果每 3 秒白要一次 IDR
   （`keyreq` 涨到 288），IDR 比 P 帧大 2~3 倍，反而更糊更堵。
   改：序号只统计不触发；断供只看**积压量**（≥400KB）；保留纪元变化要 IDR。
3. **原生档"不够原生"** → 编码器**长边上限 1920**（1080×2340、918×1988 都 configure 失败），
   原候选梯 0.85 等比缩放只能落到 780×1688（72%）。新增「长边正好 1920」候选 →
   实测 **884×1920**（82%），清晰度明显提升。

**另外两个 bug**
- `abrMin` 算得比起始码率还高（原生档 min 7M > 起点 5.66M）→ ABR 首次决策把码率**猛抬**，
  表现为"开投屏几百毫秒后画面突然变一下"。改为 `if (bps < abrMin) abrMin = bps`。
- PC 发 `mirror_start` 时手机会**跳到无障碍设置页**，把系统投屏授权框盖住 → 点不到「允许」，
  投屏起不来（真人也会遇到）。无障碍只影响反控，改成只弹 Toast，不劫持界面。

**提帧率的三项**
- 编码 drain 线程 → `THREAD_PRIORITY_URGENT_DISPLAY(-8)`；上传线程 → `DISPLAY(-4)`；
- `SEND_QUEUE_CAP` 8 → 60、`BATCH_MAX_BYTES` 32K → 48K、`BATCH_MAX_COUNT` 8 → 12（吸收场景切换的 I 帧突发）。

**最终实测（荣耀 9X / 麒麟 810 / 同一套自动压测）**

| 档位 | 分辨率/码率 | 滚动（活跃） | 60fps 视频（活跃） | 切应用（活跃） |
|---|---|---|---|---|
| 省流量 | 540×1168 @3M | 52.4 / **55.4** | 51.0 / **51.2** | 22.9 / 19.9 |
| 原生 | 884×1920 @5.66M | 50.4 / **50.4** | — | — |

→ 省流量档与原生档**都达成**；**切应用过渡仍 ~20fps，属平台限制**（证据链见报告 §5：
减小采集尺寸、加大队列、提优先级、固定码率全部无效 → 合成发生在面板分辨率，与采集尺寸无关）。

**踩坑**
1. ⚠️ **Gradle 增量缓存卡死**：源码已改，`:app:compileDebugKotlin` 仍报 UP-TO-DATE，
   真机跑的还是旧常量（日志一直 800kbps）。靠 `--rerun-tasks` 强制重编才生效。
   → 以后**改完常量先核对真机日志**。
2. `sed -i` 在应用私有目录（`run-as ... shared_prefs`）**静默失败** → 改 prefs 要整份重写。
3. 华为 ROM **拦 manifest 广播**（连自带 `BootReceiver` 都收不到）→ 调试钩子无法免 UI 启动投屏。
4. `uiautomator dump` 因界面动画常驻而拿不到 idle，dump 出来是旧文件 → 压测改用盲点坐标 +
   `dumpsys activity` 判断授权框。

**工具入库**：`tools/mirror/`（rig_pc / set_tier / suite / scenario / measure_e2e / bench_pc + README）。
PC 侧 ffmpeg 天花板实测：720×1560 → 87.9fps、1080×2340 → 43.1fps（说明瓶颈一直在手机端）。

## 2026-10-28（第三轮）：投屏流控与自救（按需 IDR + 流纪元/序号 + 积压反馈驱动 ABR）

**来源**：按 LinkOS 投屏逆向清单（`F:\LinkOS_re\LinkOS投屏可借鉴清单.md`）落地 1/2/3 三项。
⚠️ 全部只作用于**自研投屏链路**；scrcpy 是黑盒，不受影响也不适用。

**① 按需 IDR**（借鉴 `video_keyframe`）
原来丢帧/花屏只能等 `i-frame-interval=1` 的下一个 I 帧（最长糊 1 秒），PC 端 ffmpeg
吐错数据也无恢复手段。现在 PC 端三个触发点（首个纪元 / `X-Seq` 跳变 / 解码断供 age≥400ms）
置 `X-Need-Key: 1`，手机端读头 → `maybeRequestKeyFrame()`（1s 限流）→
`H264Encoder.requestKeyFrame()`（沿用「置标志 + drain 线程消化」的既有模型）。

**② 流纪元 + 批次序号 + 单调微秒**
- 手机新增 `X-Gen`（`setupDisplay()` 每次 +1）与 `X-Ts-Us`
  （`elapsedRealtimeNanos/1000`，单调；`X-Capture-Ts` 墙钟保留给老 PC 端）。
- PC 端纪元**只允许单调前进**：旧纪元的在途批次返回 200 + `dropped=stale_gen` 且不喂解码器
  （以前这种帧会被贴到新底图 = 切清晰度瞬间花一下）。
- `X-Ts-Us` 用最小偏移法估单向延迟（两机单调时钟不同源，只取相对值）→ `/status.xfer.one_way_ms`。

**③ 积压反馈驱动 ABR**（借鉴 `video_feedback`）
- PC 端每个 `/upload` 响应回 `X-Queued-Bytes`（自上次解出帧以来喂进管道的字节数）与
  `X-Receiver-Age-Ms`（距上次解出帧的毫秒数）。
- `core/mirror/AbrPolicy.decide(..., flow = FlowSignal(q, age))`：坏 = ≥512KiB 或 ≥180ms；
  好 = <64KiB 且 <60ms；中间区不动、计数回落。阈值取自 LinkOS 实测。
  `AbrDecision.signal` 标注本次是 FLOW 还是 RTT 判的。
- 手机端 1Hz 采样 + 换档后 5s 驻留；反馈超 2s 未更新**自动退回 RTT 判据**。

**兼容性**：全是新增头。老 APK 不带 `X-Gen/X-Seq` → PC 跳过校验；老 PC 不回流控头 →
手机 ABR 退回纯 RTT。两边不要求同时升级。

**自测**
- PC 端：`tools/mirror/selftest_flow.py`（Flask `test_client()` 真打 `/upload` + `/status`）
  22 项断言全过。自测抓出一个真 bug：`one_way_ms` 第一版算成了「手机时间戳」而不是相对延迟
  （漏了「本次偏移 − 最小偏移」），已修。
- 手机端：`AbrPolicyTest` 新增 9 个积压判据用例（含"给了积压就完全忽略 RTT"、
  "积压降档不跌破下限"、"无反馈退回 RTT"），core 用例全绿。
- `mirror_server.py` 按 AGENTS 规矩整份同步到旧版副本，两侧各自 `py_compile` 通过。

**真机**：`assembleDebug` 成功（12,856,225 B）→ `adb install -r` Success（荣耀 9X / WiFi ADB）
→ 启动冒烟：进程存活、`logcat -b crash` 全空。

## 2026-10-28（第二轮）：抽出 `core/` 纯逻辑层 + 57 个纯 JVM 用例

**动机**：本机没有硬件虚拟化（跑不了模拟器），**纯 JVM 单测是唯一能自动验证行为的手段**。
但 ABR 策略、反控坐标、文件大小格式化这些纯算术原来都长在扩展函数里，
体内混着「读 flow / 写编码器 / 打日志」，想测算的部分必须先造一个 Service —— 纯 JVM 里做不到。

**做法**：
- 建立 `com.phonehub.core`，硬规则：**零 Android 依赖**（`import android.*` / `androidx.*` 一律禁止）。
- 搬 24 个纯数据类型 → `core/model`（从三个巨型类的嵌套类型搬出，字段一字未改）。
- 抽出 4 个纯策略模块：`AbrPolicy`（sanitizeRtt / ewma / floorBps / decide）、
  `CoordinateMapper`、`FileSize`、`ClipboardSearch`。
- 接线时**只换实现不动语义**，原注释块（尤其 P1-3 抗抖动说明）原样保留。

**结果**：core 10 文件 406 行 / 0 Android 引用；`connectionmanager.kt` 988→659、
`mainactivity.kt` 2155→1973、`phonemirrorservice.kt` 1113→1007；
**纯 JVM 用例 16 → 73**（新增 57 全绿）。

**守卫**：新增 `CorePurityTest` —— 扫 `core/**/*.kt`（先去注释/字符串）断言无 android 引用。
它必须配上 `build.gradle.kts` 的 `inputs.files(core 目录)`，否则改坏 core 也报 UP-TO-DATE 不跑。

**踩坑**：
1. 纯度扫描被错误的成员跨度骗过（`PendingSendInfo` 报 2 行实际 10 行且含 `Uri`）→
   **扫描结论必须用编译验证**。
2. 限定引用 `ConnectionManager.ConnectionState` 第一次只扫了 main，漏了 test（`DemoShotTest.kt` 3 处）。
3. `floorBps` 第一版写成 Double 运算被编译器挡下 —— 原实现是整数乘（常量 `Int=10`）。
4. 单测抓到 `formatFileSize` 边界怪癖：`1024*1024-1` 字节被 `%.0f` 四舍五入成 `1024 KB`（既有行为，钉住）。
5. `"%.1f MB".format()` 走默认 Locale，单测里必须固定 `Locale.US`。

**验证**：全量 73 用例 72 过（唯一失败是 Robolectric 环境问题，与代码无关）；
`assembleDebug` 成功。报告：`docs/core分层报告.md`。

**真机安装验证（2026-10-28 12:06，荣耀 9X / HLK-AL10 / Android 10，WiFi ADB `192.168.3.60:5555`）**：
- `adb install -r app-debug.apk` → **Success**（19.7s）。**覆盖安装，数据保留**：
  `firstInstallTime=2026-10-23 00:59`、`lastUpdateTime=2026-10-28 12:06`（没走卸载）。
- 拉起 `com.phonehub/.MainActivity` → 进程存活（pid 25217），**`logcat -b crash` 全空**，
  主日志无 `FATAL EXCEPTION`。
- 随后用户切到抖音，PhoneHub 转后台仍在正常跑（日志可见剪贴板轮询、
  `MediaSessionService` 检查 `com.phonehub.NotificationListener`、GPS 活跃），
  说明分块后的服务/监听器注册链路没断。
- 这也是三轮重构（拆 29 个域文件 + 抽 core）后**第一次真机启动**，此前只有编译/单测/打包三重验证。

## 2026-10-28：安卓端代码分块重构（三个巨型类拆成 29 个域文件）

**动机**：`mainactivity.kt` 9025 行、`connectionmanager.kt` 6641 行、`phonemirrorservice.kt` 3360 行，
三个文件占安卓代码 68%。改任何功能都要在 6000 行里找；`connectionmanager.kt` 里连一个辅助类都没有，
41 个电脑端 action 分支全挤在一个 523 行的函数里。

**做法（零逻辑改动）**：只搬 `fun`，`val/var/class` 全部留在原类（Kotlin 扩展属性没有 backing field）。
搬走的函数改成 `internal fun 类名.xxx()`（同包顶层扩展），**调用点零改动**。
原类 `private` → `internal`（合计 800 处）。第 4 阶段把 `handlePcMessage` 的 41 分支 `when`
改成「一 action 一函数 + `PC_ACTIONS` 注册表」。

**结果**：
- 文件数 37 → 66；最大文件 9025 → 2154；三个巨型类合计 19,026 → 4,253 行（-78%）
- 新增 8 个 `cm_*`（ConnectionManager 分域）、14 个 `ui_*`（MainActivity 分页）、6 个 `mirror_*`（投屏链路）、1 个 `cm_actions.kt`（注册表）
- 工具链入库 `tools/ktsplit/`（6 个脚本 + README，含六类必踩编译错误对照表）
- 完整报告：`docs/重构报告-代码分块.md`

**踩坑（已写进 README）**：
1. `this@MainActivity` 不能直接替换成 `this` —— 它多在 `setOnClickListener { }` 这类自带接收者的
   嵌套作用域里，直接换会变成 Button；必须注入局部别名 `val self = this`（32 处 / 11 个函数）。
2. 外层类的**嵌套类型**与 **companion 成员**跨文件都要显式 import。
3. 继承自 Context 的常量（`MODE_PRIVATE`、`MEDIA_PROJECTION_SERVICE`）要写成 `Context.XXX`。
4. `override` 函数不能做扩展；`inner class` 用到的函数只能留在原类（截图批注整节未拆）。
5. 分支边界必须按**花括号配平**判，不能按缩进 —— 分支体里的注释同样是 12 空格缩进。

**验证**：16 轮 `:app:compileDebugKotlin`（每阶段绿了才提交）；`assembleDebug` 成功
（APK 12,867,621 B）；16 个单测 15 通过、1 个（Robolectric）因受限环境无法创建下载锁文件而失败
（失败栈里 `com.phonehub` 出现 0 次，属环境问题）。**运行期行为需装机确认**（本机无虚拟化）。

## 2026-09-12：屏幕镜像（Screen Mirroring）并入主工程

将 `cs_apps/Screen_mirroring/` 验证过的投屏能力移植进主工程 PhoneHub（原则：**换引擎、留管道**）。
该测试工程保留为参考，不再双写。

### 改动范围
- **Android（`app/src/main/java/com/phonehub/`）**
  - `connectionmanager.kt`：新增镜像配置数据类与 `MirrorConfig` StateFlow、`MIRROR_*` 常量、音画模式、画质/音质档位、`screen_touch`/`screen_swipe2`/`mirror_config` 解析、`execRemoteCmds`（响应体下行反向控制命令）。
  - `phonehubaccessibilityservice.kt`：修复 EMUI 零长路径手势 bug（`moveTo`+`lineTo`）。
  - `mainactivity.kt`：重写采集引擎——队列 + 3 上传线程 + keep-alive + 音质档位 + 双锁 + 模式切换 + `rebuildMirrorDisplay`（切画质重建虚拟屏）+ `restartMirrorAudio` + `mirrorConfig` 收集器。新增 `showTapMarker` 悬浮窗点击标记。
- **Desktop（Python）**
  - 新增 `desktop/mirror_recorder.py`：`MirrorRecorder`（节拍器铺帧、音画锚点校正、切画质分段重录、补静音、输出 `~/PhoneHub/data/recordings/`）。
  - `connection_manager.py`：挂载录制 `feed_frame`/`feed_audio`；`_play_audio_data` 改为按实际上传采样率/声道动态重建 pyaudio 流；新增 `start/stop_mirror_recording`、`is_mirror_recording`、`mirror_recording_status` 信号、`_perform_screen_swipe2`、`adjust_mirror_offset`。
  - `pages/screen_mirror.py`：`MirrorCanvas` 改用 PIL LANCZOS 高质量缩放；`MirrorWindow` 支持两点滑动（右键 / 「两点滑动」开关）与方向键校准；页面新增「● 录制」按钮（默认不录制）、「两点滑动」开关、录制状态提示；投屏默认开启手机→电脑音频。

### 构建
- `gradle assembleDebug --no-daemon` 通过（BUILD SUCCESSFUL），产物 `app/build/outputs/apk/debug/app-debug.apk`。
- 注意：`C:\PhoneHub` 是指向 `F:\PhoneHub` 的装入点（junction）；从 `F:\PhoneHub` 运行 gradle 可避免增量缓存的根路径不匹配（C: vs F:）。

### 后续
- 未做真机测试安装（按需求只编译 APK）。
- 多 PC 扇出（fan-out）按计划 CUT，主工程为 1:1。

---

## 2026-09-12（下午）：投屏初始化失败加固 —— 「mediaProjection 前台服务未生效」

用户复报 `初始化投屏失败: Media projections require a foreground service of type
ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`。**先取真机事实，再动手**：

- 机型荣耀 9X（HLK-AL10）/ Android 10 (API 29)，应用 targetSdk=36。
- 用 `adb pull` 取出手机上已安装的 base.apk，**md5 与本地 13:52 那次构建完全一致**，
  `aapt2` 确认包里 `ScreenCaptureService` 有 `foregroundServiceType=mediaProjection`，
  `FOREGROUND_SERVICE` 等权限已授予 —— 即「修复包」确实已经在机器上。
- 手机内 `/sdcard/Android/data/com.phonehub/files/log/PHlog.txt`（`writeLog` 每行 flush）
  **自 13:01 起没有任何 SCR 行**，说明这段时间从未真正跑过投屏初始化，
  所以那条 toast 不可能由当前安装的包产生 —— 等于「修复包已装，但从未被验证过」。

### 根因（框架侧事实）
Android 的 `MediaProjectionManagerService.MediaProjection.start()` 放行条件里，
`mActivityManagerInternal.hasRunningForegroundService(uid, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`
查的是 **AMS 里的 ServiceRecord**，不是应用自己的标志位。原实现有两个缺口：
1. `ScreenCaptureService.start()` 见到 `isRunning` 直接 return；
2. `startForeground()` 只在 `onCreate()` 调过一次。

服务一旦被系统降级（EMUI 省电策略、用户从状态栏撤销投屏、内存回收等），本地
`isRunning/foregroundStarted` 仍是 true，于是既不重申前台状态也不再拉起服务，
`getMediaProjection()` 就被系统以那条 SecurityException 拒掉。

### 改动（`app/src/main/java/com/phonehub/`）
- **`screencaptureservice.kt`**
  - 新增幂等的 `ensureForeground()`：每次都真调
    `startForeground(id, notif, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`，
    故意不做「已就绪就跳过」的短路（标志位可能是过期的）。
  - `onCreate()` / `onStartCommand()` 都走它；`startProjection()` 在
    `getMediaProjection()` 之前**必定重申一次**。
  - `start()` 不再因 `isRunning` 直接返回：先重申前台状态，重申失败才销毁重拉。
  - `getMediaProjection()` 抛 SecurityException 时清 `foregroundStarted`、
    把完整栈写进 PHlog，并抛出带「请重启 App 后再试」提示的错误。
  - 新增诊断 `logProcessImportance()`：打印进程重要性与 `IMPORTANCE_FOREGROUND_SERVICE(125)`
    阈值，用来区分「代码问题」还是「ROM 没接受前台服务提升」。
- **`connectionmanager.kt`**：`attachScreenCaptureService` 不再以本地 `foregroundStarted`
  作放行条件（等 `instance != null && isRunning` 即调用，重申交给服务内部）；
  失败路径改用 `LogUtil.connE` 落 PHlog（原来只 `Log.e` 进 logcat，而本机 logcat 环形缓冲
  只有 64 KiB，十几分钟就滚没了，根本倒查不到）。
- **`mainactivity.kt`**：投屏初始化失败 / 无法取到投影的几条路径补 `LogUtil.scrE`，
  让 toast 文案也进 PHlog。

### 验证
- `assembleDebug` BUILD SUCCESSFUL，产物 `app/build/outputs/apk/debug/app-debug.apk`。
- 已 `adb install -r` 覆盖安装到 192.168.3.60（荣耀 9X），待用户点一次投屏验收。
  若仍失败，PHlog.txt 里会同时出现 `取投影前 进程重要性=…` 与
  `getMediaProjection 被系统拒绝（mediaProjection 前台服务未生效）` 的完整栈 ——
  前者低于阈值即可判定是 ROM 侧没放行（需去「手机管家 → 应用启动管理 → 手动管理」全开）。

### 工具链备注
沙箱 shell 缺 coreutils 的解法：把 PortableGit 的 usr/bin 放到 PATH 最前
（`/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin`）。
`adb` 的 daemon 会随每次 Bash 调用被回收，所以每个命令都要先
`adb connect 192.168.3.60:5555`；抓真机数据要「一次调用里连+抓+落文件」。

---

## 2026-09-12（晚）：投屏**按原样重新移植**（放弃"换引擎、留管道"）

用户更正了移植要求：**除了"手机功能嵌进手机 app 一个页面 / 电脑程序嵌进电脑 app 一个界面"，
其余一律不变——包括端口**。原来的实现把投屏协议嫁接到了 58627（`/api/phone_frame?type=mirror`、
`/api/phone_audio`、`mirror_start/mirror_config/screen_touch/screen_swipe2`），不符合要求。
用户明确表示允许电脑端开两个端口。

### 现状（重移后）
| | 文件 | 与参考工程的关系 |
|---|---|---|
| 手机端引擎 | `app/src/main/java/com/phonehub/phonemirrorservice.kt` | ≈ `MirrorService.kt` 逐行搬入，协议/档位/采集/内录/反控/`mirror_prefs` 持久化全保留 |
| 手机端界面 | `res/layout/page_screen_mirror.xml` + `MainActivity`（页面 8） | 参考工程 `activity_main.xml` 的控件搬进来 |
| PC 端程序 | `desktop/mirror_server.py`、`desktop/live_window.py` | ≈ `pc/server.py`、`pc/live_window.py` 逐行搬入 |
| PC 端界面 | `desktop/pages/screen_mirror.py` | 5423 服务的控制台（启停服务/开窗口/轮询 `/status`/录制） |

### 端口与协议（与参考工程一致）
- 投屏走 **5423**（`PHONEHUB_MIRROR_PORT` 可覆盖）：`POST /upload`（头 `X-Capture-Ts/X-Seq/X-Ctrl`）、
  `POST /audio_start?rate&ch&bits`、`POST /audio`（头 `X-Audio-Seq`）、`POST /stop`；
  PC 侧路由 `/start /stop /audio_start /audio /audio_stop /audio_stream /remote_tap /remote_swipe
  /record/start /record/stop /upload /status /output/<f> /stream /frame.jpg /live`。
- 主工程原有的 58627 通道只保留「投屏控制」这一条：电脑端点「手机投屏到电脑」→
  `send_action("mirror_start", {mirror_ip, mirror_port})` → 手机走和手机页按钮同一条路
  （没授权就先弹系统授权框）。反控不再经 58627，由 PC 在 `/upload` 响应里带 `cmds` 下行。
- 桌面 app 现在共 3 个监听端口：58627（主服务）、5423（投屏）、1845（web_pcscreen）。

### 手机端适配点（协议未动，只改"接缝"）
1. 包名/类名/action：`com.ph.mirror.*` → `com.phonehub`、`MirrorService` → `PhoneHubMirrorService`、
   `com.phonehub.mirror.ACTION_*`。
2. 无障碍：参考工程自带的 `MirrorAccessibilityService` **不搬**（全 app 只留一个无障碍服务），
   改用主工程 `PhoneHubAccessibilityService.instance.performTap/performSwipe`。
3. 状态回传：参考工程用 `LocalBroadcastManager` 广播 → 改成 companion 里的
   `resultFlow`/`fpsFlow`（`MutableStateFlow`），省掉一个 androidx 依赖。
4. 日志：关键节点（服务创建/开始投屏/无授权/取投影被拒）额外写 `LogUtil`，落 PHlog.txt 便于真机排查。
5. Manifest：新增 `PhoneHubMirrorService`（`foregroundServiceType="mediaProjection"`，通知渠道
   `mirror_service`/id 9001，与截图用的 3001 不冲突）；补 `POST_NOTIFICATIONS` 权限（Android 13+）。
6. 手机页不再"进页面自动开投屏"：改成点「开始投屏」（参考工程是显式按钮），
   另外电脑端可以远程触发同一条路。

### PC 端适配点
1. `mirror_server.py`：内容与参考 `server.py` 一致，只在末尾追加 `start_server_thread()` /
   `stop_server()` / `is_server_running()` / `open_live_window()`，把 `app.run` 包进 `__main__`
   （直接 `python mirror_server.py` 行为不变）；并给 `_open_live_window` 加了 `force` 参数
   （用户显式点按钮时忽略"只弹一次"和 `PHONEHUB_LIVE_WINDOW=0`）。
2. **顺手修了参考工程一个缺陷**：`_finish_audio_locked()` 里漏了 `global _audio_arrivals`，
   导致收尾永远抛 `UnboundLocalError: local variable '_audio_arrivals' referenced before assignment`
   —— wav/mp3 不产出、mp4 也没有音轨。补上声明后音轨合并恢复正常（冒烟已验证）。
3. `pages/screen_mirror.py` 重写：删掉 PyQt 的 `MirrorCanvas`/`MirrorWindow`（原来那套 58627 画面
   显示 + 反控），换成 5423 服务控制台；保留音量/静音/锁屏/返回/主屏/最近/通知栏/控制中心/截图
   与「推流电脑画面到手机」。
4. `connection_manager.py` 移除投屏专用路径：`/api/phone_frame?type=mirror` 分支、`/api/phone_audio`、
   `start/stop_phone_mirror`、`start/stop_phone_audio`、`_play_audio_data`、
   `start/stop_mirror_recording`、`is_mirror_recording`、`mirror_recording_status` 信号、
   `_perform_screen_touch/_perform_screen_swipe2/adjust_mirror_offset`；`mirror_recorder.py` 移入备份。
   `/api/phone_frame?type=camera`（摄像头预览）与截图链路保持不变。
5. 桌面 app 新增 `mirror_server.py`/`live_window.py` 依赖（flask/cv2/numpy/PIL/requests/sounddevice/
   tkinter/pythonw）——本机 python38 已全部具备。

### 验证
- PC 侧冒烟（合成数据，脚本 `_diag/smoke_mirror_server.py`）：起服务 → `/start` → 推 10 帧 →
  `/remote_tap`+`/remote_swipe` 入队并在 `/upload` 响应里带出 `cmds` → `/audio_start`+`/audio` →
  `/status`、`/frame.jpg`、`/live`、`/stream` → `/stop` 收尾产出
  `mirror_*.mp4`（含音轨）+ `audio_*.wav`/`mp3` → 停服务。**全部通过**。
- 手机端：`assembleDebug` 编译通过（见下），真机验收由用户做。
- 备份：改动前把将删/大改的文件整体备份到 `_backup_20260912_mirror_reimport/`
  （`mirror_recorder.py` 在其中的 `removed_from_tree/`）。

---

## 2026-09-13：投屏重移植收尾 + 电脑→手机声音传输（28 个提交，单日最多）

### 电脑声音（同一件事返工了三版，最终定稿）
1. **`sounddevice` WASAPI loopback** —— 抓的是系统播放声而不是麦克风，方向对了但音质差。
2. **`ctypes` 直调 WASAPI loopback 重写** —— 修复键名与语法错，PC 端曾因 `NameError: collections`
   启动即崩。
3. **`pyaudiowpatch`** —— 最终方案。**"全呲啦声"的根因是采样参数不对**：改用
   **独立端口 5435 + 立体声 48 kHz** 后根治。
- 配套：媒体通知（歌曲名/封面）、去掉远程控制里的静音按钮、压掉 `/api/frame` 204 日志刷屏。
- 新增「电脑声音→手机浏览器实时收听」测试模块（绕开安卓播放链路）。
- ⚠️ 音频卡顿根因：**媒体信息每 2 s 无条件重推封面大图**，把带宽吃掉了。

### 投屏
- 投屏页按钮换行防挤扁；关窗口自动停投屏；恢复手机端投屏页入口（index 8）。
- ⚠️ **切模式画面卡死的根因**记入 PITFALLS。

### 其他
- 去掉"连接后自动跳应用详情页"；媒体通知换回简洁样式 + 强制置顶。
- 全库代码审查产出一份问题清单；搭起 LiveMap 测试项目与"监督 AI 协作"通道。

---

## 2026-09-14：LiveMap 离线自绘 + 一批连接层修复

- **地图页改完全离线自绘**（修"页面全黑"）—— 不再依赖在线瓦片。
- 修：投屏连接 401、仅音频时不弹窗、软件内取消无效、剪贴板实时推送、通知打开应用并投屏的模式处理。

---

## 2026-09-15 ~ 09-17：LiveMap 按 12 节规格重写并并入主工程

- 按「功能4 移动路线图」的 12 节规格整体重写（先在 `cs_apps/LiveMap` 独立工程里跑）。
- 手机端：点击无蓝框、双指捏合缩放。
- **最小位移过滤**：离上一个记录点 ≤ 50 m 就不记（`TrackService.kt`），避免原地抖动灌点。
- 开放给同局域网设备访问；去掉分享按钮、默认自动刷新、修渲染撕裂/乱窜/错位。
- 09-17 **并入 PhoneHub 主程序**：手机端深色控制台 + 电脑端进页直显地图；收尾提交并首次推送 GitHub。

---

## 2026-09-18：桌面端"加载慢"与地图页空白

- **地图页大片空白 / 比例不对** → `map.html` 用了 **Chromium 83 不认的 CSS**。
  ⚠️ 内嵌网页一律按 **Chromium 83** 写（`inset:0` 要 87+、`flex gap` 要 84+，都不能用）。
- **"移动路线图一直无法显示"** → 桌面端 **QtWebEngine 初始化顺序**问题。
- 修"接收一次投屏后反复弹出多个手机屏幕窗口"（`mirror_server.py` 的"只弹一次"没生效）。
- 修 Cloudflare 连接后被误报"请先连接手机"以及界面卡死。
- **【定案】两端都不许自动获取公网地址，只能用户手填** —— 撤掉自建 `cloudflared`，改用用户自建的公网地址页。
- 四项体验修复：日志、断连、托盘退出、投屏弹窗。

---

## 2026-09-19：15 条 issue 批量修复 + FTP 文件管理

- 一批 15 条问题集中修完（第二轮收尾在 09-27 补做）。
- 投屏相关按钮改成**一个开关** + 两端状态同步；手机点停止后电脑窗口不再自己弹出。
- **文件管理改走 FTP（5430）**，同时修手机端闪退。
- 手机端能启动"电脑推流画面"；桌面端开机自动拉起 5423 接收服务。
- ⚠️ **新增排查手段：从 Android DropBox 掏手机崩溃堆栈**（`adb shell dumpsys dropbox --print`）——
  比 logcat 可靠得多，后面反复用到。
- 轨迹采集调参，修"跳点 / 后台不记录"；合并"轨迹记录"与"常驻"通知为一条。
- **删除死代码 `locationservice.kt`**（实际用的是 `livemap.TrackService`）。
- 新增"投屏授权框自动点击"；修电脑投屏给手机时电脑鼠标一直闪。

---

## 2026-09-20：首次成功推送 GitHub + 四轮真机反馈修复

- **全量提交并首次推送成功**；顺手清掉记忆里 4 处"项目无版本控制"的过时描述。
- 四项遗留修复：远程控制键盘竖屏/文本输入、摄像头两端卡顿与电脑端主动查看、
  歌曲封面重复编码、电脑端浏览并下载手机文件。
- 第二轮（用户实测反馈 6 条）：文件管理闪退（先掏 DropBox 堆栈）、默认路径改回
  `/storage/emulated/0/`（关键：`requestLegacyExternalStorage`）、摄像头窗口白边、
  独立窗口 + 停推流自动关窗、电脑摄像头预览卡顿、手机停止投屏后电脑窗口关闭。
- 第三轮：摄像头帧链路去掉**重复解码 + 主线程解码**、加帧序号去重、缩小上传尺寸。
- 第四轮：补两处 **WakeLock 续期缺口**（"退后台过一会儿就断"的根因）。
- 第五轮：地图页**历史轨迹回放**（时间轴拖动）+ 三份副本统一。
- 第六轮：通知页**按应用筛选** + 显示应用名（不再是 `com.xxx.yyy`）。
- 第七轮：通知页**远程快捷回复**（在电脑上直接回手机消息）。
- ⚠️ **重要运维结论：桌面端改动必须重启桌面程序才生效**（不是热重载）。
- 按用户要求删除 `优化.md` / `路线图.md` 等 6 份"计划/建议"类文档，并把
  **「什么才算任务」写成长期记忆铁律**（自己生成的计划不算任务）。

---

## 2026-09-21：工作区两次被外部整目录删除 + 一批 UI 改造

- ⚠️ **严重环境问题：工作区被外部整目录删除（当天发生两次，非本项目操作）**。
  恢复办法：`git diff --name-only --diff-filter=D -z` 分批 `git checkout --`，
  **禁止 `git checkout -- .`**（会连未跟踪改动一起冲掉）。教训：大改动尽早提交。
- 手机端「电脑声音」并入「远程控制」页（方案 B）；电脑端音频网页相应瘦身。
- 远程控制封面修复；横屏键盘改**拇指键盘**；修键盘返回落到错误界面。
- 横屏键盘补回文本输入行；修**粘贴文本被剪贴板同步回传手机**。
- 传输历史升级：缩略图 + 成功/失败标记 + 单击查看 + 长按重传。
- 修"截图不进传输历史"；"下载并打开"改走文件传输通道；接入系统分享。
- 修多选下载只成功第一个（**本次改造引入的回归** → 给"手机点名要文件"加发送队列）。
- 记忆目录合并：`.workbuddy-ai/memory` 做成指向 `.workbuddy/memory` 的 **junction**。
- ⚠️ **又踩一次 `packed-refs` 坑**：手写会把 `\n` 变 `\r\n`，毁掉全部引用。
  这条已升格为长期铁律：**绝不要手写 `.git/packed-refs`**。
- 按用户要求恢复此前改错的位置（**动手前先确认是不是"当初特意去掉的"**）。

---

## 2026-09-24：一批 6 组需求 + 用户迁移到新机器

- 通读全部记忆并压缩 `MEMORY.md`（超限会被截断）；安装 `karpathy-guidelines` skill。
- 一批 6 组需求：手机端查看电脑画面支持双指缩放/平移、单击只移鼠标、全屏加虚拟键盘 + 鼠标左右键，
  投屏改双向开关；**手机屏幕窗口的快捷控制挪到独立的「控制面板」窗口**，主窗口只留画面。
- 两项历史需求按用户要求**作废**（远程文件管理多选框、下载通知取消按钮），列入不再跟进清单。
- 用户把桌面端移植到新机器（Python 3.9.10 / 中文用户名）后修三处：
  1. `desktop/requirements.txt`：包名 `qfluentwidgets` → **`PyQt-Fluent-Widgets`**（前者 PyPI 404）、
     补 `PyQtWebEngine`、锁 `werkzeug==2.2.3`、`winsdk` 写全版本号 `1.0.0b10`。
  2. **Windows 中文用户名导致 Qt 找不到平台插件，启动即崩**（`main.py`）。
  3. `opencv` 降到 **4.11.0.86**（4.12+ 在 py3.9 上要求 numpy>=2，与钉死的 numpy 1.24.4 冲突）。
  4. "启动后进程自己消失" —— 加崩溃堆栈落盘 + 地图预热加日志与跳过开关（当时未定位）。

---

## 2026-09-25 ~ 09-26：电脑声音低带宽模式 + 隧道链路定案

- 电脑声音加「低带宽模式」（隧道自动降、局域网原样，封面保留）。
- ⚠️ **根因确定：Cloudflare 隧道不支持 WebSocket 升级** → 音频改走 **HTTP 拉流**（chunked 长连接）。
  中间踩过一串坑：HTTP 流式缺 `config` 推送导致静音、`end_headers` 后没立刻 flush 导致"没声"、
  旧连接抢缓冲、通道判定抖动导致格式反复横跳（加 5 s 防抖）。
- ⚠️ **教训：`print()` 等于没打** —— 诊断一律落盘（手机 `PHlog.txt`、桌面 `log_desktop.txt`）。
  新增「采集电平」统计，作为判断"有没有声音"的唯一硬指标。
- **关键结论：音频页是「无界面」的，深灰空页 = 正常**。
- LiveMap 支持隧道：电脑端兼容 `/5678/api/*` 前缀、手机端地址跟随当前通道。
- 手机操控电脑加**滚轮** op 与**双指手势**（双指禁移鼠标 + 上下滑=滚轮，否则拖拽缩放）；
  左键快速单击改成一次请求（修"变长按"）。
- **仓库改为私有**（用户要求）。

---

## 2026-10-01：手机端 UI 重做 + 并入三个参考工程

- 手机端 UI 重做：导航抽屉 + 线性图标 + 背景卡片/输入框/胶囊。
- 桌面端一度加了"自定义界面背景"（纯色/渐变/图片/虚化，`bg_manager.py`）—— **两天后按用户要求移除**。
- **投屏音频默认不落盘**：只有 PC 端点开始录制才保存。
- 工作区同步：并入 `cs_apps` 三个参考工程源码（LiveMap / Screen_mirroring / audio_web_player），
  并修远程文件管理、文件传输、投屏页。

---

## 2026-10-02 ~ 10-03：切页渐显整批返工 + 启动画面定案

- 复核 `bf.md` 声称已完成的事项（实测确认在位），补掉它没覆盖的真 bug。
- ⚠️ **「连接按钮炸了」根因**：`applyDarkTheme()` 把背景涂成透明 + 按钮底色不统一。
  **定案：按钮底色唯一色源 = `?attr/colorPrimary`**；M3 下 `<Button>` 是 MaterialButton，
  改底色只能用 `backgroundTintList`，**绝不"先设 TRANSPARENT 再 setBackground"**（背景会整片消失）。
- 键盘键帽整片消失（同一类 bug 的更大面积实例）。
- 转场动画：**关闭 = 开启动画的倒放**并放慢；统一倍率由设置页的动画速度滑动条控制。
- 切页渐显整批修复：`collectStaggerItems()` 收集规则放宽、块组件整体算一项、
  `doOnPreDraw` 被重复触发导致入场序列跑多遍、深色底不再往页面里 `addView`。
- ⚠️ **`public.xml` 资源 ID 表**：新增 id 后不 clean 会**进页面即闪退**
  （`NoSuchFieldError`）。后续（10-04）定下"接在真实末尾 + 续编号 + 五项自检"的流程。
- 启动画面（splash）反复定案，最终**只保留系统启动窗口**，Activity 内不再叠 splash。
  ⚠️ 踩过：FrameLayout 层级反了（overlay 必须放成容器最后一个子 View）、
  启动主题消除"点图标 → splash"的空档。
- 剪贴板闪退（10-02 那批改动引入）连错两版才修对。
- 桌面端卡顿实测取证（psutil）：**结论是代码问题，不是主题问题**。
- 首次使用授权：无障碍已开则直接跳通知使用权。

---

## 2026-10-04：启动闪烁根治 + 桌面端主题改「复刻本机 ttk」

- 修启动后多一次闪烁；任意颜色拖拽取色器（手机端设置页）；UI 与图标按背景自动反色；统一圆角。
- 残余闪烁的真正原因：**图标瞬间消失**（启动窗口有图标、首帧没有）。
- 桌面端"还卡"排查：**主因不是 PhoneHub 自己**（Everything 索引 CPU 尖峰），
  顺手治理了索引尖峰。方法论：先量再改，别猜。
- 桌面端完整备份 + 写 `theme_demo.py`（独立预览程序，不依赖 qfluentwidgets）。
- **桌面端主题大改**：`qfluentwidgets` 控件 → **原生 Qt + 全局 QSS**
  （FluentWindow 的标题栏/侧栏/卡片阴影/InfoBar 动画都是 QPainter 手绘，QSS 压不动）。
- ⚠️ **教训：不要猜，直接量** —— 配色改成对**本机真实 tkinter/ttk(vista) 实测取值**复刻，
  而不是凭印象画。这批实测值就是现在 `ttk-light` / `ttk-dark` 的来源。
- 切页过渡换成轻量纯位移实现（去掉整页快照 + 透明特效）。

---

## 2026-10-05：启动画面收口 + 纯 JVM 测试体系 + 输入法

- 启动画面从黑方块改成一个圆（沉浸式）。
- 切页转场加**打断动画**（上一版没播完就再次切换时接管，而不是从零重开）。
- 建立**方案 B 纯 JVM 测试体系**（JUnit + Robolectric，不依赖模拟器）：
  `public.xml` 五项自检 + 深色主题关键值，共 15 个用例。
  ⚠️ **本机无硬件虚拟化（i5-4210U 无 VT-x），官方 AVD / 雷电 / 夜神全部起不来**。
  ⚠️ 测试**直接读源文件**时 gradle 看不见依赖 → 会误判 `UP-TO-DATE` 导致"没跑却报 BUILD SUCCESSFUL"，
  必须在 `build.gradle.kts` 里用 `inputs.files(...)` 声明。
- 电脑声音采集设备失效后**自愈**，不再永久静音。
- **PhoneHub 输入法**：电脑键盘打字接入所有输入框（无障碍 `SET_TEXT` 对微信 X5 自绘输入框无效，
  `commitText` 才是唯一通用路径）；投屏窗口加「切换输入法」按钮 + 置顶开关。
- 三条常驻通知合并为一条；通知点击直达对应界面；常驻通知改用系统 `BigTextStyle` 可展开。
- 传输历史加视频缩略图；修发送记录没记源路径。
- 修「投屏窗口空壳黑屏」（`__init__` 被键盘方法腰斩）。
- ⚠️ **明暗判定收口**：唯一入口 `ui/palette.py` 的 `is_dark()`。以前各处写
  `current_name() == 'dark'`，而真实主题键是 `ttk-light`/`ttk-dark`，**恒为假** →
  深色主题下标题栏一直是白底黑字。自验脚本 `desktop/ui/_smoke_titlebar.py`。

---

## 2026-10-06：演示视频 + 文档校准 + 主题收口到两套

- 本地合成功能演示视频（不动真机）：`demo_build/`，1920×1080 / 129 s / 17 场景。
  - 桌面端截图：真实 windows 平台 + `move(-6000,-6000)`；
    ⚠️ `QT_QPA_PLATFORM=offscreen` 下**文字完全不渲染**（只剩图标和边框），不能用。
  - 手机端截图：**Robolectric NATIVE 真实渲染**（HTML 复刻被用户否掉——"和真实画面一点也配不上"）。
    ⚠️ Robolectric 必须 **4.16**（4.11.1 没有 windows native 库；只覆盖
    `nativeruntime-dist-compat` 到 1.0.19 会因 JNI 不匹配让测试进程崩 `0xC0000409`）。
    ⚠️ `DemoShotTest` 不能用 `idleMainLooper()`（自我投递任务 → 死循环），只能 `idleFor(固定时长)`。
  - 演示视频必须有**操作感**（光标/点击波纹/控件高亮/字幕），纯截图配缩放会被当成"堆图片"。
    控件坐标由 `capture_desktop.py` 用 `widget.mapTo` 导出，**不能肉眼估**；
    ⚠️ 操作层坐标必须跟着 Ken Burns 做同样的 crop+scale，否则光标错位。
- **README / AGENTS.md 校准**：修掉"投屏已迁移到 web_pcscreen"、"页面 12 个"、
  "未使用版本控制"、"没有测试"、"requirements.txt 列的是 PySide6"、"PyQt5 + qfluentwidgets"、
  不存在的 `LocationService`、通道优先级漏了 PAW 等一批过时描述。
- **桌面端主题收口到两套**：软件只提供 `ttk-light` / `ttk-dark`。
  9 套现代风格的配色数据仍留在 `ui/designs.py`，但**已从 `palette.THEMES` 摘掉**，
  改走 `palette.SHOWCASE`，只供独立工具 `ui_showcase.py` 并排预览。
  老 `theme.json` 里存着已下架风格的，按其自身明暗降级到对应的 ttk 主题（深色不会闪成白的）。

---

## 2026-10-10：外置程序随工程走（adb / ffmpeg / Python），不再依赖环境变量

用户要求：找出软件需要的所有外置软件 → 复制进项目 → 代码改用复制过来的那份，
不再依赖系统环境变量；复制来的东西**不入 git**，就放在 `desktop/` 下。

### 盘点结果（代码里真正调用的外部程序）
| 外置程序 | 原来怎么找的 | 用途 |
|---|---|---|
| **adb** | 裸 `'adb'`，靠 PATH（`android-sdk/platform-tools` 仅在一处硬编码） | USB 通道全部操作：`devices`/`reverse`/`forward`/`shell`/`push`/`pull`/`install`；`live_window` 切输入法 |
| **ffmpeg** | `_FFMPEG_CANDIDATES`（工程内 → PATH → 本机绝对路径 `D:\Program Files\...`） | 录制收尾：PCM→wav→mp3、mp4 合音轨 |
| **Python** | 启动脚本写死 `F:\Program Files\python38\python.exe` | 跑桌面端本身；`mirror_server` 用它拉起「手机屏幕」窗口 |
| Windows 自带（shutdown/taskkill/rundll32/explorer/osk/TabTip/msedge） | 按名字调用 | **不复制**——属操作系统组件 |
| cloudflared | **不由代码拉起**（仅设置页提示用户自填公网地址） | **不纳入** |

### 改动
- **新增 `desktop/toolpaths.py`**：外置工具路径的**唯一入口**，返回绝对路径。
  顺序为「工程内 → 工程内兜底位置 → PATH（最后兜底，不破坏老环境）」。
  提供 `ADB` / `FFMPEG` / `FFPROBE` / `PYTHON` / `pythonw()` / `adb_argv()` / `ffmpeg_argv()` / `report()`。
- **复制进工程**（均不入 git，`.gitignore` 已加）：
  - `desktop/adb/`：`adb.exe` + `AdbWinApi.dll` + `AdbWinUsbApi.dll`（8.3 MB）
  - `desktop/ffmpeg/bin/`：`ffmpeg.exe` + `ffprobe.exe` + 7 个 `av*/sw*` DLL（196 MB）
  - `desktop/python/`：便携 Python 3.8.10 运行时 + 运行所需全部依赖（**636 MB / 10057 文件**）
- **改代码**：`connection_manager.py`（所有 adb 调用改走 `_ADB`）、
  `live_window.py`（输入法切换的 adb）、`mirror_server.py`（`FFMPEG` 与拉起窗口的解释器）。
- **改启动脚本**：`start_desktop.bat` / `restart_phonehub.bat` / `install_apk.bat` / legacy 的
  `启动原版.bat` —— 系统那份不存在时自动改用工程内副本。
- **文档**：`AGENTS.md`（新增外置程序表与坑位）、`desktop/requirements.txt`（说明段）、
  新增 `desktop/python_requirements.txt`（内置运行时的说明与重建清单）、
  新增 `desktop/_scan_deps.py`（依赖扫描工具）。
- **legacy 副本**同步：`toolpaths.py` + adb/ffmpeg/python 三份副本 + 同样的代码改动（按 AGENTS.md「两份都要改」）。

### 验证（都是实测，不是推断）
- `desktop/python/python.exe desktop/toolpaths.py` → adb/ffmpeg/python 全部指向 `desktop\` 内部。
- **PATH 清空到只剩 `C:\Windows\System32`** 后：桌面端 **29 个模块全部 import 成功**；
  工程内 adb 可执行；工程内 ffmpeg 实转 mp3 成功（8585 字节）。
- 用工程内 Python 启动 `main.py` 完整跑通：Flask 58627 自检通过、投屏 5423 接收服务启动、
  LiveMap 5678 启动、音频 4598/4599 启动、地图页预热 WebEngine 正常，**无 import/traceback 错误**。
- 用系统 Python 再启动一次，同样无错误（两条路径都验证过）。

### 踩到的坑（都记进 AGENTS.md 了）
1. **只复制同名目录会漏掉单文件模块**：`typing_extensions`、`sounddevice`、`_cffi_backend`、
   `socks`、`brotli`、`_portaudio*` 其实是 `.py`/`.pyd` 单文件，不在同名文件夹里。
2. **`pywin32.pth` 必须一起复制**：它负责把 `win32\` 和 `win32\lib` 加进 `sys.path`，
   漏了就直接 `No module named 'win32api'`（PyQt-Fluent-Widgets 依赖它）。
   同时不要复制用不到的 `distutils-precedence.pth`（缺 `_distutils_hack` 时会报错刷屏）。
3. **依赖扫描扫不到函数内 lazy import 的包**：`waitress` / `mss` / `winsdk` /
   `PyQt5.QtWebEngineWidgets` 四个都是跑起来才发现缺，必须照 `requirements.txt` 补检。
4. **`PyQtWebEngine` 不是真实 import 名**（真实名是 `PyQt5.QtWebEngineWidgets`）；
   其 `QtWebEngineProcess.exe` 与 `resources/` 随 PyQt5 一起复制即可。
5. **沙箱假象（重要）**：沙箱会限制**工作区内**的可执行文件写**工作区外**的路径。
   表现为工程内 ffmpeg 写 `%TEMP%`、工程内 python 写 `C:\Users\...\PhoneHub\` 都报
   `Permission denied`，而**同一份二进制复制到工作区外就完全正常** —— 不是程序缺陷。
   隔离验证的正确做法：把输出目录/`USERPROFILE` 指到工程内。
6. **`desktop/phonehub_ui_assets/`**：`ui/assets.py` 本意生成到 `%TEMP%`，
   但 `%TEMP%` 不可写时会回落到 `desktop/` 下。已加进 `.gitignore` 兜底。
7. ⛔ **验证时绝不动系统 PATH（用户纠正过）**：需求是"程序不依赖 PATH"，
   **不是删除 PATH**。当时所有隔离测试都只是在**自己起的子进程**里临时设
   `$env:PATH='C:\Windows\System32'`（随进程退出即消失），注册表的用户/系统 PATH
   从头到尾没写过一次（事后核对：用户 21 条 / 系统 26 条条目原样，ffmpeg、python38、
   platform-tools 目录都在；裸 `adb`/`ffmpeg`/`python` 命令照常可用）。
   以后再做类似"无外部依赖"的验证，一律用子进程级 PATH，禁止碰环境变量本身。

---

## 2026-10-10：QtWebEngine 改为完全不自动加载（另一台电脑闪退）

用户在另一台电脑上实测：**启动后约 3 秒闪退，日志停在「开始预热内嵌浏览器…」**。
本机复现确认：`QWebEngineView()` 创建即原生崩溃（`0xC0000005`，try/except 拦不住）。

### 处理过程（两步）
1. **第一版（降级重试）**：崩溃记账状态机 + flags 分档（崩 1 次升 `--no-sandbox`、
   崩 2 次禁用、稳定 60 秒清零重试）。**问题依旧**——那台机器连 `--no-sandbox` 都救不回来。
2. **第二版（用户拍板：改成不自动加载）**：两条自动路径全部关死——
   - `main.py`：默认不再调度任何预热（`PHONEHUB_MAP_WARMUP=1` 才恢复）；
   - `location_map.showEvent`：进页面不再自动创建视图（`PHONEHUB_MAP_EMBED=1` 才恢复），
     页面新增手动按钮「**加载内嵌地图**」+ 原有「在浏览器中打开」。
     用户主动点「加载内嵌地图」时**绕过崩溃计数闸门**（否则永远灰着没机会试）。
   - 崩溃记账/降级代码保留，只在手动开启时生效。

### 改动文件（主项目与 legacy 副本各一份，内容相同）
- `desktop/main.py`：预热门控 `_env_on` + 崩溃记账 helper（`_we_read/_we_write/_we_crash_count`）
  + flags 分档 + `_warmup_marker_path/_warmup_allowed/_warmup_mark/_warmup_clear/_warmup_map`
  + `_we_stabilized`（60 秒解除标记/清零）。
- `desktop/pages/location_map.py`：`showEvent` 默认只提示不加载；`_manual_load()` 新按钮回调；
  `_ensure_web` 顶部加"≥2 次崩溃拒绝自动路径、放行手动点击"的闸门。
- 文档：AGENTS.md（⛔ 规则）、本节 HISTORY.md。

### 教训
- **Qt 定时器回调里的 try/except 挡不住原生崩溃**，Chromium 初始化失败是 `0xC0000005` 直接带崩进程；
  对这类第三方渲染引擎，"出问题就彻底别自动碰它、留给用户手动触发"是唯一可靠策略。
- 标志位（`--disable-gpu`/`--no-sandbox`）能治一部分机器的沙箱/GPU 问题，但**不是全部**——
  所以最终形态必须是"默认零自动加载"而不是"带保守标志自动加载"。

---

## 2026-10-10：投屏显示卡顿优化（对方 CPU 更强却 <10fps）

用户在另一台电脑（CPU 高 4~5 代、无独显）上「手机屏幕」窗口只有不到 10 帧。
本机实测把方向修正了：**瓶颈不在解码算力**。

### 关键实测数据（i5-4210U，1080×2340 JPEG → 313×678）
| 路径 | 耗时 |
|---|---|
| PIL draft+BOX（现行显示路径） | median **82ms** / p90 96ms |
| PIL 全尺寸 BOX | 105ms |
| cv2.imdecode 全尺寸 | 137ms |

→ 显示端每帧本来就要 ~80ms（≈12fps），**慢机器上真正致命的是调度与排队**，
不是"CPU 不够快"。对方没有独显时 Qt 软件光栅更慢，一旦排满队就是雪崩。

### live_window.py 的四处修复（legacy 已同步）
1. **⚠️ 修 stride bug**：`_pil_to_pixmap` 里 `img.tobytes("raw","RGB")` 默认按 **4 字节行对齐**补零，
   而 `QImage(...)` 用 `width*3` 当步长 —— 宽不是 4 的倍数时（draft 1/2 后的奇数宽）**整幅逐行错位**。
   改为 `tobytes("raw", "RGB", img.width * 3)`。
2. ~~背压丢帧~~ —— **加错又删掉了，见下面的「失败教训」**。
3. **最小化/隐藏时完全不渲染**：恢复可见的那一拍自动补最新帧。
   ⚠️ 判断必须用 `self.window().isMinimized()` + `self.isVisible()`：`self` 是中央控件，
   最小化时它的 `isVisible()` 仍返回 True，用错就等于没生效。只拦"最小化/显式隐藏"两种确定情况，
   被遮挡但仍可见不能停（画面可能从边缘露出来）。
4. **Windows 定时器精度**：`timeBeginPeriod(1)`。系统默认 coarse timer 粒度 ~15.6ms，
   会把 20ms 轮询合并成 ~31ms → 显示帧率被钉死在 30fps 以下。

### ⚠️ 失败教训：不要给 tick() 加"跳过一帧"的背压丢帧
上面第 2 条曾实现为：上一帧 `render_ms > 周期×0.75` 且距上次渲染结束不足周期的 40% 就跳过本帧。
用户实测**最高 30~40fps 直接掉到 ≤10fps**，随即全部删除（`_pending_skip` / `dropped` /
`_t_render_end` / 状态栏「·丢N」都不在了，tick() 里留了注释防止以后重犯）。错在哪：
- **前提就是假的**：`tick()` 在 UI 线程里**同步**调用 `render()`，Qt 定时器不会把过期帧排队——
  不存在"队列越积越深"这回事，也就没有可解的问题；
- **等于主动腰斩帧率**：手机产帧可以高于 20Hz 轮询，"每两拍渲一拍"直接把上限砍半；
- **判据恒真**：`render_ms≈80ms` 时"距上次渲染结束 <8ms"几乎每次都成立，条件形同虚设。
→ 显示端要提速只能让 `render()` 本身更快（draft 降采样 + BOX/BILINEAR 那套），绝不能靠主动丢帧。


### 给那台电脑的排查顺序（不用改代码就能试）
- 手机端画质档位降到 **0（720p/q55）**：显示端 82ms 的解码缩放大头直接砍半以上；
- 确认增量瓦片模式生效（手机端会发 `X-Tiles`，PC 端只做合成+一次编码）；
- 看状态栏「渲染xxms」：>15ms 说明卡在 PC 显示端；fps 低但 render_ms 小 → 查网络/手机端。

### ⚠️ 本机基线（供对照，别把改动当成回退）
同一条 `draft()+BOX` 路径，**窗口尺寸不同差一个数量级**：
| 源 → 目标 | median |
|---|---|
| 1080×2340 → 313×678（AGENTS 里记的老数据） | ~10ms |
| 1080×2340 → 497×1080（本次实测，窗口开大） | **82ms** |

→ 渲染耗时随**目标像素数**近似线性增长（老 i5-4210U 上）。所以"之前 30~40fps、现在 ≤10fps"
先分清是①代码回退还是②窗口拖大了：后者不是 bug，把窗口缩小或降画质档位即可。
本次投屏改动对 HEAD 的净差异只有 stride 修复、最小化不渲染、`timeBeginPeriod(1)` 三项，
**没有任何一处会降低帧率**（背压丢帧已彻底删除）。

---

## 2026-10-18：投屏改 H.264 硬编码 + 三项流畅度优化 + Miracast 调研

> 当日工作日志见 `.workbuddy/memory/2026-10-18.md`；踩坑细节见 `.workbuddy/memory/PITFALLS.md` §T~§X。
> 涉及两台电脑：A 机（本机 i5-4210U）与 B 机（192.168.3.40，i5-13500H）。**两台当晚已关机。**

### 1. 外置程序随工程走（adb / ffmpeg / Python）

- 新增 `desktop/toolpaths.py` —— **外置工具路径的唯一入口**（工程内优先 → PATH 兜底）
- 复制进工程（均 `.gitignore`，不入库）：`desktop/adb/`（8.3MB）、`desktop/ffmpeg/bin/`（196MB）、
  `desktop/python/`（637MB 便携运行时）
- `connection_manager.py` 全部改用 `_ADB`；`mirror_server.py` 删掉硬编码的 `D:\Program Files\...` 候选

⚠️ **PATH 环境变量一个字都没动**（用户明确要求）。改造目标只是"程序不依赖 PATH 运行"，
不是"清掉 PATH"。已验证注册表完好（用户 21 条 / 系统 26 条）。

### 2. 方案 A：瓦片包原样转发（服务端零编解码）

**关键实测**（i5-4210U，真实 UI 内容）—— 服务端那次「整帧重编码」就是卡顿元凶：
| 分辨率 | 仅解码 | 解码 + 整帧重编码 | 差距 |
|---|---|---|---|
| 540p | 36ms (27.8fps) | 89ms (11.2fps) | **2.5×** |
| 720p | 45ms (22.4fps) | 122ms (8.2fps) | **2.7×** |
| 1080p | 131ms (7.6fps) 312ms (3.2fps) | | **2.4×** |

**改动**：`/stream` 输出两种 part（`image/jpeg` / `application/x-ph-tiles`），
瓦片包**原样转推**，贴图搬到「手机屏幕」窗口自己做（`_TileAssembler`，
基线保持**显示尺寸**；`draft()` 必须在 `load()` 之前）。
新增 `POST /request_full`（窗口基线作废时请求整帧，否则永久卡住）。

**效果**：540p 29.5→5.3ms（5.5×）、720p 38.9→3.4ms（11.6×）、1080p 82.8→4.5ms（**18.6×**）。

### 3. ⭐ H.264 硬编码改造（核心）

**动机**：用户拿系统「无线显示器」对照 —— 后者能跑满 60fps、带宽不到 1MB/s、画面清晰，
因为它用的是**手机硬件 H.264 编码器**（`OMX.hisi.video.encoder.avc`，专用芯片 + 帧间压缩）。

**手机端**：新增 `app/src/main/java/com/phonehub/h264encoder.kt`
`VirtualDisplay` 直接渲染进 `MediaCodec` 的 **input Surface**：
```
屏幕内容 → 硬件编码器（专用芯片）→ H.264 裸流    （全程不经过 Bitmap / JPEG）
```

**桌面端**：`mirror_server.py` 用常驻 ffmpeg 子进程解码（独立读取线程，绝不阻塞 `/upload`）。

**效果**：
| 指标 | 改前（软件 JPEG）| 改后（H.264）|
|---|---|---|
| 帧率 | 9~21 fps | **57~74 fps（稳定 60）** |
| 手机日志 | — | `H.264 硬编码启动 540x1170 @60fps 2106kbps` |
| B 机 CPU | 5% | 7%（含 ffmpeg 解码）|

**踩的关键坑**（细节 PITFALLS.md §T1/T2）：
- `KEY_PRIORITY`/`KEY_LATENCY`/`KEY_PREPEND_HEADER_TO_SYNC_FRAMES` 麒麟 810 不支持 → `Error 0x80001001`
- 分辨率必须 **4 对齐**（`alignment 4x4`）→ 540×1170 实际编成 540×**1168**
- **`-fflags nobuffer` 会让管道解码一帧都出不来**（文件解码却正常，极具误导性）
- 必须 `-probesize 200000`；读取必须 `read1(n)` 不能 `read(n)`
- **输出 mjpeg 不能 rawvideo**（bgr24 每帧 1.9MB × 60fps = 113MB/s 过管道，帧率钉死 8.6fps）
- **`-q:v` 是 qscale：2=最好**。写成 5 会"糊成屎"（实测真实屏幕：q5 53.2KB / q2 81.4KB）

**最终 ffmpeg 命令**：
```
-probesize 200000 -analyzeduration 200000 -f h264 -i pipe:0
-vsync passthrough -f mjpeg -q:v 2 -huffman optimal -flush_packets 1 pipe:1
```

### 4. NAL 批量合并 + 连环 Bug 修复

**动机**：编码器一次 dequeue 只吐几十~几百字节的小 NAL，逐段发 HTTP 时**请求头开销比数据还大**
（实测每帧 110~135KB，绝大部分是这个开销）。
**做法**：H.264 片段先进 `batch`，攒够 32KB / 8 段 / 含关键帧就合并成**一个**请求发出。

当天修掉的 bug（每个都有实测证据）：
| 现象 | 根因 |
|---|---|
| 投屏进程崩溃 `NoSuchElementException: List is empty` | 3 个上传线程**共享同一个批次列表** → A 刚 clear 完 B 就 `.last()`。改为**每线程局部变量** |
| 帧率崩到 5.4fps | `pollFirst(200ms)` 阻塞，攒批变"每 200ms 发一批" |
| **死锁**（ffmpeg 在但 CPU 空闲、received=0）| `_h264_push` **持锁写管道** → ffmpeg stdout 满不读 stdin → 互相等待。改为锁外写 |
| **只显示第一帧** | ①缺 `global _h264_last_jpg`；②解码线程写 `_h264_queue` 而 `/stream` 读 `_live_queue`，后者只有死代码在填 |
| 帧全丢 | 缺 `global _live_seq` → `UnboundLocalError`（**同类错犯三次**）|
| 多帧只出第一帧 | `if len(buf) >= fb` 而非 `while`，多余字节被丢 |

**崩溃修复的证据**：手机日志从"共发送 **0** 帧"变成"共发送 **280** 帧，失败 20 帧"。

### 5. 三项流畅度优化

用户选 **A**（继续优化自研方案），并要求 1/2/3 全做：

| # | 优化 | 实现 | 关键参数 / 效果 |
|---|---|---|---|
| 1 | **自适应码率 ABR** | `measureRtt()` + `maybeAdaptBitrate()` | RTT<25ms 好 / >45ms 差；降 ×0.8 **立即**、升 ×1.1 需连续 **12** 次好样本；限流 500ms；800Kbps~6Mbps。日志 `[ABR] RTT ewma=... → 码率 ...` |
| 2 | **抗抖动** | `/stream` 改「最新帧覆盖」模型 | 实测最大帧间隔 **1859ms → 141ms**，std 改善 **5.2×**，fps +42% |
| 3 | **省带宽档** | `isEcoTier()` / `mirror_eco_tier`（默认关）| **720×1560 @800Kbps**，竖屏原生比例无黑边；目标单帧 43KB→~16KB |

**抗抖动推翻重写 3 次才定**：
| 版本 | 方案 | 结果 |
|---|---|---|
| 1 | 节拍器 `next_due` 按 1/60s 吐 | ❌ 输出 15-20fps < 输入 45-50fps → 队列堆满 → **延迟 3-4 秒 + 撕裂** |
| 2 | 丢中间帧 | ❌ `/stream` 0 part（与 `starved` 打架 + 又缺 global）|
| 3 | latest + clear 队列 | ❌ 多消费者互相偷帧 |
| **4** | **`_live_jpeg` 覆盖模型** | ✅ 唯一可用 |

**教训**：投屏不是放录像，用户只要"当前这一刻"的画面。旧帧被覆盖天然就是节流，
输入再快输出也只有 60Hz；多消费者读同一槽位互不干扰。

### 6. ⚠️ 帧率回退的真凶：`timeBeginPeriod(1)`

用户反馈"现在的帧率低于最一开始"，逐层测量后定位：

```
Windows 默认定时器精度 = 15.6ms
sleep(16.67ms) → 实测耗时 31.24ms
2 秒内只循环 65 次 = 32.2 Hz（理论 120 次）
```

`live_window.py` **早就调了** `winmm.timeBeginPeriod(1)`，但**`mirror_server.py` 是另一个进程，
自己从来没调过** —— 这就是"现在比一开始慢"的直接原因（早期版本没有那个 sleep 循环，是后来加的）。

**修复**：新增 `_raise_timer_resolution()` / `_restore_timer_resolution()`，
在 `start_server_thread()` 调用、`stop_server()` 的 `finally` 里还回。
**验证**：32Hz → **57Hz**；端到端 18.6fps → **28.4fps**。

顺带给 `/stream` 的 `Response` 加 `direct_passthrough = True` + `X-Accel-Buffering: no`
（werkzeug 默认会攒块再发，打乱 60Hz 节奏）。

### 7. ⚠️ 仍未解决：`/stream` 只到 28fps（目标 60）

**已排除 9 个因素**（都有实测数据）：
| 场景 | 频率 |
|---|---|
| 纯 sleep(1/60) + `timeBeginPeriod(1)` | **58 Hz** |
| 裸 socket（16.7ms 发 50KB）| **56 次/秒** |
| 纯 werkzeug 生成器（52KB/帧）| **55 块/秒** |
| **复刻 `/stream` 结构**（锁+去重+dict 取值）| **54.5 块/秒** |
| 锁竞争（生产者 113Hz vs 消费者 60Hz）| 57 Hz |
| ffmpeg 解码 / PIL 解码 / `/upload` HTTP | 115fps / 110fps / 56 批/s |
| **真实 `mirror_server.stream`** | **23~28 块/秒** ❌ |

同样的结构、同样的数据量，框架和逻辑都没问题，但**真实路由比复刻版慢一半**。
下次开机第一优先级：给 `gen()` 内部逐行计时，或查 `before_request`/`after_request` 钩子、GIL 竞争。

### 8. Miracast 调研结论：第三方用不了

**实测对比**（B 机，用户正在用系统投屏）：
| 指标 | Miracast | PhoneHub |
|---|---|---|
| 带宽 | 下行 **1,355 KB/s（≈11 Mbps）** | ~300 KB/s |
| B 机 CPU | **1%** | 14% |
| 拓扑 | **WiFi Direct P2P**（B 机 SoftAP `192.168.137.1`，不经路由器）| 走路由器中转 |
| 链路抖动 | P2P 无竞争 | ping mdev **9.2ms** |

**GitHub 搜索**：`albfan/miraclecast` 能 clone 但 **Linux-only**；其余候选全 404。

**重大发现**：官方 Sink API 确实存在 —— `Windows.Media.Miracast.MiracastReceiver`
（`C:\Windows\System32\MiracastReceiver.dll`），全套成员含 `MiracastReceiverSession` +
`MediaSourceCreated`（直接给 `MediaSource`，比抓屏干净得多）。实测**可激活、可 `CreateSession(null)`**。

**但 `Start()` 恒拒绝**（A 机 `UNKNOWN_FAILURE(1)` / B 机 `MIRACAST_NOT_SUPPORTED(2)`）。

**根因**：`Microsoft.PPIProjection` 的 manifest 用了两个 **restricted capability**：
```xml
<rescap:Capability Name="teamEditionExperience" />
<rescap:Capability Name="inputForegroundObservation"/>
```
授权记录按 **PackageSid** 硬绑在 `HKLM\SOFTWARE\Microsoft\SecurityManager\CapAuthz\ApplicationsEx\`，
**全机 250 个 AppX 应用里只有它一个持有**。

**试过并失败的绕过路径**（都别再试）：PS 5.1 WinRT 投影、`CreateSession(null)`、
Python `winsdk`（`CoreApplicationView` 不可实例化）、管理员权限、开发模式、
先跑系统 Receiver 初始化、自签 MSIX（PackageSid 不匹配）。

**决定性对照**：同一时刻系统 `Receiver.exe` 能正常跑，第三方调同一个 API 被拒
→ **证明是 API 权限层封锁，与硬件无关**（B 机 `Wireless Display Supported: Yes` 双 Yes 也一样被拒）。

**兜底**：`desktop/cast_receive.py`（128 行）借系统接收端 + `mss` 抓屏 + PyAudio WASAPI 环录音频。
硬限制：`PrintWindow` 对 UWP 抓不到内容（实测非黑像素 **0.0%**）→ 系统窗口**必须露在屏幕上**。

### 9. 构建：`gradle.properties` 调整 + 一个我犯的错

调整：`-Xmx768m` → `-Xmx2g`，去掉 `-XX:HeapBaseMinAddress=5g`，
开 daemon/parallel/caching/configureondemand + `kotlin.daemon.dir=F:/PhoneHub/.kotlin-daemon`。

⚠️ **我曾据"1.2~1.3 分钟的构建"宣称"快 5.6 倍"—— 这个结论不成立**：
那是**无改动的增量空跑**（实测无改动重建只要 **0.2 分钟**），真实改代码的构建仍是 **7 分钟**，
因为 **Kotlin daemon 连接失败回退到 in-process 模式**
（`AccessDeniedException: ...\AppData\Local\kotlin\daemon\kotlin-daemon-client-tsmarker*.tmp`）。
**教训：判断构建是否真的跑了，必须看有没有 Kotlin 编译任务执行，不能只看总耗时。**

### 10. B 机远程执行：进程无法常驻

**现象**：通过 SSH 启动的 Python 进程，SSH 会话一结束就被回收 → 手机端 `Connection reset` → 投屏中断。

试过：`Start-Process` ❌ / `schtasks /SC ONCE` ❌ / `schtasks /RU SYSTEM` ❌（无桌面会话）/
`cmd /c start` ❌（阻塞 SSH）/ `Start-Job` ❌ / **WMI Create + 输出重定向到文件** ✅（唯一稳定）。

**最终**：让用户本地双击最可靠 —— 已放 `C:\Users\华为\Desktop\启动PhoneHub.bat` + 启动组副本。

远程方式本身：**paramiko 3.5.1**（`desktop/remote.py`）。
系统 `OpenSSH_8.1p1` → 远程 `9.5` 会因 `publickey-hostbound@openssh.com` 不被识别而 `Permission denied`，
paramiko 没这个问题。⚠️ `ssh-keygen -N '""'` 在 PowerShell 里存的是**字面两引号**密码，paramiko 要 `password='""'`。

### 11. 当天新建的测试工具（可复用）

| 文件 | 用途 |
|---|---|
| `desktop/test_h264_local.py` | H.264 端到端 + MD5 验画面在更新 |
| `desktop/test_stream_tearing.py` | 粘包/撕裂检测（531/531 帧完整，0 跨块）|
| `desktop/test_client_parse.py` | 客户端收帧验证（进程内，不需窗口）|
| `desktop/test_jitter_e2e.py` | 抗抖动对照 + ±18ms 抖动注入 |
| `desktop/test_frame_geometry.py` | 帧几何与 QLabel 比例 |
| `desktop/test_live_window_e2e.py` | 真实 live_window 进程端到端 |
| `desktop/test_cast_ingest.py` / `test_cast_grab.py` | Miracast 抓屏入口 |
| `desktop/phone_start_mirror.py` | 手机自动化（唤醒→连接→投屏页→启动→授权）|
| `desktop/_ui_parse.py` | uiautomator XML 解析 |
| `desktop/_scan_deps.py` | 依赖扫描（重建便携运行时）|
| `desktop/python_requirements.txt` | 便携运行时重建说明 |

⚠️ 写这类脚本的三个坑（PITFALLS.md §W）：`HERE` 要**硬编码** `F:\PhoneHub\desktop`
（放 `.tmp` 会 import 失败）；必须 `PHONEHUB_LIVE_WINDOW=0` + `LIVE_AUTO_OPEN=False`
关掉幽灵第二消费者；灌流要按真实 60fps 节奏，灌太快会测出虚假低帧率。

### 12. 当天用户明确的约定

| 约定 | 原话 |
|---|---|
| **禁止修改 PATH 环境变量** | "path环境变量禁止动，恢复回去"（原意只是"不依赖 PATH 运行"）|
| **不要归咎中文用户名** | "为什么非要不能用中文的？" |
| **不要自行操作手机测试** | "以后你不要操作手机自测，除非我让你这么干" |
| **用打包 APK 验证语法** | "以后验证语法是否正确就直接用打包apk来测试" |
| **多线程打包** | "以后打包尝试使用多线程打包（如果可用）感觉现在太他妈慢了" |
| **只安装，别的别干** | "你只安装，别的别干就行" |

### 13. 交付状态（关机前）

- `mirror_server.py` / `live_window.py` / `toolpaths.py` —— **A / legacy / B 三处哈希一致**，语法 OK
- APK `app-debug.apk` **13.70 MB**（2026-10-18 15:37），已装手机（`lastUpdateTime 16:00:24`），
  含 H.264 + ABR + 省带宽档 + 尺寸上报修正
- 临时测试文件与进程已清理；**两台电脑已发出 30 秒关机指令**







---

## 2026-10-26 · Lead 亲自全量审核（22 项）+ 一个真缺陷修复

用户原话：「我不测试，你再亲自全部审核一遍」。所以这一轮**不采信任何队员结论**，
全部由 Lead 自己写离屏探针 + 亲自读代码复核（探针：`desktop/.cache/_lead_audit_{B,C,D,E,F}.py`，
158 条断言，可复跑，零真机操作）。

### 1. 审核结论

- **22 项全部通过**：窗口/界面 34 条、scrcpy 44 条、音频与切换 33 条、画面与录制 25 条、输入与面板 22 条。
- **抓到并修掉 1 个队员漏掉的真缺陷**：

  `mirror_server._purge_pcm_artifacts()` 原来只扫 `OUTPUT_DIR`，而裸 PCM 在 2026-10-25 已改写到
  临时目录 `_audio_tmp_dir()`（`%TEMP%\PhoneHub_audio`）→ **临时目录里的孤儿 `.pcm` 永远不会被清**。
  实测证据：`%TEMP%\PhoneHub_audio\audio_20261025_214339.pcm`（0 字节）**活过 4 次重启**。
  修法：扫盘目标改成 `[OUTPUT_DIR, _audio_tmp_dir()]`（同一路径只扫一次），三份副本同步
  （`desktop/mirror_server.py` / legacy / `cs_apps/.../server.py`），三份 py_compile 通过、
  `check_copies` 仍 `致命 0 / 待同步 0`。
  验证：造一个孤儿 `.pcm` → `_purge_pcm_artifacts(force=True)` 已删；产物目录同样生效；
  非 force 仍保持 3 秒节流。

- 桌面 app 期间自己退出过一次（日志尾部 `KeyboardInterrupt @ file_transfer._refresh_speed_label`，
  是中断不是崩溃堆栈），已重启；启动日志干净、58627/5423 均在听。

### 2. 关键复核数据（挑几条最能说明问题的）

| 项 | 实测 |
|---|---|
| #0 窗口不超屏 | 假屏 1366x728 → 竖屏外层 676、横屏 460、1080x2340 与 2340x1080 同样 ≤728，两栏都在 |
| #1 块缝缝合 | 停 300ms 后推反相块：gap/seam 各 +1，边界台阶 1.8 → **0.09**（缩小 20 倍） |
| #6 scrcpy 居中 | 竖屏在画布内左右边距 89/90、横屏 233/233，flags `0x0014`（不抢 Z 序/不激活） |
| #7 清帧闸门 | 收帧中 409 → 静默 172ms 仍 409 → 静默 516ms 200（had_frame=True）→ 清后 `/frame.jpg` 204 |
| #21 自愈 | 前 29 帧 204 → 第 30 帧起 200，`capture_video` 自动变 True，`/frame.jpg` 能取到真 JPEG |
| #22 录制计数 | 第一段 received=40；停止后 elapsed=0 / received=0；第二段 elapsed=0.70s（从头算）；0 个 `.pcm` |
| #18 顶栏开关 | 关掉后画布 **+26px** 而窗口总高不变（这是设计意图），底栏恒在 |
| #2 面板 | 上/中/下三带"有封面 vs 无封面"色差 41.1/41.0/24.5（改前下方仅 25%）、按钮 48x48 |
| #4 画质 | 放大灰阶级数 229、相邻跳变 ≤2（BILINEAR）；H.264 请求线程内无 `imdecode` |
| #20 回执 | 成功/失败(带原因)/3s 无响应/迟到 四态正确；`volume_max` 15→30 |
| #19 输入 | 面板输入框与手机屏幕窗口两条路径都能把整段中文按 `key` 下发，不依赖焦点 |

### 3. 门禁（Lead 亲跑，全部绿）

```
check_copies        8 对 | 致命 0 | 待同步 0 | md5 全一致
compile_all --all   147 文件 PASS 147 / FAIL 0
import_smoke        12/12（main 5 / legacy 5 / ref 2）
run_all --strict    PASS 63 / FAIL 0 / WARN 0 / SKIP 0
```

### 4. 待用户首次使用时肉眼/听觉确认的部分

音频听感、scrcpy 居中与清晰度切档的观感、输入法真机打字、控制面板按钮回执的体感 ——
模拟侧都有对应断言，但真机听感/视觉只能用户自己看（用户已表示不测试，故本轮只做模拟验证）。

---

## 2026-10-26（下午）· Round 2：用户新报 7 个问题

用户报的 7 条 → 真因 → 修法（团队 8 人同一套流程：全员审查 → 修 → 交叉审查 → 模拟自测 → 收口）。

| # | 用户描述 | 真因（本次查明） | 修法要点 |
|---|---|---|---|
| 1 | 切仅音频时手机还在发画面、上行过大 | **两条叠加**：① 电脑端在投屏中改「投屏方式」时，手机端 `mirror_start` 分支只写 prefs、`if (!mirrorRunning)` 直接跳过 → 服务**没收到重建指令**；② H.264 路径 `onH264Nal()` 没有 `MODE_AUDIO_ONLY` 门控，编码器活着就满速入队 | 手机端：`mirror_start` 已投屏时调 `applyMirrorSettingsIfRunning()` 热应用；`onH264Nal` 首行硬门控；两处无条件 `startUploaders()` 改为仅 `wantVideo` 时启动；PC `/status` 新增 `rx.*`（画面/音频分流速 + `video_codec` + `dropped_*`，记账在 204 判断之前）；mode=1 时关闭 #21 的 30 帧自愈；新增一键判读探针 `desktop/.cache/rx_probe.py` |
| 2 | scrcpy 下切仅音频：窗口闪一下就退出，手机端也停止投屏 | `_stop_scrcpy_async` 后台 terminate（0.5s 才真死）期间，`_follow_timer` 驱动的 `_follow_scrcpy` 把"主动停"误判成"崩溃" → 走 `_stop_scrcpy(quiet=False)` 发 `mirror_stop`、或 `_fallback_selfbuilt` 反手要求开画面 → 手机 `notifyPcStop` → `/stop` → 服务端 `kill_live_window()` 杀窗口 | terminate **之前**置 `_scrcpy_stop_reason/_scrcpy_intentional_stop_ts/_scrcpy_intentional_stop_proc` 并先停 `_follow_timer`；`_fallback_selfbuilt` 在 `mode==1`/`_media_panel_on` 时整段早退；`_follow_scrcpy` dead-proc 分支改"对象判据优先 + 5s 时间窗次判据"；离开仅音频清三标记（保住"用户真关 scrcpy → mirror_stop"） |
| 3 | 通知区未授权时无内容/很慢；点刷新闪一堆窗口 | ① `NotifPanel` 未知授权态整块隐藏（等 5 秒 status）；② 已知未授权仍白发 `get_active_notifications` 白等 3 秒；③ "闪窗口"真因＝**手机被反复 startActivity 到通知使用权设置页**（PC 侧刷新链路实测 0 窗口） | 未知态立刻显示"正在检查手机通知权限…"；已知未授权不发命令 + 30s 手动刷新节流；「去手机授予」3s 冷却 + 按钮禁用 + 不自动重试；手机端 `request_notif_permission` 加 2s 节流（重复指令只回执不跳转） |
| 4 | 切到 PhoneHub 输入法后，按钮应变成"切换回原有输入法" | 原来 `ensureDefault()` 只有单向"切到 PhoneHub" | 手机端 `toggleDefault()` + prefs `ime_prev_default` 记住原输入法；回执带 `to=phonehub\|prev`、`prev=<id>`、无历史回 `no_prev_ime`；PC 按钮/状态行按回执两态切换 |
| 5 | 输入文字：输入法还没就绪时点了提示失败，等 0.4s 再发才行 | `handleKeyInputFromPc` 切完只 `delay(150)` 重试**一次** | `retryCommitViaImeAsync()`：150→300→600ms 指数退避（累计 1050ms < PC 3s 超时），每拍 `tryRequestRebind()`；成功回执写"第 N 次重试成功"，全败才回落无障碍 |
| 6 | scrcpy 窗口右边少 20px、下边少 200px | `_scrcpy_nat_wh`（接管瞬间的窗口矩形）当视频比例用，可能取到建窗初期的错误尺寸；且画布比例≠视频比例时居中必留边 | 比例改确定性 `_video_wh()`（手机分辨率 × `-m`，短边 8 对齐：720→336x720 / 1080→496x1080 / 1440→664x1440）；SetWindowPos 后回读 GetWindowRect（差 >2px 重试一次）；留边 >6px 按视频比例重排窗口本身（同形状只排一次、用户拖过永久不抢；`CANVAS_REFIT_GAP_PX=10**9` 一键回退）；顶栏显示「视频 WxH」；转屏后重探 `wm size` |
| 7 | 焦点在投屏窗口里无法切换输入法（点击/快捷键都无效） | scrcpy 以 `--keyboard=disabled` 启动、键盘靠本窗口 `keyPressEvent`；焦点在 scrcpy 窗口时本窗口收不到按键 | 新增 **RegisterHotKey 全局热键**（系统级、与焦点无关）：Ctrl+Alt+T 输入文字到手机 / Ctrl+Alt+I 切换输入法 / Ctrl+Alt+M 置顶；原生事件过滤器返回 `(bool,int)`；弹窗 `WindowStaysOnTopHint` + `SetForegroundWindow`（scrcpy 是 owned window 会压住普通子窗口）；关窗/hide 注销并复位状态 |

### 验证（Lead 亲跑，全部本机模拟、零真机自测）

```
check_copies        致命 0 / 待同步 0 / md5 全一致（live_window main↔ref 完全一致）
snapshot 漂移        消失 0（三方并发改 live_window 未丢函数）
compile_all --all   147 文件 PASS 147 / FAIL 0
import_smoke        12/12
run_all --strict    PASS 96 / FAIL 0 / WARN 0 / SKIP 0（含新增 R2 组 33 条）
Lead 独立审核探针    39/39 PASS（_lead_audit_R2.py，不复用队员断言）
Kotlin              :app:compileDebugKotlin BUILD SUCCESSFUL
APK                 已构建并安装（12.2MB）
桌面 app             已重启，58627/5423 正常，启动无 traceback
```

> 注：J5（录制产物）在多人并发跑 harness 时偶发 FAIL，单跑必过——属测试台并发 flake，已确认非产品缺陷。

### 需用户真机确认（按禁令 agent 不自测）

1. **#1**：手机投屏中 → **在电脑端**把「投屏方式」改成仅音频 → 30 秒后跑
   `& "F:\Program Files\python38\python.exe" F:\PhoneHub\desktop\.cache\rx_probe.py`，
   期望：`rx.video_bytes_per_s=0` 且 `codec=none`（退出码 0）；>0 即复现（`codec=h264` ⇒ 编码器还在跑）。
2. **#2**：scrcpy 投屏中切「仅音频」→ 窗口**不消失**、直接变媒体面板、手机端**仍在投屏**；切回音视频 scrcpy 立刻回来。
3. **#3**：未授权时打开控制面板 → 通知区立刻出提示 + 「去手机授予」；连点 3 次手机**只弹 1 次**设置页。
4. **#4**：点「切换输入法」→ 按钮变「切换回 <原输入法>」→ 再点切回。
5. **#5**：刚切完输入法立刻打字 → 应 ≤1.05s 自动补上（状态行显示第 N 次重试成功）。
6. **#6**：scrcpy 画面应**四边贴满**（顶栏「视频 WxH」可核对）；转屏自动跟随；手动拖过窗口后不再被自动改回。
7. **#7**：焦点在 scrcpy 窗口时按 Ctrl+Alt+T → 弹出输入框（压在画面上），打中文能进手机；Ctrl+Alt+I 切输入法；关窗后热键失效。

---

## 2026-10-26（Round 5）：窗口再矮一截 / 上传速率监视器 / 封面丢了（真因：匹配算法）

用户报 3 件事（第 3 件"scrcpy 窗口怎么改"他后面再说，本轮没动）：
1. "scrcpy 下的手机屏幕依然有点高，再让窗口等比例矮一些"
2. "投屏时上传网速太快 —— 给我写个单独的 py 程序，tkinter 监测当前手机发送的是音频/视频/音视频和每秒的速度和当前这一帧的大小"
3. "歌曲封面呢？日志里『采用[手机] 0 字节』是怎么回事？之前还能获取"

### #1 窗口高度：真的量出来的，不是猜的

**证据链**（用户日志 + 本机实测）：
- 用户屏是 **1366x768**，扣任务栏后可用高 **728**；
- 旧公式 `max_canvas_h = (客户区高 - chrome_h) * 0.98` → 画布 **594~602**px、
  窗口外层 **≈715**px = 可用屏高的 **93~98%**，几乎顶天立地 → 用户"依然有点高"；
- 日志 `[投屏B] 首次接管：视频尺寸=(664, 1440) 比例=0.4611 scrcpy 实得=(…,274,594)`
  证明**比例**是对的（0.4611 vs 手机 1080/2340=0.4615），问题只在**绝对尺寸**。

**修法**（`live_window.py`，三份副本同步）：
- 新增常量 `CANVAS_H_OF_AVAIL = 0.70`：画布高 = 屏幕可用区高 × 0.70（**单一旋钮**，
  改 `1.0` 即回到"几乎占满"的旧行为）；
- `_fit_window_to()`：把该上限叠加到原有 0.98 口径上，且**宽被抬高时高度按宽回算**
  （`target_h = round(target_w * fh / fw)`），保证画布比例始终等于视频比例；
- 窗口最小宽 **240 → 200**、画布（MirrorView）最小宽 **240 → 120**：
  240 会把竖屏画布的宽钳住，导致高度降不下来（实测画布被钳成 240x481=0.4979，
  左右各留 9px 黑边）；宽度下限 `max(target_w, 240) → 200`。

**实测（离屏，`desktop/.cache/_r5_fit_height.py`，10/10 通过）**：

| 视频形状 | 画布 | 画布比 vs 视频比 | 窗口外层 | 占可用高 |
|---|---|---|---|---|
| 664x1440（1440p 档） | 222x481 | 0.4615 vs 0.4611 | 222x563 | 77% |
| 496x1080（1080p 档） | 221x481 | 0.4595 vs 0.4593 | 221x563 | 77% |
| 1440x664（横屏） | 819x378 | 2.167 vs 2.169 | 819x460 | — |

→ 比旧的 676 高**矮 17%**，比例误差 <0.1%，外层完整落在可用区内。

### #2 新增 `desktop/rx_monitor.py`（独立 tkinter 监视器）

用户要的"单独 py 程序"：**纯标准库**（tkinter + urllib），不依赖 PyQt5/requests，
不碰 adb、不碰手机，只读本机 `http://127.0.0.1:5423/status`：

```
python desktop\rx_monitor.py            :: 自己的 cmd（裸 python 就是那个 3.8）
python desktop\rx_monitor.py --json     :: 只打印一次 rx 数字
python desktop\rx_monitor.py --port 5423 --interval 0.5
```

界面：大号「谁在传」（没有在上传 / 仅在传音频 / 仅在传视频 / 音视频都在传）、
视频与音频各自的 KB/s + Mbps + 帧(块)/s + 累计、合计速率、
**当前这一帧的字节数与编码尺寸**（`664x1440`）、PC 侧丢弃、PC 解码帧、
60 秒双色曲线（视频/音频）、置顶/暂停/重置曲线/复制诊断。
**判读报警**：仅音频模式下画面速率 > 3 KB/s → 红字「⚠ 仅音频模式却还在传画面」；
仅画面模式下音频 > 3 KB/s → 黄字报警（这两条正是 #1 那类 bug 的现场特征）。

服务端配套（`mirror_server.py`，只加字段不改旧字段）：
- `_rx_note_video(nbytes, kind, w=0, h=0)` / `_rx_note_audio()` 记 `last_frame_*`、`last_audio_*`；
- `/upload` 读手机头 `X-Frame-W/H`（编码器实际输出尺寸）传给 rx；
- `/status.rx` 新增：`last_frame_bytes / last_frame_kind / last_frame_w / last_frame_h /
  last_frame_age / avg_frame_bytes / last_audio_bytes / last_audio_age /
  video_frames_per_s / audio_chunks_per_s / audio_chunks_total / total_bytes_per_s`。

**验证**：`desktop/.cache/_r5_monitor_logic.py` 24/24 通过（判读 6 例 + 字段齐全 + 两参数兼容）；
另在备用端口 15423 起真服务端 + 真 tkinter 控件跑通端到端（读到 664x1440 / 4.9 KB 帧、曲线有点）。

### #4 封面"丢了"：不是那首歌的问题，是**匹配算法**的问题

用户给的三条日志：

```
18:50:25  【原神二周年】惊鹊 / 抹茶茶子cha（手机 4368 字节 -> 采用[手机] 4368 字节, playing=True）
18:56:16  【原神二周年】惊鹊 / 抹茶茶子cha（手机 0 字节 -> 采用[手机] 0 字节, playing=False）
18:59:31  In The News / Elize Martens（手机 4632 字节 -> 采用[曲库] 92832 字节, playing=True）
```

**真因（三个叠在一起）**：
1. `media_library.normalize()` 的分隔符表里**没有**中文方括号 `【】` 和破折号 `——`，
   而曲库里的文件叫 `惊鹊——原神二周年 - 抹茶茶子cha.flac`、手机报的是
   `【原神二周年】惊鹊` —— 归一化后两边是 `【原神二周年】惊鹊` 与 `惊鹊——原神二周年`，
   词序**相反**，`_lookup()` 用的 `in` / 子串判定全部对不上 → 判定"曲库没有这张"。
2. 曲库里 `惊鹊` 有 **3 个版本**（三无Marblue、枍汀汀_、抹茶茶子cha），
   `in` 判定命中**第一个**遇到的 → 就算配上也可能配成别人的封面。
3. 老的 `cover_base64(..., fallback)` 会把**手机那张**原样返回，
   "曲库到底有没有"这个事实被抹掉；日志只能靠"长度变没变"猜 →
   手机给 0 字节时**恒等于**"采用[手机] 0 字节"，把"一张图都没有"显示成"采用了手机的图"。
   另外空结果曾经**永久缓存**，索引没建好时查一次就永远没封面。

**修法**：
- 分隔符补齐 `【】[]（）()「」『』《》〈〉—–―‐。．.…!?:：` 等；
- `_lookup()` 第三级改成**字符多重集相似度（Dice）+ 歌手加权打分**（483→684 条里取最高分），
  与词序无关；阈值 `LOOKUP_MIN_TITLE=0.62 / LOOKUP_MIN_SCORE=1.10`；
  索引里同时存「曲名+歌手」与「整名」两条 key，多版本按歌手分高者胜；
- 新增 `library_cover()`（**只报曲库结果**，不回退手机图）；`cover_base64()` 保持旧语义；
- 空结果缓存加 **20 秒 TTL**（`MISS_TTL_S`），命中永久缓存；
- `connection_manager` 的 `now_playing` 分支改为显式决定回退，日志改成
  `采用[曲库]/[手机]/[无]`，并在没人给图时追加 `← 曲库未匹配到，手机也没给封面`；
- 性能：`build_index()` 预存每条的字符 Counter（`_index_scan`），
  打分扫描 53ms → **18~23ms**（每首歌只算一次，之后走缓存 0ms）。

**实测（`desktop/.cache/_libcover_r5.py`，真实曲库 684 条）**：

| 手机上报 | 匹配到 | 结果 |
|---|---|---|
| `【原神二周年】惊鹊 / 抹茶茶子cha` | `惊鹊——原神二周年 - 抹茶茶子cha.flac` | ✅ 原 bug 歌 |
| `惊鹊 / 三无Marblue、hanser` | `惊鹊 - 三无Marblue、hanser.flac` | ✅ 多版本不串 |
| `惊鹊 / 枍汀汀_` | `惊鹊 - 枍汀汀_.flac` | ✅ |
| `In The News / Elize Martens` | `In The News - Elize Martens.flac` | ✅ |
| `完全不存在的歌名XYZ / 无名氏` | — | ✅ 正确拒绝（不乱配） |

另：323/323 条索引自反查指回原文件、随机 40 首取封面 40/40 有图。

### 三份副本与自测

- `live_window.py`（主/legacy/cs_apps）：`check_copies` 函数级 **逻辑差 0**；
  `_fit_window_to` 三份**源码逐字节同源**（harness M2 检查项）。
- `mirror_server.py`（主/legacy/cs_apps `server.py`）：rx 段与 `/upload` 头部读取
  **整段搬运**，`check_copies` 报「完全一致」。
- `media_library.py`：共享模块，主 → legacy 整份拷贝；`rx_monitor.py` 两份都放。
- 自测全绿：`run_all.py --strict` **PASS 96 / FAIL 0 / WARN 0**；
  `compile_all --all` **148/148**；`import_smoke` **12/12**；
  `_r5_fit_height` 10/10；`_r5_monitor_logic` 24/24；`_libcover_r5` 6/6。

### 待用户在真机上确认

1. **#1**：重启桌面程序 → 投屏（音视频/仅画面）→ 窗口应比之前**明显矮一截**
   （本机预期 ≈222x563，占屏高 77%），画面四边贴满、比例不变形。
   嫌矮/嫌高都只改一个数：`live_window.py` 的 `CANVAS_H_OF_AVAIL`（0.70）。
2. **#2**：`python desktop\rx_monitor.py` → 切「仅音频」看"仅在传音频"且音频 ≈187 KB/s；
   切「音视频」看视频速率与"当前这一帧 664x1440"。若仅音频模式下仍是红字报警，
   把窗口里「复制诊断」的文本发我。
3. **#4**：播放 `惊鹊` → 日志应变成 `采用[曲库] …`（≈73 KB），「手机屏幕」里的仅音频面板
   与控制面板都应显示封面。

---

## 2026-10-26（Round 6）：两种带画面模式窗口统一 + 静音不上传音频

用户原话（两条）：
1. "scrcpy 模式的窗口还大，原始投屏的还小。这两个都是投屏带画面的模式"
2. "当没有音频时就不要发了，没声音发啥啊"

### #1 窗口尺寸：找到"scrcpy 会自己改窗口"这个真因

**现场证据**（`desktop/.cache/live_window.log`，用户 20:54~20:56 那次实测）：

```
20:55:04  [布局] 已按 780x1688 重算窗口（离开仅音频 → 画面）      ← 原始投屏链路
20:55:32  [投屏B] 首次接管：视频尺寸=(664, 1440) 比例=0.4611 scrcpy 实得=(449, 92, 225, 488)
20:55:36  [投屏B] 画布 (535, 102, 291, 632) 与视频矩形 (535, 96, 291, 631) 之间留边 (0, -6, 0, 7)
```

→ 我们按标准尺寸把 scrcpy 摆成 **225x488**，**4 秒后它自己变成 291x631**
（= 视频 664x1440 × 0.438，也就是"屏高 90%"那一档，scrcpy 自己算的"合适尺寸"）。
跟随逻辑只看到"scrcpy 矩形变了"→ 当成**用户拖了 scrcpy** → 本窗口跟着长 **29%**。
于是 scrcpy 链路一个尺寸（291x632 画布）、原始投屏链路另一个尺寸（≈222x481 画布）。

**修法（`live_window.py`，三份副本同步）**：
- `_canonical_canvas()`：把"标准画布尺寸"抽成一个函数（可用区高 × `CANVAS_H_OF_AVAIL`，
  再按视频比例定宽，宽 <200 时按宽回算高）；
- 启动 scrcpy 时显式给 `--window-width/--window-height` = 标准画布，
  **让它一开始就是我们想要的尺寸**，不给它"自己定尺寸再顶掉我们"的机会；
- 新增 `_scrcpy_selfresized()` + 跟随循环里的一条分支：**壳是尺寸的主人**——
  scrcpy 自己改尺寸（8 秒内 + 保持视频比例 ±3% + 用户没拖过本窗口）→ 反过来按画布重摆
  scrcpy，绝不跟着它长大；用户真拖（比例被拖坏 / 超过 8s / `_user_resized`）照旧双向跟随；
  带 0.3s 节流 + 最多 20 次重摆 + 换进程自动复位（`_scrcpy_reclaim_proc`），防抖；
- `CANVAS_H_OF_AVAIL` **0.70 → 0.75**（用户："scrcpy 的还大、原始投屏的还小"→ 取中间）：
  画布 **238x516**、窗口外层 **≈599**（82% 屏高）。**嫌大/小只改这一个数**。

**实测（离屏 `desktop/.cache/_r6_sizing.py`，12/12 通过）**：

| 项 | 原始投屏链路（帧 540x1168） | scrcpy 链路（视频 664x1440） |
|---|---|---|
| 画布 | **239 x 517** | **238 x 516** |

→ 两种带画面模式**同口径**（差 ≤1px），且 `_canonical_canvas()` 与 `_fit_window_to()` 结果一致（±3px）。

### #2 没有声音时不发音频（手机端）

**真因**：`AudioPlaybackCapture` 在**没有任何声音在播**的时候照样吐 PCM（全零），
按 48kHz/2ch/16bit 就是 **192 KB/s ≈ 1.54 Mbps 常年空转上传** —— 用户看网速
自然认为"投屏在偷跑流量"（也正是他 Round1 说的"上传网速太快"的一部分）。

**修法（`phonemirrorservice.kt` 的 `audioLoop()`）**：
- 新增 `pcmPeak16()` 逐块算 16bit PCM 峰值（4 字节跨步抽样，便宜）；
- 峰值 ≤ `AUDIO_SILENCE_PEAK = 64`（≈ -54 dBFS，只吃"真静音"）→ **不发送**，
  仅面板/日志记一笔（每 200 块打一次"静音中，已跳过 N 块 / X KB");
- 静音期间每 `AUDIO_SILENCE_KEEPALIVE_MS = 1000ms` 发 **1 块保活**
  （≈3.8 KB/秒 ≈0.03 Mbps），保证 PC 的 `/audio_stream` 不断流、`/status` 认为会话还活着；
- 一出声立刻恢复逐块上传（日志"检测到声音（峰值=N）→ 恢复上传"）。
- **录制不受影响**：PC 端 `mirror_server.py` 的录音线程本来就是"按块到达时间轴补静音"
  （`silence_written`），孔洞会被它按墙钟补齐，音画时间轴照样对齐。

### 构建/自测

- APK：`assembleDebug` **BUILD SUCCESSFUL**（3m52s），12.8 MB，已 `adb install -r` 到手机（Success）。
- `check_copies`：8 对 | ❌致命 0 | ⚠️待同步 0 | ✅仅UI 4 | ✅一致 3（live_window 三份 212 函数全对齐）。
- 本轮新自测：`_r6_sizing.py` **12/12**（含"scrcpy 自己改尺寸不算用户拖的"5 个边界用例）。

### 待用户真机确认

1. 切「音视频」（scrcpy 链路）与「仅画面/原始投屏链路」→ 两种模式的窗口应当**一样大**
   （≈238x516 的画布）；不应该再出现"scrcpy 那边过 4 秒自己变大"。
2. 什么都不放音乐时 → `rx_monitor.py` 里音频速率应掉到 **≈0.03 Mbps**（保活），
   放音乐才回到 ≈1.5 Mbps；`~/PhoneHub/live_window.log` 会看到"检测到静音（峰值=…）→ 暂停上传"。
