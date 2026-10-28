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
