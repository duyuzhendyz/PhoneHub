# tools/mirror —— 投屏（自研链路）压测工具链

2026-10-28 做「省流量档 ≥50fps / 原生档 ≥30fps」调优时写的一套工具，用来把
「感觉卡」变成可复现的数字。**改投屏参数前先跑一遍基线**，否则你不知道自己是改好了还是改坏了。

前提：手机已 `adb connect`（本套工具默认设备 `192.168.3.60:5555`，改脚本顶部常量即可），
PC 与手机同一局域网。

⚠️ 这套工具要求**手机是 debug 包**（`run-as` 改 prefs 需要 debuggable）。

---

## 一键压测

```bash
# 1) 起 PC 端测试台（只跑 5423 收帧 + 58627 供手机连；关掉电脑画面推流和音频回环，
#    否则 i5-4210U 上它们会抢 CPU，测出来的数不可信）
python rig_pc.py

# 2) 另开一个窗口，跑端到端套件（自动完成：连接 → 授权 → 起服务 → 三场景测速）
python suite.py eco          # 省流量档
python suite.py native       # 原生档
python suite.py eco video    # 只跑某个场景
```

输出示例（就是这样一组数支撑了调优结论）：

```
滚动       平均  52.4  活跃  55.4  最低  14.0  最高  63.0  540x1168
60fps视频  平均  51.0  活跃  51.2  最低  24.7  最高  62.0  540x1168
切应用      平均  22.9  活跃  19.9  最低   1.7  最高  58.0  540x1168
```

**两个口径必须分开看**（`suite.py` 同时打印）：

| 口径 | 含义 | 什么时候看它 |
|---|---|---|
| 平均 fps | 整窗口，含**静止画面** | 只看"整体有没有突变" |
| **活跃 fps** | 只统计**有帧到达**的区间 | **判断流畅度看这个** |

为什么：MediaProjection 在画面不变时**根本不产帧**（实测静止页面 live.fps ≈ 1~2）。
切到静态页面时"平均帧率"必然低，这不是掉帧。

---

## 单个工具

| 脚本 | 作用 |
|---|---|
| `rig_pc.py` | PC 端测试台（5423 + 58627）。`PHONEHUB_LIVE_WINDOW=0` 不弹窗口；省掉电脑画面推流/音频回环 |
| `set_tier.py` | 写手机档位 prefs：`eco` / `native` / `level <0-4>` / `show`。**整份重写** XML（`sed -i` 在应用私有目录会静默失败） |
| `suite.py` | 端到端压测（连接→授权→起服务→三场景） |
| `scenario.py` | 在**已在投屏**的前提下，单跑一个场景（scroll / video / switch） |
| `measure_e2e.py` | 同时量「解码帧率」和「/stream 推流帧率」，定位瓶颈在手机还是 PC |
| `bench_pc.py` | **不依赖手机**的 PC 链路基准：用真 ffmpeg 量 H.264→MJPEG 的帧率天花板 |
| `selftest_flow.py` | 用 Flask `test_client()` 打 `/upload`，验证流控/纪元/序号/IDR 逻辑（不需要手机） |
| `sim_phone.py` | **模拟手机端**：生成"每 8×8 像素一个随机色块、每帧重新随机"的最大熵画面，按手机同一套协议推给 PC，跑满 60 秒并统计端到端帧率（**不需要手机**） |
| `capture60.py` | **抓真机 60 秒真实数据**：等手机真的开始推流（画面在动 ≥10fps）→ 每秒采 `/status` → 打印逐秒表 + 汇总（解码帧率/槽位帧率/码率/分辨率/MJPEG 体积） |

## 抓真机数据（`capture60.py`，2026-10-29 实测）

```bash
python capture60.py                 # 等到画面真的在动，然后抓 60 秒
python capture60.py --seconds 120   # 抓 2 分钟
```

⚠️ 两个口径别搞混：
- **解码帧率**：`/status.pipeline.decoded_frames` 的差值 —— 手机→PC 真解出多少帧（权威）；
- **到达显示端**：`/stream` 消费者收到多少帧（受"每帧一次 socket 写"限制）。
  `capture60.py` 自带的 Python 消费者**自己只能吃到 ~22fps**（工具开销；同一时刻 curl 能到 50fps），
  所以判投递能力用 `curl -s /stream -o /dev/null -w %{size_download}` 换算（bytes ÷ 单帧体积 ÷ 秒）。

实测（荣耀 9X 原生档 884×1920、手机放视频中，各 60 秒）：

| 场景 | 解码帧率（中位） | MJPEG 单帧 | 60 秒总帧数 | 投递（curl 换算） |
|---|---|---|---|---|
| 全分辨率输出 | 37.1 fps | 189 KB | 2475 | ~23 fps |
| 按窗口画布 420×517 缩到 238×516 | **60.0 fps** | **27.5 KB** | 3226 | **~50 fps** |

结论：手机侧的原始投屏缩放后能到 **60fps**，瓶颈一直是 PC 端这一段的重编码与投递。
窗口没开时没有 `live_target`，解码端按全分辨率跑；窗口一开就自动缩到窗口尺寸。

---

## 最大熵压力测试（`sim_phone.py`，2026-10-28）

真实投屏画面有大量相似区域，H.264 帧间预测能压得很小；**整屏随机色块**是链路的最坏情况。
它自己也相当于"一台假手机"：按档位的分辨率/码率编码 H.264，再用和手机**完全相同**的协议
（`POST /upload` + `X-H264/X-Key/X-Frame-WH/X-Seq/X-Gen/X-Ts-Us`，多帧合并成批次）推给 PC。

```bash
python rig_pc.py                          # 先起 PC 测试台（另一个窗口）
python sim_phone.py --tier eco            # 540x1168 @3M，跑 60 秒
python sim_phone.py --tier hd             # 888x1920 @8M
python sim_phone.py --tier native         # 1080x2336 @8M
python sim_phone.py --list-tiers
python sim_phone.py --dry --tier eco      # 不连服务端，只验生成/编码/节拍
```

两阶段实现（**别改成边编边发**）：本机 i5-4210U 用 libx264 软件编码 1080×2336 跑不到 60fps，
边编边发的瓶颈会落在模拟器身上，测出来的帧率毫无意义。所以先编码 `--prep-frames` 帧到
`.tmp/sim/*.h264`（只做一次，会缓存），再按 60fps 精确回放 —— 每帧本来就是随机噪声，
循环回放在负载上与"每帧都不一样"等价。

**实测基线**（2026-10-28，i5-4210U / 本机 loopback / 每档 60 秒）：

| 档位 | 分辨率 @码率 | 模拟器发送 | 服务端 H.264 解码 | **`/stream` 端到端** | MJPEG 单帧 |
|---|---|---|---|---|---|
| eco | 540×1168 @3M | 59.4 fps / 3.9 Mbps | 60 fps | **52.2 fps**（最低 44） | 40 KB |
| hd | 888×1920 @8M | 52.4 fps / 8.8 Mbps | 51 fps | **25.9 fps** | 110 KB |
| native | 1080×2336 @8M | 49.7 fps / 7.1 Mbps | 46 fps | **27.6 fps** | 182 KB |

读数要点：
- **eco 档在最大熵画面下仍有 52fps**，达到「省流量档 ≥50fps」的目标；
- hd/native 的上限**不在网络也不在 H.264 解码**，而是 PC 端「解码→MJPEG 重编码」这一段
  （`-q:v 2` 下 1080p 噪声帧 182KB/帧，光写 `/stream` 就 5.2MB/s）。这是**自研回退链**的上限；
  日常投屏走的是 scrcpy（硬件/GPU 直接渲染，不经 MJPEG），不受这条限制。
- ⛔ 不要为了这个数字去调 `-q:v`：`PITFALLS` 里写过，qscale 一调大就"糊成屎"（用户实测投诉）。

## 「先缩到显示尺寸再编 MJPEG」优化（2026-10-28，已落地）

上面那组数暴露的瓶颈是：解码端 ffmpeg **一次完成「H.264 解码 + MJPEG 编码」**，
代价与**输出像素量**成正比；而「手机屏幕」窗口平时只有 ~420×517，
按 888×1920 全分辨率重编码等于白烧 4~8 倍算力 —— 画面最后还是要缩到窗口那么大。

做法：窗口用 `POST /live_target?w=&h=` 上报自己的画布尺寸，服务端在解码时先
`-vf scale=...:flags=bilinear` 缩到该尺寸再编 MJPEG（**只缩不放**，且只在
**像素收益 ≥6 倍**时才缩，见下）。

| 档位 | 优化前 `/stream` | 优化后 `/stream` | MJPEG 单帧 | 解码输出 |
|---|---|---|---|---|
| eco 540×1168 | 52.2 fps | **52.5 fps**（不缩，本来就接近画布） | 42 KB | 540×1168 |
| hd 888×1920 | 25.9 fps | **54.0 fps** | 65 KB | 231×500 |
| native 1080×2336 | 27.6 fps | **54.0 fps** | 73 KB | 239×517 |

压测时可以模拟窗口尺寸：

```bash
python sim_phone.py --tier hd --live-target 420x517
```

⚠️ 两个反直觉的实测结论（别再走回头路）：
1. **缩放算法不是越"平滑"越好**：噪声内容下 `area`/`bicubic` 的 JPEG 比 `bilinear` 更大
   （area 111fps 但 66KB/帧 vs bilinear 86fps / 62KB），因为 `/stream` 是**每帧一次 socket 写**，
   字节数比编码速度更关键。
2. **缩得太少反而更慢**：缩小会引入混叠 → 高频更多 → 噪声 JPEG 变大
   （540×1168 缩到 238×516：45KB → 58~62KB，端到端 52 → 47fps）。
   所以设了「像素收益 ≥6 倍才缩」的门槛：eco(5.1×) 不缩、hd(7.8×)/native(11.6×) 缩。

---

## 已知坑（都踩过）

1. **`uiautomator dump` 在这台机器上经常拿不到 idle**（界面动画常驻），
   dump 出来的还是**旧文件**。所以 `suite.py` 不用它判断界面，改用：
   - 连接按钮 → 盲点坐标 `(540,1269)`（全新启动会落在「连接」页）
   - 授权框 → `dumpsys activity activities | grep MediaProjectionPermissionActivity`
     判断是否在前台，再点「允许」`(774,2184)`
2. **华为 ROM 会拦 manifest 广播**：连应用自带的 `BootReceiver` 都收不到 `am broadcast`，
   所以 `DebugTriggerReceiver` 在这台机器上无法用来免 UI 启动投屏。
3. **ffmpeg 写工作区外会被沙箱拒**（`Permission denied`）：`bench_pc.py` 已把临时目录
   指到 `F:\PhoneHub\.tmp\bench`。
4. **改完 Kotlin 常量后先确认真机真的跑新代码**：Gradle 增量缓存出现过
   对内容变更报 `UP-TO-DATE` 的情况，用 `--rerun-tasks` 强制重编，
   再核对真机日志里的参数（如 `H.264 硬编码启动 540x1168 @60fps 3000kbps`）。
5. **`rig_pc.py` 绕过 `start_server_thread()` 直接起 waitress** → 必须自己调
   `MS._raise_timer_resolution()`（已加）。漏调时 Windows 15.6ms 粗定时器会把
   `/stream` 的 `time.sleep(1/60)` 量化成 ~31ms，**帧率被钉在 39fps 左右**，
   看上去像"链路很卡"，其实是测试台自己造成的（同一坑在 `live_window` 里也踩过）。
