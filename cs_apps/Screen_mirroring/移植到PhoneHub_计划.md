# 把 Screen_mirroring 的成果移植进 PhoneHub —— 实施计划

> ⚠️ **本计划已作废（2026-09-12 晚）**：用户更正了移植要求 —— **除了"手机功能嵌进手机 app 一个页面、
> 电脑程序嵌进电脑 app 一个界面"，其余一律不变，包括端口**。下面这套"换引擎、留管道"（把投屏接到
> 主工程的 58627）不符合要求，已按"原样重移"重做：手机端引擎 = `phonemirrorservice.kt`，
> PC 端程序 = `desktop/mirror_server.py` + `live_window.py`，投屏走参考工程自己的 **5423**。
> 现行架构以根目录 `AGENTS.md` 的「Screen Mirroring Module」与 `HISTORY.md` 为准，本文件仅作历史留存。

> 编写时间：2026-09-12
> 源：`cs_apps/Screen_mirroring/`（独立测试工程，功能已全部实测通过）
> 目标：并入主项目 `C:\PhoneHub\`（Android `app/` + 桌面端 `desktop/`）
> 原则：**换引擎、留管道** —— 主项目的接口/命令通道/权限骨架都已在，替换其内部实现即可。

---

## ☆ 大白话版：合并完成后，用起来是这样

**平时用**
电脑打开 PhoneHub 主程序，点左边那个"投屏"页；手机打开 PhoneHub 连上电脑（跟平时一样）。
电脑上点"开始投屏"，手机弹一次系统授权，然后电脑上那个小窗口出现手机画面。
跟现在不一样的就三件事：画面更顺了；窗口里"声音"默认是开着的（手机放的歌电脑直接能听到，
不用开浏览器）；窗口上多了个绿色的"开始录制"按钮，**默认是关的——你说录才录**。

**想录一段**
点"开始录制"（按钮变红），电脑开始存画面+声音。这时候你把手机 App 退后台、甚至锁屏，
它都不卡。再点一下停止 → 电脑上多出两个文件：一个纯音频（能直接听），一个带声音的录像，
而且声音和画面是对齐的，不会差半秒。录的中途也能改画质档，电脑这边立刻变清楚或变流畅，不用停。

**只想控制手机不想录**
鼠标在窗口上点哪，手机点哪；按住拖一下 = 手机滑动（刷视频、翻页）；
右键点两个位置 = 手机从第一个点滑到第二个点（右键点左下角，再右键点右上角，就是翻页）。
手机上会闪个绿圈显示点在哪。要是点偏了，按方向键微调一下，对齐后它就记住了。

**只想要声音 / 只要画面**
手机上选"仅音频"：电脑不出画面（省电省流量），只有声音；选"仅画面"：只有画面没声音。
随时切，不用停止重来。

**录完的在哪**
电脑上 PhoneHub 的数据文件夹里，按日期命名，双击就能播。

**我不指望的（先说清楚，免得你以为是 bug）**
- 不指望画面像打游戏一样满 60 帧——手机那头有上限，画质开越高帧率越低，这是手机的锅，不是网速和电脑的；
- 不指望手机上那个授权弹窗永远不弹——安卓的规矩，App 活着时不弹，被系统杀掉就得再点一次；
- 不指望电脑同时连多台手机/手机连多台电脑（主程序是一对一配对），你上次提的多设备我建议不做。

---


## 0. 现状对照（结论先行）

| 能力 | 测试工程（已验证） | PhoneHub 现状 | 移植动作 |
|---|---|---|---|
| 持续镜像采集 | 400~2340 宽虚拟屏、采集/发送解耦、8 深队列、每 PC 3 上传线程、keep-alive | 只有**单帧静默截图**（`performBackgroundScreenshot`，latch 等一帧即拆）；`mirror_start` 走 `_mirrorCommand` 流 | **替换实现**，保留 `MirrorCommand` 入口 |
| 帧传输端点 | `POST /upload` + `X-Capture-Ts/X-Seq/X-Ctrl` | `POST /api/phone_frame?type=mirror`（收端**只 emit Qt 信号显示**，不存不录） | 保留既有 URL/鉴权，补时间戳头；接收端加录制挂载 |
| 内部录音 | AudioPlaybackCapture 48k/16bit 立体声/60ms 块（含 48k 回退） | **无**（`allowAudioPlaybackCapture` 是给别的 app 采我们的，不是采集） | 新增；输出到 `/api/phone_audio` |
| 实时试听（PC 出声） | `AudioMonitor`：环形缓冲 + 淡入淡出 + 整数倍降采样 + sounddevice | pyaudio **44100Hz 单声道**硬编码写流 | 替换为我们的实现，采样率/声道随参数 |
| 录制与产物 | 60fps 墙钟节拍器、mp3+mp4 双份、音画锚点校正、模式切换补静音、不限时长 | **完全没有录制** | 抽成 `desktop/mirror_recorder.py` 挂到接收端 |
| 反向控制 | 无障碍 dispatchGesture（点击/滑动/两点滑动）+ 悬浮窗标记 + 偏移校准 | `screen_click{x,y,op}` 命令 + `performTap/performSwipe` **已打通** | 审查既有实现是否踩我们踩过的坑（见 §3 风险）；补两点滑动/校准 |
| 多 PC 扇出 | 已实现（每 PC 独立队列/线程/掉线剔除） | 产品是 1:1 配对（ADB/WiFi/PAW 三通道切换） | **砍掉**，不做（保留代码作参考） |
| 后台防卡顿 | PARTIAL_WAKE_LOCK + LOW_LATENCY WifiLock + 电池白名单 | 权限已齐（WAKE_LOCK/电池优化/悬浮窗），未见双锁 | 移植双锁到镜像会话 |
| 画质/音质分档 | 画质 4 档（JPEG+分辨率+帧上限）、音质 3 档，运行中即时切换 | 无 | 新增 `mirror_config` 命令 + 手机端设置 |
| 悬浮窗点击标记 | TYPE_APPLICATION_OVERLAY 绿圈 | 权限已有（SYSTEM_ALERT_WINDOW） | 移植（体验加分项，可后置） |

---

## 1. 实施阶段（每阶段可独立验收）

### P0 准备（先读再动，半天）
1. 读透既有实现，列出**将被替换**的清单：
   - 手机端：`_mirrorCommand` 的收集处（`PhoneHubService`/`MainActivity`）、现有镜像循环、`sendFrameToPc/sendAudioToPc`（`connectionmanager.kt` L4207/L4231）、`performScreenTouch`（L3880-3950）；
   - 桌面端：`receive_phone_frame`/`receive_phone_audio`/`get_frame`、`ScreenMirrorPage._toggle_phone_mirror`、`MirrorWindow/MirrorCanvas` 全部事件；
2. 备份：主项目已有 git（远端 `duyuzhendyz/PhoneHub`，master 分支）→ **先提交一次作为回滚点**，
   或至少备份将改的 4 个文件；（本文件撰写时项目尚未初始化 git，该描述已过时。）
3. 定接口契约（§2），两端照此改，避免边改边漂。

**验收**：产出《被替换清单》+ 备份完成。

### P1 手机端引擎移植（1.5~2 天）
| # | 任务 | 落点 |
|---|---|---|
| 1.1 | 新建 `app/src/main/java/com/phonehub/mirror/MirrorEngine.kt`：把 `MirrorService.kt` 的采集/压缩/队列/上传核心抽出来，去掉独立 Service/Activity 依赖，改成"给定 MediaProjection + 配置 → 启动/停止/改配置"的纯引擎 | 新文件 |
| 1.2 | 采集源复用 `ScreenCaptureService` 持有的 projection（`startProjection/getProjection`），替换测试工程的 `heldProjection` 静态持有 | `screencaptureservice.kt` |
| 1.3 | 传输改为调用既有 `sendFrameToPc()`（保留 URL/鉴权），内部加：keep-alive、`X-Capture-Ts/X-Seq/X-Ctrl`、3 线程、丢最旧队列 | `connectionmanager.kt` L4207 |
| 1.4 | 内部录音：AudioPlaybackCapture + 48k/16bit/立体声/60ms 块 + 高采样率回退，走 `/api/phone_audio?rate=&ch=&bits=` | 新 `MirrorAudio.kt` + L4231 |
| 1.5 | 命令接入：`mirror_start` 增加参数（画质/音质/模式）；新增 `mirror_config`（运行中切换，分辨率变化重建虚拟屏） | `connectionmanager.kt` L1322 |
| 1.6 | 后台防卡顿双锁（PARTIAL_WAKE_LOCK + WIFI_MODE_FULL_LOW_LATENCY），随镜像会话持有/释放 | `MirrorEngine.kt` |
| 1.7 | 反向控制：审查 `PhoneHubAccessibilityService.performTap/performSwipe`——补 `moveTo+lineTo`（零长度路径坑）、坐标用 `getRealMetrics`（虚拟屏会污染 displayMetrics）；新增两点滑动 | `phonehubaccessibilityservice.kt` |
| 1.8 | 悬浮窗点击标记 + 偏移校准（可选，建议随 P3 一起做） | 新 `TapMarker.kt` |

**验收**：主项目 APK 能对既有桌面端持续推流 ≥5 分钟；手机端遥测（采集/送达 fps）可查；切画质即时生效。

### P2 桌面端录制 + 试听 + 界面（1.5~2 天）
| # | 任务 | 落点 |
|---|---|---|
| 2.1 | 抽 `desktop/mirror_recorder.py`：把测试工程 `server.py` 的节拍器、帧队列、VideoWriter、音频段、wav/mp3 生成、ffmpeg 合并、锚点校正、缺口补静音、分段重录全部搬过来，**去掉 Flask**，改为类接口 `start()/stop()/feed_frame(bytes, ts_ms)/feed_audio(bytes, seq)/set_params()` | 新文件 |
| 2.2 | 在 `receive_phone_frame` 里挂载：先 `recorder.feed_frame()`，再照旧 `phone_frame_received.emit()`（界面显示不受影响） | `connection_manager.py` L890 |
| 2.3 | 在 `receive_phone_audio` 里挂载 `recorder.feed_audio()`；同时把播放实现换成 `AudioMonitor`（sounddevice 环形缓冲 + 淡入淡出 + 降采样），**删掉 44100 单声道硬编码** | `connection_manager.py` L906/L2305 |
| 2.4 | 录制开关：`ConnectionManager` 暴露 `start_mirror_recording()/stop_mirror_recording()` + 状态信号；录制产物落到 `~/PhoneHub/data/recordings/`（遵循项目数据目录约定） | `connection_manager.py` |
| 2.5 | 界面：`ScreenMirrorPage` 加「● 录制 / ■ 停止」按钮（默认未录制）+ 录制时长/产物提示；`MirrorWindow` 加：声音默认开启、右键两点滑动、「两点滑动」按钮、方向键校准、LANCZOS 缩放（替换 BILINEAR） | `pages/screen_mirror.py` |
| 2.6 | 统一端口/鉴权：沿用 58627 + `check_auth`，我们的新参数走既有通道，不新开端口 | `connection_manager.py` |

**验收**：桌面端点录制 → 手机推流 → 停止 → 落 mp3 + mp4（音画同步 ≤100ms）；窗口内可试听、可反向点击/滑动。

### P3 联调与回归（1 天）
按 §4 验收清单逐项跑；重点回归主项目原有功能未被破坏：文件传输、剪贴板、通知同步、屏幕截图、摄像头推流、音量控制、电脑音频推流（PC→手机）。

### P4 清理与文档（半天）
- 测试工程保留为"参考实现"（其 HISTORY.md 已是完整技术档案），不再维护；
- 更新 `AGENTS.md`（新增 mirror 模块说明、命令表、录制产物位置）；
- 在 `HISTORY.md`/主项目文档记录移植时间点与差异。

---

## 2. 接口契约（P0 定稿，两端照此实现）

```
# 手机 → PC
POST /api/phone_frame?type=mirror
  头: X-Capture-Ts(ms, 相对镜像起点) / X-Seq / X-Ctrl(0|1) / X-Quality
  体: JPEG 字节
POST /api/phone_audio?rate=48000&ch=2&bits=16
  头: X-Audio-Seq
  体: PCM 原始字节（16bit 交错）

# PC → 手机（沿用既有 poll 通道）
{"cmd":"mirror_start","quality":0..3,"audio":0..2,"mode":0..2}
{"cmd":"mirror_config","quality":..,"mode":..}      # 运行中无缝切换
{"cmd":"mirror_stop"}
{"cmd":"screen_click","x":norm,"y":norm,"op":"click|long|swipe"}
{"cmd":"screen_swipe2","x1":..,"y1":..,"x2":..,"y2":..,"ms":500}   # 两点滑动
# 录制开始/停止：桌面端进程内调用（不再走 HTTP）
```

坐标统一用**归一化 0..1**（相对镜像画面），手机端乘 `getRealMetrics()` 的真实分辨率。

---

## 3. 风险与对策

| 风险 | 说明 | 对策 |
|---|---|---|
| 音频格式不匹配 | 既有播放端 44100Hz 单声道 ↔ 我们需要 48kHz 立体声 | 两端同步改（P1.4 + P2.3），契约里带 rate/ch/bits 参数，播放端按参数开流 |
| 零长度手势路径 | 既有 `performTap` 可能只有 moveTo → EMUI 直接丢弃（返 true 不执行） | P1.7 审查并补 `lineTo`；用"绿圈落点"自检 |
| displayMetrics 污染 | 建小尺寸虚拟屏后部分 ROM 会改 app 的 displayMetrics | P1.7 强制用 `getRealMetrics` |
| targetSdk 36 vs 测试基线 29 | 前台服务类型/权限语义更严 | 主项目已具备 `FOREGROUND_SERVICE_MEDIA_PROJECTION`；复核 Android 14+ 前台服务启动窗口期 |
| 风格冲突 | 主项目 Ktor + 协程；测试工程线程 + HttpURLConnection | **先保留线程实现**（改动最小、已验证），P4 再评估是否重构为协程 |
| 既有 mirror 实现未知 | `_mirrorCommand` 的消费方行为未读 | P0 先读，决定"替换"还是"并存切换" |
| 双音频方向并行 | PC→手机 loopback 推流 与 手机→PC 录音 同时跑 | 互不冲突但占带宽；界面里加互斥提示 |
| 录制写盘 | 不限时长可能写满盘 | 落 `~/PhoneHub/data/recordings/`，加剩余空间检查与提示 |
| 多 PC 扇出 | 主项目 1:1 配对，用不上 | 砍掉；代码留参考 |
| 授权复用 | 授权只在**进程存活期间**有效（令牌不落盘）；Android 14+ 起**一个授权实例只能建一次虚拟屏**（我们切分辨率会重建虚拟屏） | 复用内存里的授权结果再取新实例（不弹窗）；进程被杀/重启后必然要重新授权一次，做到界面能显示"授权有效/失效" |

---

## 4. 验收清单（联调按此逐项过）

- [ ] 主项目 APK：手机端「开始投屏」后桌面端窗口连续出画面 ≥10 分钟不卡死；
- [ ] 帧率：400 宽档「采集 fps」与测试工程同一水平（±10%），无渐进降速；
- [ ] 画质：4 档切换清晰度差异可在全屏/产物中分辨；运行中切换即时生效；
- [ ] 音频：内部录音有声（RMS>0.01）、试听无爆音、延迟 ≤0.5s；
- [ ] 音质 3 档切换正常，高采样率不支持时自动回退 48k（有日志）；
- [ ] 录制：默认不录制；点开始/停止产物为 mp3 + mp4；`ffprobe` 双轨；音画偏差 ≤100ms；
- [ ] 模式：仅音频（不出画面）/仅画面（不出声）/音视频 运行中切换，产物时间轴对齐；
- [ ] 反控：点击/拖动/两点滑动命中率 ≥95%（绿圈落点即触点）；偏移可用方向键校准到准；
- [ ] 后台/灭屏：退后台 + 灭屏各 5 分钟，无明显卡顿（对照测试工程 ≤110ms 间隔基线）；
- [ ] 主项目回归：文件传输 / 剪贴板 / 通知 / 截图 / 摄像头 / 音量 / 电脑音频 均未被破坏。

---

## 5. 回滚方案

- 备份目录（P0.2）+ 被改文件清单；
- 每个阶段结束打一份 APK/desktop 快照（`_snapshots/P1/`），出问题直接回退整阶段；
- 新功能全部走"开关式"：`mirror_config` 未收到时行为与现状一致（默认不录制、不推音频）——保证**任何一步失败都不影响既有功能**。

---

## 6. 建议顺序与工作量

```
P0 准备(0.5d) → P1 手机端引擎(2d) → P2 桌面端录制/试听/界面(2d) → P3 联调(1d) → P4 清理(0.5d)
合计 ≈ 6 天（单人），其中 P1+P2 可并行（两端按契约契约各自开发）
```

**最重要的一条**：先做 P0 的"读透 + 备份 + 定契约"。测试工程的价值是把坑都踩完了，
照契约搬实现即可，不要在合并时重新设计。
