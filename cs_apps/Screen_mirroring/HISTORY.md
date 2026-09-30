# PhoneHub · 投屏测试项目 完整历史（Screen Mirroring Test）

> 目录：`c:\PhoneHub\cs_apps\Screen_mirroring\`
> 创建于：2026-09-10
> 目的：独立做一个**手机投屏 → 电脑录屏**的最小闭环测试，验证投屏链路是否可用，同时反推主项目（PhoneHub）投屏问题。

---

# ★ 总览摘要（2026-09-11 深夜，浓缩两天全部历史；细节见下方二十二节）

## 当前形态（最终架构）

**手机端（`MirrorService.kt` ≈1400 行，Kotlin）**
- 采集：MediaProjection + **400~2340 宽可调虚拟屏**（画质 4 档：JPEG 25/40/60/80 +
  对应分辨率 + 单帧上限 40KB/160KB/500KB/1.5MB），ImageReader 回调只做转换+压缩+入队；
- 发送：**多 PC 扇出**——每台电脑独立帧队列（8 深丢最旧）+ 3 条上传线程 + 独立音频
  线程；keep-alive 直传 JPEG/PCM；单台掉线自动剔除，全灭才停；
- 内部录音：AudioPlaybackCapture（48k/96k/192k 三档，16bit 立体声，60/40/30ms 块），
  AudioRecord 缓冲 8 块防丢样本，高采样率不可用自动回退 48k；
- 三模式（音视频/仅音频/仅画面）+ 画质档位，**投屏运行中即时切换**（分辨率变化重建
  虚拟屏，PC 端检测到新尺寸自动分段重录）；
- 后台防卡顿：PARTIAL_WAKE_LOCK + LOW_LATENCY WifiLock + 忽略电池优化；
- 反向控制：接收 PC 命令（搭上传/音频响应捎带）→ 无障碍 dispatchGesture 注入
  点击/滑动 + TYPE_APPLICATION_OVERLAY 悬浮圈标记点击位置。

**PC 端（`pc/server.py` ≈1500 行 Flask + `pc/live_window.py` 置顶窗口）**
- 录制：60fps 节拍器（墙钟锚定、只补不跳），**不限时长**，音频边收边写临时 PCM；
- 产物两份：独立 mp3 + 音轨合并进 mp4（含**音画锚点校正** + **模式切换缺口补静音**）；
- 实时画面：`/stream` MJPEG 直转 + `/live` 网页；实时试听：`/audio_stream` 原始 PCM；
- 两个试听前端同款防爆音设计（字节 4 对齐/180ms 预填充/淡入淡出/0.8s 重对齐）：
  浏览器 Web Audio（强制 48k）+ 本地窗口 sounddevice 声卡直出（老电脑推荐）；
- 本地窗口：置顶、可拖、全屏(F)、声音开关、**鼠标反向控制**（点击/拖动/两点滑动）、
  方向键校准注入偏移（存 `calib.json`）。

## 功能里程碑（对应下方节号）
| 节 | 内容 |
|----|------|
| 三~六 | 60fps 节拍器、停止失灵、快放、卡顿四轮攻坚（解耦+小尺寸虚拟屏是最大杠杆） |
| 七~九 | 初始化卡死（configChanges）、adb 自动化测试、全屏回退删除 |
| 十~十一 | 置顶直播窗口、直播流畅度原理、/stream 节流 60 |
| 十二 | 逆向华为录屏器：内部录音 = AudioPlaybackCapture 从 AudioFlinger 分路 |
| 十三~十四 | 内部录音落地 + Poweramp 对照实验（静音段精确全零=数位直采铁证） |
| 十五~十六 | 不限时 + 音频存两份（mp3/mp4）+ /audio_stream + 节拍器死锁修复 |
| 十七 | 音画同步：锚点错位+时钟不同 → 同钟+av_off 校正；试听队列 300→8 |
| 十八 | 试听防爆音四件套 + 60ms 块 + 延迟压到 ~0.3s；假缺口教训（real_dur） |
| 二十 | 后台防卡顿三件套（双锁+电池优化），实测退后台/灭屏 MAX 间隔 ≤110ms |
| 二十一 | 接手 Devin 半成品：画质/音质分档收尾；本地窗口试听（见十八节） |
| 二十一~二十二补 | 预览 LANCZOS、反向控制（点击/拖动/两点滑动/偏移校准）、三模式、音质 3 档、多 PC 扇出、相对路径化 |

## 关键原理速查
1. **内部录音**=AudioPlaybackCapture 从混音链路分路（静音段精确全零=数位直采证据）；
2. **快放判定**：视频时长 < 真实录制时长 ⇔ 快放；
3. **节拍器三原则**：墙钟锚定、只补不跳、帧消费判据用"已到达(now)"；
4. **两流拼接**：必须同钟（monotonic）+ 显式锚点对齐，ffmpeg 默认对 0 会固化偏移；
5. **防爆音四件套**：字节 4 对齐、小队列丢最旧、绝不中途补静音、断流淡入淡出；
6. **反向控制**：App 注入触摸唯一合法途径是无障碍 dispatchGesture——
   **路径必须 moveTo+lineTo（零长度路径 EMUI 直接丢弃）**、坐标用
   `getRealMetrics`（resources.displayMetrics 会被虚拟屏污染）；
7. **直播流畅度=手机采集率**（内容渲染率+手机管线），输出 60fps 只是时间轴密度。

## 当前状态与已知事项
- 全部功能可用且经 adb 实测；测试由用户亲自进行（**不要替他跑手机端**）。
- 已知限制：MediaProjection 授权无法跨进程持久化（进程死必重新授权）；
  高画质档+多 PC 推流帧率下降（带宽/编码）；ALLOW_CAPTURE_BY_NONE 的 app 录不到声。
- 未来路线（未实施）：手机端 MediaCodec 硬编码 H264 替代 JPEG——60fps+高画质+低带宽
  的正解，但推流协议与 PC 解码需整体重做。
- 文档：本文（详细流水账 22 节）+ `对话历史总结_0910-0911.md`（结构化总结）+
  `bf_ok/android/内部录音原理.md`（逆向报告）。

---

## 一、项目目标（用户原始需求）

1. 新建 `cs_apps/Screen_mirroring`，其下 `pc`（电脑端）和 `android`（手机端）各一套**投屏测试代码**。
2. 手机端很简洁：进入 → 申请无障碍权限 → 连接电脑（**仅测 WiFi，端口 5423**）→ 尝试开启投屏。
3. 电脑端：把这段手机投来的画面**录屏 10 秒**，作为一个测试周期。
4. 用户观看录制的视频，反馈问题，再针对性修复。
5. 先写手机+电脑测试软件，并打包手机测试软件。

---

## 二、运行环境与依赖（已确认）

| 项 | 值 |
|----|----|
| PC 后端 Python | `F:\Program Files\python38\python.exe`（3.8.10） |
| Python 依赖 | `PIL`、`cv2`(opencv)、`flask`、`numpy` 均已装 |
| JDK | `c:\PhoneHub\jdk17`（OpenJDK 17.0.2） |
| Android SDK | `c:\PhoneHub\android-sdk` |
| Gradle | `c:\PhoneHub\gradle-dist\gradle-8.9` |
| 反编译工具 | `c:\PhoneHub\jadx-1.5.0`（jadx.bat） |
| 手机 | 192.168.3.60（ADB 无线 5555 曾拒绝连接，改为手动安装 APK） |
| 电脑局域网 IP | 192.168.3.9 |

**PC 端启动命令（PowerShell）：**
```powershell
& "F:\Program Files\python38\python.exe" "c:\PhoneHub\cs_apps\Screen_mirroring\pc\server.py"
```
监听 `0.0.0.0:5423`，录制输出到 `pc/output/mirror_日期_时间.mp4`。

**手机版 APK 打包命令：**
```powershell
$env:JAVA_HOME="c:\PhoneHub\jdk17"; $env:ANDROID_HOME="c:\PhoneHub\android-sdk"; $env:PATH="$env:JAVA_HOME\bin;$env:PATH"
& "c:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" assembleDebug --no-daemon --console=plain --project-dir "c:\PhoneHub\cs_apps\Screen_mirroring\android"
```
产物：`android\app\build\outputs\apk\debug\app-debug.apk`（约 5.5MB）

---

## 三、目录结构

```
Screen_mirroring/
├─ pc/
│  ├─ server.py                 # PC 录屏服务端（Flask, 5423）
│  └─ output/                   # 录制 mp4 输出目录（当前为空，尚未收到帧）
├─ android/                     # 完整 Android Gradle 工程（独立，namespace com.ph.mirror）
│  ├─ build.gradle.kts          # 根构建脚本（AGP 8.5.2 + Kotlin 1.9.23）
│  ├─ settings.gradle.kts       # 工程名 MirrorTest, include :app
│  ├─ gradle.properties         # 内存 2G, useAndroidX=true
│  └─ app/
│     ├─ build.gradle.kts       # compileSdk 34, minSdk 26, targetSdk 34, 包名 com.ph.mirror
│     ├─ src/main/AndroidManifest.xml
│     └─ src/main/
│        ├─ java/com/ph/mirror/
│        │  ├─ MainActivity.kt          # 界面 + 无障碍/授权/启停逻辑
│        │  ├─ MirrorService.kt         # 投屏前台服务（推帧到 PC）
│        │  └─ MirrorAccessibilityService.kt  # 无障碍服务（仅声明用）
│        ├─ res/layout/activity_main.xml
│        ├─ res/values/{strings,themes,colors}.xml
│        └─ res/xml/accessibility_service_config.xml
└─ 屏幕录制 [13.1.0.140].apk     # 用户提供的手机自带录屏软件（已反编译参考，未沿用其实现）
```

---

## 四、PC 端 server.py 实现

- 端口 5423，`threaded=True`。
- 端接口：
  - `POST /start`：手机主动触发录制开始
  - `POST /upload`：接收 JPEG 帧，追加到当前录制队列；首个设备请求时自动开始录制
  - `GET /status`：返回录制状态、帧数、最近文件
  - `GET /`：状态页
- 录制逻辑：第一帧 bmp 尺寸初始化 `cv2.VideoWriter`（`mp4v`，30fps），`_frame_queue` 按帧追加，`_start_time` 计时，满 10 秒自动 `_finish_recording()`。
- 输出：`pc/output/mirror_YYYYMMDD_HHMMSS.mp4`。
- **Bug 历史**：`index()` 页用 f-string 内嵌 JS `${...}`/`{{ }}`，花括号冲突导致 `SyntaxError: unexpected EOF`。已改为普通三引号字符串 + `.format()` 拼接 banner，JS 全部转 `function(){...}` 拼接，不再用模板字符串。

---

## 五、手机端实现（com.ph.mirror）

### MainActivity.kt
- 界面：无畏障开通提醒、电脑 IP/端口输入、①开无障碍 ②连接电脑 ③开始投屏录制 ④停止投屏、状态文字、帧率显示。
- 无障碍：`Settings.ACTION_ACCESSIBILITY_SETTINGS` 跳转，返回后 `isServiceEnabled()` 检测是否已开。
- 连接电脑：`tryConnect()` 线程内 `GET /status`，成功才允许开始投屏。
- 投屏授权：`startMirror()` → 若 `MirrorService.hasProjection()`（已常驻授权）直接 `startMirrorService()` 不弹窗；否则 `createScreenCaptureIntent()` 弹授权。授权成功在 `onActivityResult(REQ_MEDIA_PROJECTION)` → `startMirrorService()`。
- `startMirrorService()`：`startForegroundService(ACTION_START_MIRROR)` 传 IP/端口。
- `stopMirror()`：`startForegroundService(ACTION_STOP_MIRROR)`。

### MirrorService.kt（前台服务）
- `onCreate`：建通知渠道，`startForeground`。
- `onStartCommand`：`ACTION_START_MIRROR`→`startMirror()`；`ACTION_STOP_MIRROR`→`stopMirror()`。
- **MediaProjection 复用**：`companion` 的 `heldProjection` 进程级常驻。首次用授权结果 `getMediaProjection()` 并持有；停止投屏时不 `stop()`，只释放 VirtualDisplay，下次免授权。`hasProjection()` 供 Activity 判断。
- 推帧：`calculate` 宽度上限 `MAX_WIDTH=800`、`JPEG_QUALITY=50`、单帧上限 `MAX_FRAME_SIZE=200KB`（超了缩放 0.7 重压 40）。
- 帧率：`TARGET_FPS=30`。`while(isRunning)` 内 `imageReader.acquireNextImage()` → `imageToBitmap` → JPEG 压缩 → `POST /upload`。每秒广播一次真实 fps。
- 错误上报：整个 `runMirrorLoop` 外层 try-catch，异常经 `ACTION_RESULT` 广播红字显示到界面，不再静默。

### MirrorAccessibilityService.kt
- 纯声明用无障碍服务；`isServiceEnabled()` 检查 `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 是否含本服务 id。

### AndroidManifest.xml
- 权限：INTERNET、ACCESS_NETWORK_STATE、FOREGROUND_SERVICE、FOREGROUND_SERVICE_MEDIA_PROJECTION。
- `usesCleartextTraffic=true`（允许 http WiFi 明文）。
- 组件：MainActivity（LAUNCHER）、MirrorService（`foregroundServiceType="mediaProjection"`）、MirrorAccessibilityService（BIND_ACCESSIBILITY_SERVICE + meta-data→accessibility_service_config.xml）。

---

## 六、APP 图标踩坑（已解决）

- 最初用 adaptive-icon（`mipmap-anydpi-v26`）造成：资源找不到、`'#FF1976D2'` 不可作为 drawable、`mipmap-anydpi` 非法限定符等一串 AAPT 错误。
- 最终方案：`drawable/ic_launcher_foreground.xml`（vector 三角）+ `drawable/ic_launcher_background.xml`（shape）+ `drawable/ic_launcher.xml`（layer-list 合并），Manifest `android:icon="@drawable/ic_launcher"`。已正常打包。

---

## 七、Gradle 构建环境问题（已解决）

- 默认 `run_gradlew.bat` 给 Gradle daemon 2GB，物理内存紧张（总 ~7.9GB，可用波动）时反复 `OOM / mmap 失败(1455)`。
- 关键：**必须关掉非必要进程腾出内存**（此前多次 -Xmx384m 反而 `Metaspace OOM`）。定为 `gradle.properties` 内 `-Xmx2048m -XX:MaxMetaspaceSize=512m` + 手动确保空闲 >3GB 再构建，可正常通过。
- 需 `android.useAndroidX=true`，否则 `checkDebugAarMetadata` 报需要 AndroidX。
- `strings.xml` 误放 `<accessibility-service>` 标签 → `Can't determine type for tag`，已剔除，配置放 `res/xml/accessibility_service_config.xml`。

---

## 八、已修复的手机端 Bug（按出现顺序）

1. **启动闪退【致命】**：`updateButtons()` 在 `onCreate` 中调用了**主线程网络** `pingServer()` → Android 9+ `NetworkOnMainThreadException`。修复：`updateButtons()` 去掉 `pingServer()`。
2. **授权后没推帧【致命】**：`onActivityResult` 只 `setPendingResult`，未启动 `MirrorService`。修复：成功分支启动前台服务。
3. **永远"请先授权"【致命】**：`startMirror()` 用 `resultCode<0` 判断，而授权成功的 `resultCode=RESULT_OK=-1`，恒 <0。修复：改为判断 `resultData != null`。
4. **推帧线程静默死亡**：整个循环无 try-catch，遇异常线程直接消失、服务还活着 → "只有通知，没推帧"。修复：外层 try-catch 把具体异常广播到界面显示。
5. **recycled bitmap 崩溃**：降质分支在 `bmp.recycle()` 之后又用 bmp 缩放 → `RuntimeException: trying to use recycled bitmap`。修复：缩放移到 `recycle()` 之前。
6. **停止投屏无效**：`isRunning=false` 但推帧线程未真正退出。修复：`stopMirror()` 关闭 ImageReader + `join()` 等待线程结束。
7. **每次都要重新授权【体验】**：MediaProjection 未常驻。修复：`heldProjection` 进程级复用，停止不销毁。
8. **主线程网络导致连接按钮逻辑**：`pingServer()` 移入子线程（原始 tryConnect 已线程化）。

编译告警（无害，未处理）：`stopForeground(Boolean)` deprecated、`stride` 未使用。

---

## 九、当前状态（2026-09-10）

- PC 端 server.py 实现完成并有 HTTP 200，`/status` 返回 `frames:0, active_client:null` —— **尚未收到任何手机推帧**。
- `pc/output/` 为空，尚无录制视频产物。
- 手机端已完成多轮打包修复，最后修复"停止投屏无效"。
- **用户手动安装 APK**（因 ADB 无线 5555 拒绝连接，无法自动安装）。
- `heldProjection` 复用依赖 App 进程存活；系统回收进程后需重新授权一次（已知限制）。

### 测试流程（给用户）
1. PC：`python server.py`（如已关需重启）。
2. 手机装最新 APK。
3. 打开 App → ①开无障碍 → ②连接电脑(192.168.3.9:5423) → ③开始投屏 → 授权（仅首次）→ 顶部应显绿色"已发 N 帧"。
4. 电脑 `pc/output/` 会生成录 10 秒的 mp4。

### 待办 / 待验证
- [ ] 确认手机确实把帧推到 PC（`/status` frames>0、output 出现 mp4）。
- [ ] 用户观看视频反馈：清晰度 / 帧率 / 延迟 / 是否出现花屏、黑屏、卡顿、掉帧。
- [ ] 若画面不佳：按用户偏好倾向"延迟不重要、尽力压缩"调 `MAX_WIDTH` / `JPEG_QUALITY`。
- [ ] 若反混淆录屏软件得到参考实现（MediaCodec H.264），需要时再决定是否切换编码方式。
- [ ] ADB 无线不可用，后续如需自动化安装需用户开 USB/无线调试配合。

---

## 十、技术要点/经验（沉淀）

- MediaProjection 授权 token：成功时 `resultCode == RESULT_OK(-1)`，用 `resultData`（grant Intent）判断授权与否最可靠。
- MediaProjection 授权结果应尽量**进程级常驻**，停止投屏别 `stop()` ，否则每次都要重新授权。
- ImageReader 读 RGBA_8888 时注意 `rowStride`（本设备无 padding，直接 copyPixelsFromBuffer 可用，但留了 `stride` 告警）。
- JADX 反编译第三方加固/混淆 APK 参考价值有限（类名压缩为 a/b），实现思路以自研为准。
- Gradle 在低内存机打包：关进程腾内存 > 盲目调低 JVM。错误 `mmap 1455 / Metaspace OOM` 都是内存不足表现。

---

## 十一、代码审查与修复（2026-09-10 晚，编译通过）

对 `pc/server.py`、三个 kt 文件、Manifest 做了一轮全量修复，`assembleDebug` 已 BUILD SUCCESSFUL（APK 20:15 重新出包）。

### PC 端 server.py

| # | 问题 | 修复 |
|---|------|------|
| 1 | **死锁**：`upload_frame` 已 `with _lock`，内部又调 `_start_recording` 二次加锁，而 `threading.Lock` 不可重入 → 第一帧就把整个服务卡死 | 改 `threading.RLock()`，并把内部函数拆成 `_start_recording_locked` / `_finish_recording_locked`（约定调用方持锁），对外另包一层加锁入口 |
| 2 | 文件名永远 `unknown.mp4`：`_finish_recording` 先把 `_video_writer=None` 再读它的 `.fileName` | 单独用 `_out_path` 保存路径，release **之前**取 basename |
| 3 | 录制不收尾：只有收到下一帧且超时才结束，手机停推帧后 mp4 缺 moov atom 打不开 | 新增看门狗线程 `_watchdog()`，0.5s 轮询强制收尾 |
| 4 | 首页下载链接 404 | 新增 `/output/<path:filename>` 路由（`send_from_directory`） |
| 5 | 帧尺寸变化会让 `VideoWriter.write` 静默失败 | 记录 `_out_size`，后续帧统一 `cv2.resize` 回录制尺寸 |
| 6 | 死代码 `_frame_queue`、录制结束后 elapsed 虚高 | 清理；`/status` 空闲时 frames/elapsed 归零 |

### 手机端

| # | 问题 | 修复 |
|---|------|------|
| 7 | **Android 14 服务起不来**：Manifest 声明了 `foregroundServiceType`，但用老的两参 `startForeground` → `MissingForegroundServiceTypeException` | 改用 `ServiceCompat.startForeground(..., ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` |
| 8 | **上传失败完全静默**，`frameCount++` 照加 → 界面"已发 N 帧"是假象 | `uploadFrame()` 返回 `String?`（null=成功），统计 `okCount/failCount/consecFail`，首个错误和每 30 次失败广播到界面；连续失败 60 帧自动停止 |
| 9 | `imageToBitmap` 忽略 rowStride/pixelStride → 斜条花屏 | 按 `rowStride/pixelStride` 建带 padding 的位图再裁剪，带兜底分支 |
| 10 | VirtualDisplay 按 800 宽建虚拟屏 → 应用重新布局/黑屏 | 虚拟屏改用真机分辨率，只在 JPEG 压缩前缩放 |
| 11 | `acquireNextImage()` 无限阻塞，停止只能靠 close 抛异常 | 改 `acquireLatestImage()`（非阻塞）+ 4ms 轮询，`interrupt` 可立即退出 |
| 12 | 推帧线程里调 `stopMirror()` 会 `join` 自己，白等 1.5s | 拆成 `finishLoop()`（线程自收尾）与 `stopMirror()`（外部调用，只 join 非当前线程） |
| 13 | 无障碍权限是投屏的硬门槛，ROM 上开不了就彻底用不了 | 改为可选提示，按钮不再受其限制 |
| 14 | 缺 `POST_NOTIFICATIONS`（Android 13+ 通知不显示） | Manifest 补权限 + Activity 动态申请 |
| 15 | 死代码 `isProjectionReady`、`fpsReceiver`；连接失败只显示"连接失败" | 清理；`probeServer()` 返回真实错误原因 |

新增：MediaProjection.Callback 监听 `onStop()`，用户在系统侧撤销授权时能立刻感知并清空 `heldProjection`。

### 与主项目的对照结论

主项目（PhoneHub）**不存在**这批问题，测试工程属于倒退：

- `connectionmanager.kt:3624`、`mainactivity.kt:4326` 已经用 `acquireLatestImage()`；
- 两处的 `rowStride/pixelStride` 都已按 `w + rowPadding/pixelStride` 建 padding 位图处理；
- `screencaptureservice.kt:84` 已经在用三参 `startForeground(id, notification, serviceType)`；
- PC 端 `connection_manager.py` / `web_pcscreen.py` 的锁没有同锁嵌套，不存在死锁。

### 下一步

1. 重启 PC 端 `server.py`（旧进程有死锁代码，必须换）。
2. 装新 APK，重新走测试流程。
3. 看界面上的 **"失败 N 帧"** —— 只要它是 0 且 `pc/output/` 出 mp4，链路就通了。

---

## 十二、帧率与录制时长改版（2026-09-10 深夜）

### 用户反馈

> 帧率不稳定，导致看起来视频闪现等情况频发。改成接收一段视频直到我点"停止投屏"；
> 帧率由系统自动决定，不要自定义了 —— 我发现画面不动时上传帧也不动，导致一堆问题。

### 根因

MediaProjection **只在画面变化时才产帧**。画面静止 → 没有新帧 → 而录制端原来按固定
30fps 的 VideoWriter 逐帧写，时间轴上就出现空洞，播放时表现为闪烁、卡顿、忽快忽慢。
手机上再加一层 `TARGET_FPS=30` 的人为限帧，只会让节奏更乱。

### 新方案：录制端"节拍器"

| 角色 | 改动 |
|---|---|
| 手机端 | 去掉 `TARGET_FPS` 人为限帧。改用 `setOnImageAvailableListener` **事件驱动**（独立 `HandlerThread`），系统产多少帧就发多少帧，帧率完全交给系统 |
| PC 端 | 新增 `_pacer()` 节拍器线程：按固定间隔把"当前最新一帧"写进视频，**没有新帧就重复上一帧** → 时间轴被填满，播放连续 |
| 帧率来源 | 开场热身（攒 8 帧 / 最长 2s）期间实测到达间隔，算出真实输入帧率，夹在 `8~30fps` 后作为输出帧率。**不再写死 30** |
| 热身期帧 | 缓存进 `_pending` 队列，writer 建好后由节拍器按节拍依次吐出，开场内容不丢 |

### 录制时长

- 移除 10 秒上限，改为**录到手机 `POST /stop` 为止**；
- 手机端 `stopMirror()` 现在会先 `POST /stop` 通知 PC 收尾；
- `IDLE_STOP_SEC` 从 5s 提到 **60s** —— 这条特别重要：画面静止本来就不产帧，
  阈值设小了会在用户发呆时直接把录制掐断；
- 保留 `MAX_RECORD_SEC = 1800`（30 分钟）防止跑飞。

### 验证（`pc/_smoke_test.py` 已重写）

模拟 12fps 推 6 秒 → 静止 2 秒不推 → 再推 1 秒 → `POST /stop`：

```
收到 55 帧 → 写入 63 帧（多的 8 帧为静止期补帧）
输出fps=8  实测fps=7.5  时长 8.9s
产出 mirror_20260910_205539.mp4 (159675 bytes)
下载路由 → HTTP 200
全部通过：无死锁 / 录到 /stop 才结束 / 帧率自动测定 / 静止段已填满
```

**写入帧数 > 收到帧数**，就是静止段被补满的直接证据。

### 注意

`/status` 字段有变化：`frames` 拆成了 `received`（收到）和 `written`（写入视频），
新增 `out_fps`（输出帧率）和 `measured_fps`（实测输入帧率）。

---

## 十三、输出帧率定死 60fps（2026-09-10 夜）

### 用户反馈

> 录出来的视频帧率太低了，60。

### 改动

上一版是"实测输入帧率 → 夹在 8~30fps 输出"，问题有两个：

1. 上限只有 30，手机真能产 60fps 时也被压到 30；
2. 实测值受开场采样噪声影响，可能偏低（实测 7.5fps 就输出 7.5fps，画面明显一格一格跳）。

现在改为：

| 项 | 值 |
|---|---|
| 输出帧率 | **固定 60fps**（`OUTPUT_FPS = 60`），不再自适应 |
| 与输入的关系 | 完全解耦。手机产多少帧都行，节拍器按 1/60s 铺满时间轴，没有新帧就重复上一帧 |
| `measured_fps` | 降级为**纯诊断**字段，只显示在 `/status` 上，不再影响输出 |
| 热身期 | **取消**。第一帧到达就建 VideoWriter，开头不再丢内容 |

### 还要知道的一点

**输出 60fps ≠ 画面每秒变化 60 次。** 手机侧 MediaProjection 只在画面变化时产帧，
所以静止画面会被 60fps 的重复帧填满 —— 时间轴是均匀的、播放不闪，但内容更新率
仍等于手机实际产帧率（`measured_fps`）。

想让内容更新率也上去，得让手机更勤地推帧，那是另一件事；
现在这版的定位就是"播放平滑、点停止才结束"。

### 验证

`_smoke_test.py` 改为连 **5424**（避免打扰正在跑的 5423 实例），
可用 `PHONEHUB_MIRROR_PORT` 覆盖。结果：

```
收到 58 帧 → 写入 539 帧（多出的 481 帧为静止期补帧）
输出fps=60  实测fps=9.8  时长 9.0s
产出 mirror_20260910_210911.mp4 (315460 bytes)
填充率 100%（写入 539 / 期望约 540 = 时长×60）
全部通过：无死锁 / 录到 /stop 才结束 / 固定 60fps / 静止段已铺满
```

### 运维备注

- `server.py` 支持 `PHONEHUB_MIRROR_PORT` 环境变量覆盖端口，方便本机起第二个实例做测试。
- **从工具里 kill 后台任务时，bash 外壳被杀了但 python 子进程会变成孤儿继续占端口**，
  要用 `taskkill /F /PID <pid>`（pid 从 `netstat -ano | grep :5423` 取）才能真正清掉。

---

## 十四、"点停止没反应"的根治（2026-09-10 夜）

### 用户反馈

> 手机版点击停止又停止不了了。

"又" —— 这是第二次。上次（第八节第 6 条）只修了"推帧线程没退出"，
没查根因。这次把整条停止链路翻了一遍，找到三个独立的问题：

### 问题 1【主因】用 startForegroundService 发"停止"指令，触发前台服务契约违约

`MainActivity.stopMirror()` 原来用 `startForegroundService(stopIntent)` 发停止指令。
但 `startForegroundService()` 的语义是"我要起一个前台服务"，系统会记录
`fgRequired = true` 并要求服务在 ~5 秒内调用 `startForeground()`。

而停止分支走的是 `stopForeground(true) + stopSelf()`，**根本没补这次 `startForeground()`**，
于是抛 `ForegroundServiceDidNotStartInTimeException` ——

> App 崩掉 / 服务继续挂着，用户看到的就是"点了停止没反应"。

**修复两处：**
- `MainActivity` 停止指令改用 `startService()`（Activity 在前台，合法），失败才回退到 `startForegroundService()`；
- `MirrorService.onStartCommand()` **开头无条件先 `startForegroundCompat()`**，
  不管收到的是"开始"还是"停止"，先把契约履行掉再处理动作。

### 问题 2 `stopMirror()` 里的 `if (!isRunning) return` 会把自己锁死

`isRunning` 可能因为这些原因早已变成 false，但服务还活着、通知还挂着：
- 系统撤销了 MediaProjection（`MediaProjection.Callback.onStop()` 里置的 false）；
- 连续上传失败自动停。

此时点停止 → 直接 return → **永远停不掉，只能去系统设置里强制停止**。

**修复：删掉提前返回**，收尾逻辑本身是幂等的，随时执行都安全。

### 问题 3 `START_STICKY` 让服务在无授权状态下阴魂不散

进程被回收后系统会带着 null intent 重启服务，此时 companion 里的
`pendingResultData` / `heldProjection` 全没了，服务起来也干不了活，
只会在通知栏留一条退不掉的"投屏测试运行中"。

**修复：改成 `START_NOT_STICKY`**，并在 `else` 分支（收到空指令）直接收工退出。

### 顺带加的保险

抽出 `notifyPcStop()`，并让 `onDestroy()` 在已发过帧时也调一次 ——
这样即使服务是被系统直接回收或被外部 `stopService()` 干掉的，
PC 端也能立刻收尾，不用干等 60 秒空闲超时。`/stop` 在 PC 端是幂等的，重复发无害。

### 这次改动的教训

上次只治了症状（线程没退），没查"为什么停止指令送不到/送到了不执行"。
**前台服务的启动与停止是两套契约**，发停止指令不要借用"启动"那套 API。

---

## 十五、根治"画面快放"（2026-09-10 深夜）

### 用户反馈

> 依旧有问题，就是传输的帧率和保存的帧率不同，所以画面明显快放，且依然卡顿。画面质量不重要。

### 快放的根因：节拍器"落后就对时间基准"

上一版节拍器里有两行：

```python
_last_write_ts += interval
if _last_write_ts < now - 0.25:   # ← 罪魁祸首
    _last_write_ts = now
```

原意是"落后太多就别追了，避免堆积"。但实际效果是**把欠的帧直接丢掉** ——
时间基准被拽到当前时刻，中间那段本该补帧的时间就凭空消失了。

录得越久、卡得越多，丢的时间就越多 → **视频时长比真实录制时间短 → 播放时明显快放**。

而节拍器为什么会落后？因为 `upload_frame` **拿着锁做 JPEG 解码**。
PIL 解码 + `cv2.cvtColor` 在 1080p 下要几十毫秒，节拍器被死死挡在锁外面。

### 修复

1. **时间轴改为墙钟锚定**，绝不跳帧：

   ```python
   target = int((now - _rec_start) * OUTPUT_FPS)   # 此刻"应该"已经写了几帧
   gap = target - _written_count
   # 落后了就一次性把欠的帧补齐（重复最新帧）
   for _ in range(min(gap, MAX_CATCHUP_BURST)):
       _video_writer.write(frame)
   ```

   这样 `写入帧数 / 60 ≡ 真实录制秒数`，时长天然对齐。

2. **解码移出锁外**：PIL 解码 + 色彩转换在 `with _lock` 之前做完，
   加锁后只做"赋值最新帧"这种微秒级操作。

### 卡顿的对策：拿画质换帧率

用户明确说"画面质量不重要"，那就把每帧成本压到最低，让**内容更新率**顶上去：

| 项 | 原值 | 新值 |
|---|---|---|
| `MAX_WIDTH` | 800 | **480** |
| `JPEG_QUALITY` | 50 | **35** |
| 单帧上限 | 200 KB | **60 KB** |
| 缩放插值 | 双线性 | **最近邻**（`filter=false`，1080p→480p 几乎免费） |
| HTTP 连接 | 每帧 `disconnect()` | **keep-alive 复用**（读完响应体但不 disconnect，省掉每帧一次 TCP 握手） |

### 一个必须记住的诊断口诀

> **快放 = 视频时长 < 真实录制时长**，去比 `written / OUTPUT_FPS` 和 `/status` 的 `elapsed`。
> 只要两者对得上，就不会快放/慢放，跟"传输帧率和保存帧率不同"没有关系 ——
> 保存帧率固定 60，传输帧率只决定画面每秒变化几次，不决定播放速度。

### 验证

`_smoke_test.py` 新增时长一致性断言：

```
收到 57 帧 → 写入 540 帧（多出的 483 帧为静止期补帧）
填充率 100%（写入 540 / 期望约 540 = 时长×60）
视频时长 9.00s vs 真实录制 9.00s，偏差 0.00s
全部通过：无死锁 / 录到 /stop 才结束 / 固定 60fps / 静止段已铺满
```

---

## 十六、攻卡顿：手机端内存带宽 + PC 端成串丢帧（2026-09-10 深夜）

### 用户反馈

> 不，闪现了，但是视频依然很卡，也就 15 到 30 帧的样子。我怀疑是手机端的录制方式有问题。

快放已经解决，剩下的是"卡"。用户的怀疑方向是对的。

### 卡点 1【手机端】每帧要搬约 50MB 内存

`imageToBitmap` 的老路径，1080x2400 的 RGBA 一帧就是 **10MB**：

| 步骤 | 内存搬运 |
|---|---|
| `plane.buffer.get(buf)` 整块拷出来 | 读 10MB + 写 10MB |
| `bmp.copyPixelsFromBuffer()` 进位图 | 写 10MB |
| `createBitmap(padded, 0,0,w,h)` 裁掉 stride padding | 读 10MB + 写 10MB |
| `createScaledBitmap()` 缩到 480 | 读 10MB |

合计约 50MB/帧。20fps 就是 **1GB/s 的内存带宽**，中端手机根本扛不住。

**优化成约 20MB/帧（降 60%）：**

1. **删掉 `plane.buffer.get(buf)`** —— `copyPixelsFromBuffer()` 可以直接吃 `plane.buffer`，
   白白多拷一次 10MB 纯属浪费。
2. **复用 padded 位图** —— 每帧 `Bitmap.createBitmap` 一张 10MB 的图，GC 压力巨大。
   改成进程内复用同一张（`obtainPaddedBitmap`），尺寸不变就一直用。
3. **先缩放、后裁剪** —— 老做法是把 1080 宽的图裁成 1080（10MB 拷贝）再缩到 480；
   改成按 `paddedWidth` 等比缩到"含 padding 的目标宽度"（直接产出 480 上下的小图），
   再在小图上裁掉右侧几列。大尺寸的裁剪拷贝彻底消失。
4. 缩放开 **最近邻**（`filter=false`），画质不重要时它几乎免费。

### 卡点 2【PC 端】只保留"最新一帧"，成串发来的中间帧被整串丢掉

`upload_frame` 原来只做 `_latest_frame = bgr`，节拍器也只读这一张。
手机是**成串**发帧的（一次 TCP 往返里挤进好几帧），
只留最新 = 一串里的中间帧全丢，时间轴上的运动就变成一蹦一蹦。

**改成按到达时间戳排队重采样**（`_frame_queue`，上限 20 帧）：

```python
slot_time = _rec_start + _written_count / OUTPUT_FPS
while _frame_queue and _frame_queue[0][0] <= slot_time:
    _current_frame = _frame_queue.popleft()[1]   # 此刻该显示的最新一帧
_video_writer.write(_current_frame)
```

这就是标准的帧率转换：每个 1/60 秒的槽位，显示"截至该时刻最新到达的那一帧"。
帧的顺序和时刻都被保留，不再因为"只取最新"而丢掉整串中间帧。

### 新增：把每帧耗时拆开上报到界面

光猜没用，所以 `handleFrame` 现在给三个阶段单独计时并通过广播发到界面：

```
内容 24.3 fps | 转换 6 / 压缩 9 / 上传 11 ms | 18.4 KB | 成功 812 失败 0
```

**瓶颈在哪一步，屏幕上一眼就能看出来。** 下一轮优化直接照着这个数字打。

### 验证

`_smoke_test.py` 升级：新增**成串快发 10 帧**的 burst 阶段，
并**真的用 OpenCV 解码产出的 mp4，统计唯一画面数**（合成帧按下标变色）：

```
收到 60 帧 → 写入 554 帧（多出的 494 帧为静止期补帧）
填充率 100%（写入 554 / 期望约 552 = 时长×60）
视频时长 9.23s vs 真实录制 9.20s，偏差 0.03s
解码回看：唯一画面 58 个 / 发送过 60 个不同画面
全部通过：无死锁 / 录到 /stop 才结束 / 固定 60fps / 静止段已铺满 / 时长一致 / 无丢帧
```

> 注：60fps 输出每秒只能显示 60 个不同画面，所以极端 burst（几毫秒内挤进 10 帧）
> 时，时间轴上放不下那么多，只会显示该时刻最新的那一帧 —— 这是帧率转换的固有行为，
> 不是 bug。58/60 已经说明成串帧基本都被保留下来了。

---

## 十七、攻卡顿（二）：采集与上传解耦 + 虚拟屏降尺寸（2026-09-10 深夜）

### 用户反馈

> 依然卡顿，继续优化。

上一轮只做了"省内存"，方向对但不够。这轮改的是**架构**。

### 改动 1：采集与上传彻底解耦【架构级】

之前 `onImageAvailable` 回调里**同步做 HTTP 上传**。后果是：

> 帧率上限 = 1 / (编解码耗时 + **网络往返耗时**)

WiFi 一个来回 30ms，帧率就被钉死在 30fps 以下，而且网络一抖采集就跟着抖。

改成生产者/消费者：

```
采集线程（HandlerThread）              发送线程 ×2
onImageAvailable                        poll(200ms)
  → 转换+压缩（不碰网络）                 → POST /upload
  → 放入发送队列（上限 8，满了丢最旧的）    → 统计成功/失败
```

- 采集只受编解码成本限制，网络慢只会让队列堆积并丢掉**最旧**的帧，
  绝不会再反过来把采集拖死，画面也始终是"当下"的。
- 两个发送线程把网络往返重叠掉，吞吐接近翻倍（各占一条 keep-alive 连接）。

### 改动 2：虚拟屏直接建在小尺寸上【本轮最大收益】

以前 `VirtualDisplay` 建在真机分辨率（1080x2400），**每帧产出 10MB 的 RGBA**，
再在 CPU 上缩到 400 宽。光是 SurfaceFlinger 合成 + CPU 读取，
就是 1GB/s 级别的内存带宽，中端手机根本喂不上。

现在 `VirtualDisplay` 和 `ImageReader` **都建在目标尺寸**（约 400x889），
`AUTO_MIRROR` 会把主屏内容缩放输出到 surface，**应用布局不受影响**，
每帧数据量降到 1/7，CPU 缩放这一步直接省掉。

**安全网（重要）**：某些机型可能不吃这一套，所以有自动回退，只回退一次：

| 触发条件 | 动作 |
|---|---|
| 启动 3 秒内一帧都没出 | 回退真机分辨率 |
| 连续 3 帧整幅纯黑（九点采样） | 回退真机分辨率 |

回退后行为和上一版完全一致，所以**最坏情况不会比现在更差**。
界面左上角会显示 `[小屏]` 或 `[全屏]`，一眼能看出跑在哪套模式上。

### 改动 3：帧带时间戳，PC 按时间戳铺时间轴

每帧加 `X-Capture-Ts` 头（相对投屏起点的毫秒数）。PC 端用它换算成时间轴时刻：

```python
frame_time = _ts_origin_pc + (phone_ts - _ts_origin_phone)
```

好处：网络抖动、两个发送线程造成的乱序，都不会让画面忽快忽慢。
PC 端还加了单调性保护（`frame_time` 不回退），乱序帧也不会污染时间轴。
没有这个头时自动退回"按到达时间"的老行为。

### 改动 4：遥测再拆细

界面现在显示：

```
[小屏] 采集 48  送达 46 fps | 转 4  压 6  传 12 ms | 9.8KB | 队 0  丢 0  败 0
```

**怎么读这行：**

- `采集` 高、`送达` 低 → 网络是瓶颈（上传耗时长 / 队列在涨）
- `采集` 本身就低 → 上游产帧不够，看 `转`+`压` 是否吃满：
  吃满说明编解码/内存带宽是瓶颈，不吃满说明是 MediaProjection 自己产不动
- `队` 长期 > 0 或 `丢` 在涨 → 网络跟不上采集

### 验证

PC 端 `_smoke_test.py` 已带上 `X-Capture-Ts` / `X-Seq` 头走真实链路：

```
收到 59 帧 → 写入 555 帧（多出的 496 帧为静止期补帧）
填充率 101%（写入 555 / 期望约 552 = 时长×60）
视频时长 9.25s vs 真实录制 9.20s，偏差 0.05s
解码回看：唯一画面 57 个 / 发送过 59 个不同画面
全部通过：无死锁 / 录到 /stop 才结束 / 固定 60fps / 静止段已铺满 / 时长一致 / 无丢帧
```

---

## 十九、小尺寸虚拟屏翻车 → 改为可开关（2026-09-10 深夜）

### 用户反馈

> 现在卡在正在初始化。

"等待初始化..." 是 `activity_main.xml` 里 `tvStatus` 的**默认文案**，
也就是说界面**一次状态更新都没收到过**。而上一版（同样的流程）是能跑的，
所以这是一次明确的回归。

ADB 无线依旧连不上（`adb connect 192.168.3.60:5555` 被拒绝），拿不到 logcat。

### 判断

上一轮唯一的系统级改动就是**把 VirtualDisplay/ImageReader 建在 400 宽**。
创建尺寸/密度与真机不同的虚拟屏，在部分 ROM 上会触发**显示配置变更**，
导致 Activity 被系统重建 —— 界面一重建，`tvStatus` 就退回布局默认值，
用户看到的就是"卡在等待初始化..."。**这个嫌疑最大。**

### 处理方式：不赌，改成可开关 + 三重防护

既然无法在真机上验证，就不把宝押在猜测上。

**1. 小屏模式改为默认关闭、可一键切换**

`MirrorService.preferSmall`（默认 `false`）。界面 ① 号按钮改成模式开关：

```
① 小屏模式：关（兼容优先）      ← 默认，走已知能工作的全屏路径
① 小屏模式：开（更快，可能不兼容）
```

原来的 ① 是"开启无障碍权限"——投屏根本不需要它，正好把这个没用的按钮换成有信息量的开关。
投屏进行中禁止切换，切换后**下一次投屏生效**。

这样默认行为回到已知能工作的状态（不回归），
"小屏是不是元凶"也变成一个**用户点一下就能验证**的对照实验。

**2. Manifest 加 `configChanges`**

```xml
android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|density|uiMode|keyboardHidden|navigation"
```

即使真的发生显示配置变更，Activity 也不会被重建，状态文字不会被清掉、
广播接收器也不会掉线。

**3. 状态栏全程面包屑**

每一阶段都刷新状态文字，以后再说"卡在某处"就能精确定位：

```
就绪 —— ② 连接电脑，③ 开始投屏
正在连接 192.168.3.9:5423 ...
已连接 192.168.3.9:5423 ✓ 可以点③开始投屏
正在请求屏幕录制授权...
已通知服务启动，向 192.168.3.9:5423 推帧...
正在启动投屏（全屏模式）...
投屏中 · 全屏模式（采集/发送已解耦）
```

小屏模式下 `setupDisplay` 成功会显示 `投屏中 · 小屏模式`；3 秒无帧会自动回退并提示
"已回退真机分辨率（小尺寸虚拟屏不出帧）"。

### 另外

顺手把"页面重建后状态丢失"这个隐患一并堵掉了：`onCreate` 里现在会显式调用
`setStatus("就绪 —— ...")`，不再依赖布局里的默认文案。

### 待验证

- [ ] 默认（全屏）模式下能否正常投屏 —— 确认没有回归
- [ ] 打开小屏模式后，界面是否会被系统重建 / 手机是否异常
- [ ] 全屏模式下的遥测数字：`采集/送达 fps`、`转/压/传 ms`、`队/丢`

> **教训**：拿不到日志的时候，不要用"我觉得这个肯定更快"去替换一条**已知能工作**的路径 ——
> 应该做成**可开关的对照实验**，让用户一键验证，同时保证默认路径不回归。

---

## 二十、小屏模式定稿为唯一路径（2026-09-10 收尾）

### 用户反馈

> wow，小窗模式超级好，把另一条路径干掉。

**这一句同时验证了两件事：**

1. 小尺寸虚拟屏本身是**对的、且快得多** —— 方向没错；
2. 上一轮"卡在正在初始化"的真正原因不是小屏本身，而是**它触发的显示配置变更把
   Activity 重建了**。加上 `configChanges` 之后，问题消失、性能保留。

也就是说：第十九节里"默认关掉小屏"的保守做法是对的过程、错不了，但**真正的解药是
`configChanges`**，不是放弃小屏。

### 改动：删掉真机分辨率那条路径

| 删除 | 说明 |
|---|---|
| `preferSmall` 开关 + 界面 ① 号按钮 | 只剩一条路径，不需要开关了 |
| `setupDisplay(useSmall)` 参数、`captureScale` / `sendW` / `sendH` | 虚拟屏恒为压缩尺寸，缩放逻辑整个作废 |
| `fallbackToFullResolution()`、`fullFallbackTried`、`blackProbeCount`、`isUniformlyBlack()` | 黑屏探测和真机分辨率回退，都不需要了 |
| `imageToSendBitmap` 里的缩放分支 | 不再需要 CPU 缩放，只保留 rowStride padding 裁剪 |

**保留并强化：**
- `MAX_WIDTH` 改名 `CAPTURE_WIDTH = 400`（语义更清楚：它就是虚拟屏宽度）；
- `configChanges` 保留，并在 Manifest 里加了注释说明**为什么不能删**；
- 一条轻量诊断：启动 3 秒还没有帧，就在状态栏提示"可能这个机型不支持该尺寸"——
  不做事后回退，但也不让它无声地卡住；
- 界面按钮重新编号为 ① 连接电脑 / ② 开始投屏录制（少了一个按钮，版面也松快了）；
- 遥测里的 `[小屏]/[全屏]` 改成显示真实的采集尺寸 `[400x866]`。

### 最终形态（一句话）

> 虚拟屏 400 宽（dpi 同比缩放）→ 采集线程转换+压缩 → 8 深度队列（满了丢最旧）
> → 2 个发送线程 POST（带 X-Capture-Ts）→ PC 端按时间戳重采样 → 固定 60fps 输出。

### 复盘：这一轮为什么绕了这么久

| 症状 | 我当时以为是 | 实际是 |
|---|---|---|
| 视频快放 | 帧率换算问题 | 节拍器"落后就重置时间基准"，静默丢帧 |
| 视频卡 | 手机编码慢 | 采集回调里同步上传，被网络往返卡住 |
| 界面卡死 | 小屏模式不兼容 | 小屏触发的配置变更重建了 Activity |
| "Android 14 前台服务" | 服务起不来 | **设备是 Android 10**，这个猜测从头就站不住 |

**最后一条最值得记**：在没有拿到设备系统信息之前，就围绕一个具体版本的 API 行为
反复推演，是纯浪费。**先 `adb shell getprop` 拿事实，再推理。**

---

## 二十一、电脑上实时看手机屏幕（2026-09-10 收尾）

### 需求

> 给电脑做一个屏幕，实时接收并显示手机传来的画面。

### 实现：MJPEG 直转，零解码

关键洞察：**手机传过来的本来就是 JPEG 字节**，所以"在电脑上看画面"根本不需要
解码再重编码 —— 把收到的原始字节直接转推给浏览器就行。

新增三个路由（都在 `server.py` 里）：

| 路由 | 作用 |
|---|---|
| `GET /live` | 实时画面页面（深色、自适应窗口、显示分辨率/fps/帧大小/观看人数/录制状态） |
| `GET /stream` | MJPEG 流（`multipart/x-mixed-replace`），浏览器一张 `<img>` 就能放 |
| `GET /frame.jpg` | 最新单帧 JPEG，排障/低带宽用 |

`/upload` 里顺手 `_update_live(data, size)` 存下原始字节，其他什么都不用改。

**几个细节：**

1. **保活**：手机画面静止时不产帧，MJPEG 流会完全安静，容易被中间层当死连接掐掉。
   超过 `LIVE_KEEPALIVE_SEC = 3s` 没新帧就重发上一帧。
2. **客户端上限** `MAX_LIVE_CLIENTS = 4`，防止一堆标签页把 CPU 拖垮。
3. **锁不能嵌套**：`/status` 先在外面读 `_live_lock` 再进 `_lock`，
   避免和 `upload_frame` 的加锁顺序颠倒造成死锁。
4. `open_live.bat` 双击直接打开 `http://localhost:5423/live`。

因为服务监听 `0.0.0.0`，**任何同局域网的设备**（平板、另一台电脑、甚至手机自己）
都能打开这个页面看。

### 顺带修掉一个真丢帧 bug

排查过程中发现节拍器的时间槽循环写错了：

```python
# 错：把"所有已到达的帧"一次全吸进来，只留最后一帧
while _frame_queue and _frame_queue[0][0] <= slot_time:
    _current_frame = _frame_queue.popleft()[1]
```

一串几乎同时到达的帧会被**折叠成一张**，中间帧全丢。改成**每个时间槽最多消费一帧**：

```python
if _frame_queue and _frame_queue[0][0] <= slot_time:
    _current_frame = _frame_queue.popleft()[1]
```

这样每一帧都能轮到属于自己的槽位，一帧都不会少。

### 一次自己骗自己的教训

我加了三个计数器（`received` / `popped` / `qdrop`）来定位丢帧，结果：

```
received: 85   popped: 82   qdrop: 0      ← PC 端根本没丢
```

真正的"丢帧"是**测试自己的指标造出来的**：合成帧颜色 `(i*47, i*97, i*61) % 256`
周期只有 256，而第 4 步用了 `i = 10000 + k`，`10000 mod 256 = 16`，
颜色正好撞回第 1 步的 `i = 16..45` —— 它们本来就不是"新画面"。

**教训：报"丢帧"之前先证明它真的是丢帧。** 加计数器比改代码快得多，
而且这次它直接证明了问题不在我以为的地方。

### 最终验证

```
收到 85 帧 → 写入 613 帧（多出的 528 帧为静止期补帧）
填充率 100%（写入 613 / 期望约 612 = 时长×60）
视频时长 10.22s vs 真实录制 10.20s，偏差 0.02s
解码回看：读出 613 帧，唯一画面 82 个 / 发送过 85 个不同画面
/stream → multipart/x-mixed-replace, 2 秒内 30 个画面分片
/frame.jpg → HTTP 200, 5628 bytes, 合法JPEG: True
全部通过：无死锁 / 录到 /stop 才结束 / 固定 60fps / 静止段已铺满
         / 时长一致 / 无丢帧 / 实时画面可用
```

---

## 二十二、电脑端"手机屏幕"置顶窗口（2026-09-10 收尾）

### 需求澄清

用户纠正：要的不是"能打开的网页"，而是**投屏过程中电脑上就一直有一块手机屏幕**。
选定方案：**独立置顶小窗口**。

### 实现：`pc/live_window.py`（tkinter + PIL.ImageTk）

| 特性 | 实现 |
|---|---|
| 置顶常驻 | `attributes("-topmost", True)`，可拖动、可关 |
| 自动适配 | 收到首帧时把窗口调成手机的比例；之后随窗口缩放按比例渲染 |
| 默认停靠 | 首次出现在屏幕右侧居中，像立在旁边的一部手机 |
| 快捷键 | `Esc` 关闭、`F` 全屏、`T` 切换置顶 |
| 状态条 | `400x866  24.0 fps  9.7 KB  接收中/画面静止/PC 服务未连接` |
| 帧来源 | 直连 PC 端 `/stream` 的原始 JPEG，**不解码重编码**，延迟极低 |

MJEPG 解析按 `Content-Length` 切帧（比找边界标记稳），带缓冲区上限防内存膨胀。

### 自动弹出

`server.py` 在**投屏开始**（收到第一帧）时自动弹出这个窗口：

```python
_open_live_window()      # 在 _start_recording_locked 里调用，每个服务进程只弹一次
```

- 优先用 `pythonw.exe` 启动（不闪黑色控制台），并加 `CREATE_NO_WINDOW`；
- 不想要就设环境变量 `PHONEHUB_LIVE_WINDOW=0`；
- 手动打开：双击 `pc/open_live_window.bat`。

### 环境确认

`F:\Program Files\python38\python.exe` 自带 tkinter 8.6 + PIL.ImageTk，`pythonw.exe` 存在 —— 无需装任何东西。

### 端到端验证（真跑）

```
[录制] 开始 #5e7bea12  ← 客户端 127.0.0.1
[实时] 已自动打开"手机屏幕"窗口
[录制] #5e7bea12 → mirror_20260910_230535.mp4  400x866@60fps
[实时] 观看端接入，当前 1 个
窗口进程：pythonw.exe 在跑，窗口显示第一帧 400x866
```

直接运行 `python live_window.py 5424` 也验证了首帧渲染成功。

### 排障小抄

- **服务端的 `print` 重定向到文件后是块缓冲**，不 `flush` 就看不到 ——
  用 `python -u` 跑才能在日志里实时看到。这次差点误判"自动弹窗没生效"。
- 测试用的临时推帧脚本 `_push_frames.py` 验证完已删。
- 每次自动弹窗都会留一个 `pythonw.exe` 进程，测试完要 `taskkill /F /IM pythonw.exe` 清掉。

---

## 二十三、"为什么直播也比较卡"（2026-09-10 收尾）

### 用户问题

> 为什么这样直播也比较卡？

### 先把概念掰清楚

**直播窗口的流畅度 = 手机的「采集 fps」，跟保存视频的 60fps 完全是两回事。**

60fps 只是视频**时间轴的密度**（静止时用重复帧填满），它决定"播放会不会跳"，
不决定"画面每秒变化几次"。直播窗口显示的就是手机实际产出的帧，
所以直播卡 = 手机的采集速率低。

另一个常见误会：MediaProjection **只在画面变化时产帧**。
如果你投的是一块基本不动的手机界面，那本来就没几帧，看起来像定格 —— 这不是卡。

### 三个可能的真瓶颈，看遥测就能分辨

手机状态栏那行 `采集 X 送达 Y fps | 转 a 压 b 传 c ms | ...`：

| 现象 | 结论 |
|---|---|
| 采集本身就低，且 `转+压` 接近帧间隔 | 手机端编解码/内存带宽是瓶颈 |
| 采集高、送达低，`队` 在涨 | 网络是瓶颈 |
| 采集就低，且 `转+压` 没吃满 | MediaProjection 自己产不动（系统层，难突破） |

### 本轮改的三处（都是确定的收益）

1. **`/stream` 的节流 25 → 60**。这是我之前自己设的上限，
   等于亲手把浏览器端实时画面压到 25fps，冤枉。
2. **手机端零分配路径**：400 宽时 `400*4 = 1600` 正好是 64 的倍数，
   `rowStride == width*4`，即**没有 padding** —— 这种情况下直接复用
   padded 位图返回，不再每帧 `Bitmap.createBitmap` 一张 1.4MB 的新图。
   每帧省一次 1.4MB 分配 + 拷贝，GC 压力几乎归零。
   （调用方改用 `if (src !== paddedBitmap) src.recycle()` 判断。）
3. **窗口渲染省一步缩放**：窗口尺寸和画面一致时跳过 `Image.resize`。
   （解码 + 缩放都在 UI 线程，每帧 8~12ms，能省则省。）

### 待确认

需要一次真机实测的遥测数据来定位三个瓶颈里的哪一个。
测试时投**会动的画面**（滑动列表、播放视频），静止画面测不出东西。
## 十四：内部录音（AudioPlaybackCapture）接入并端到端验证

依据对华为系统录屏器的逆向结论（见 `bf_ok/android/内部录音原理.md`），
把内部录音接进了本工程，并完成无人值守端到端验证。

### 实现
- `MirrorService.kt`：`startAudioCapture(mp)` 复用投屏授权的 MediaProjection 建
  `AudioPlaybackCaptureConfiguration`（usage 白名单：MEDIA/GAME/UNKNOWN/ALARM/
  NOTIFICATION/NOTIFICATION_COMMUNICATION_INSTANT/NAVIGATION_GUIDANCE），
  `AudioRecord` 48kHz/立体声/16bit，独立线程 200ms/块 POST `/audio`。
  需要 `RECORD_AUDIO`（Manifest + 运行时授权 + `pm grant` 均已加）。
- `server.py`：`/audio_start` `/audio` `/audio_stop`；`/stop` 时随视频一起收尾
  （放在 early-return 之前），PCM 攒攒写 wav → ffmpeg libmp3lame 转 mp3，
  并计算 RMS/峰值输出"有声/静音"客观判定；`/status` 新增 `audio` 字段。

### 两个必须记住的坑
1. `NetworkOnMainThreadException` 的 message 是 null —— 网络请求放主线程，
   日志只显示"失败: null"。本工程所有网络请求必须在子线程。
2. 自动化点系统授权框只认 `class=Button`（优先 `android:id/button1`），
   对话框**标题**文本里也有"允许"，点标题等于白点。且该对话框属于系统进程，
   force-stop 关不掉，要先 BACK 清残留。

### 验证（对照实验）
播放 6s → 暂停 6s → 恢复 6s：逐秒 RMS = 有声/静音/有声。
静音段样本**精确为 0**（38.4 万个样本全零）+ 频谱延伸到 20kHz →
确认是内部数字直采，不是麦克风。
产物：`pc/output/poweramp_10s.mp3`（10.00s / 241KB / 192kbps）。
已知现象：暂停→静音在录音里有 ~5s 延迟，来自 Poweramp 自身输出缓冲，非采集链路
（链路 200ms/块满速实时）。

## 十五：实时试听 + 录屏/录音不限时 + 音频嵌入 mp4

用户三项诉求（2026-09-11）：
① 电脑端**实时试听**手机内部声音；② 视频和音频都**不要时间限制**；
③ 音频存两份——一份单独 mp3，一份**嵌入录屏 mp4**。

### 1) 不限时（server.py）
- `IDLE_STOP_SEC`、`MAX_RECORD_SEC` 均改为 0；watchdog 仅当 >0 才自动结束。
- 配套：音频原来攒在内存 `_audio_buf`，长录音会撑爆 RAM → 改成**边收边写临时
  `.pcm` 文件**（`api_audio_start` 开文件、`api_audio_chunk` 追加、`_finish_audio_locked`
  流式包 wav + ffmpeg 转 mp3），收尾后删 pcm。这样"不限时"才真正成立。

### 2) 音频嵌入 mp4（server.py `_finish_recording_locked`）
- 收尾时若本次有录音（`_audio_last_wav`），用 ffmpeg 把视频与 wav 合并：
  `ffmpeg -i video.mp4 -i audio.wav -c:v copy -c:a aac out.mp4`
  （视频流零重编码 copy，音频转 aac）。合并失败则回退纯视频、不丢画面。
- `_audio_last_wav` 在收尾时**原子取出后立即清零**，避免泄漏到下一次录制。
- 最终 `pc/output/` 产物：
  - `audio_<ts>.mp3`（独立保存，192k）
  - `audio_<ts>.wav`（中间产物，保留供核对）
  - `mirror_<ts>.mp4`（画面 + 内部声音）

### 3) 实时试听（server.py + /live 页面，零新增依赖）
- 新增 `/audio_stream` 路由：把收到的 PCM 边收边推（有界 queue，没数据补 20ms 静音保活），
  浏览器用 **Web Audio API** 直接播放 16bit/48k/立体声，无需任何音频库。
- `/live` 页面加「🔊 开启实时试听」按钮（需用户手势启动 AudioContext，规避自动播放限制）。

### 4) 顺手修了一个真·死锁（节拍器 pacer）
- 旧逻辑：帧只在 `frame_time <= slot_time` 时消费，而 `slot_time` 只随"已写帧数"前进。
  当首帧时间戳比 `_rec_start` 略晚（如测试时没带 `X-Capture-Ts`），帧永远不满足
  `frame_time <= slot_time`，`_current_frame` 始终 None，槽指针卡死 → **写入 0 帧** →
  mp4 空 → ffmpeg 合并时丢掉视频轨，只剩音轨。
- 手机因发 `X-Capture-Ts`、首帧恰等于 `_rec_start` 而一直没暴露；冒烟测试（无头）暴露。
- 修复：判据改为 `frame_time <= now`（帧已真实到达即消费），其余不变。
  验证：写入 116 帧，合并后 ffprobe 确认 `stream,0,mpeg4,video` + `stream,1,aac,audio`。

### 冒烟测试（无手机）
自写 `_smoke_audio_mux.py`：/start → /upload 一帧 JPEG → /audio_start → 发 2s 正弦 PCM
→ /audio_stop → /stop，检查产出 mp3/wav/mp4 且 mp4 含双轨。已跑通后删除脚本与合成产物。

## 十六：音画不同步修复（用户报"音频延迟太高、音画极度不同步"）

### 根因（两条，都真实存在）
1. **锚点错位**：手机不发 `/start`，PC 的视频锚点 `_rec_start` = **首帧到达时刻**；
   音频锚点 `_audio_start_ts` = `/audio_start` 到达时刻。手机端先建音频（快）
   再等 MediaProjection 出首帧（慢，~1-2s），ffmpeg 合并时把两条流各自对齐到 0，
   这段差值被固化成**音频整体滞后**（滞后量 = 首帧延迟 − 音频启动延迟）。
2. **时钟不同**：`_rec_start` 用 `time.monotonic()`、`_audio_start_ts` 用 `time.time()`，
   两套钟根本没法相减 —— 就算想做对齐也算不出来。

### 修复（server.py）
- `_audio_start_ts` 改用 `time.monotonic()`，与视频同钟。
- 合并时按 `av_off = audio_start_ts - _rec_start` 修正：
  - `av_off < -0.03`（音频开始得早，最常见）→ `-ss <差值>` **裁掉音频开头**；
  - `av_off > 0.03`（音频开始得晚）→ `-itsoffset <差值>` **整体推迟音频**；
  - 收尾日志打印校正量，方便核对（实测 -2.063s 正常生效）。
- **试听延迟一起治**：`_audio_stream_q` 从 300 块（≈60s！浏览器一读慢延迟就越滚越大）
  缩到 8 块（≈1.6s），put 端改"满则丢最旧保最新"；Web Audio 播放头领先 >0.6s
  就丢弃积压重新对齐。

### 验证
`_smoke_avsync.py`（用完已删）：先 /audio_start、发 1.5s 音频、再发首帧（模拟首帧晚到）、
再发 1.5s 音频、/stop。日志出现「音画错位校正 -2.063s」，ffprobe 确认 mp4 含 video+audio 双轨。

> 教训：拼接两条**各自锚定自己开始时刻**的时间轴，必须同钟 + 显式对齐锚点；
> ffmpeg 默认把所有流对齐到 0，会默默把"谁先开始"的差值变成固定偏移。

## 十七：试听音质（去刺啦声）+ 延迟再压（2026-09-11 下午，adb 实测通过）

用户要求：试听音质超高要求"不要有刺啦声"、延迟再降、可用 adb 实测、完成后电脑休眠。

### 刺啦声四个来源（全修）
1. **手机每块 `conn.disconnect()`** → 每块重新 TCP 握手，Wi-Fi 握手耗时抖动直接变成
   播放端爆音。改 keep-alive 连接复用（不 disconnect、读完响应体回连接池）。
2. **服务端没数据时补 20ms 静音** → 静音字节插进连续波形=硬切。删掉，改为安静等
   （连接保持不断，下一次录音无缝续上），加 4 个客户端上限。
3. **浏览器按收到的字节直接切帧** → HTTP 分块边界不保证 4 字节对齐，错位采样=撕裂噪声。
   改为字节余数跨块携带（carry），只处理完整帧。
4. **按"到达时刻调度播放"** → 调度漂移必然产生缝隙。改为**环形缓冲 + ScriptProcessorNode
   拉取模型**：断流处 64 样本淡入、将断处淡出，波形不跳变；缓冲落后 0.8s 强制重对齐。
   另外 AudioContext 强制 `{sampleRate:48000}`，避免浏览器二次重采样伤音质。

### 延迟三刀
- `AUDIO_CHUNK_MS` 200→**60**（固有打包延迟 -140ms）；
- 播放器预填充 180ms + 节点缓冲 43ms（取代原先 ~0.5s+ 的调度缓冲）；
- 手机 AudioRecord 缓冲给足 **8 块(~480ms)**：网络抖一下时采样排队等而不是被覆盖丢失
  （缓冲大小不增加延迟，只要上传跟得上队列就近乎空）。

### 实测（adb 全自动：授权→连接→投屏→Poweramp→消费 /audio_stream 10s→停止）
- 块节奏 176 块/10.56s = **16.7 块/s**（60ms 精确）；块大小全部 11520B 且 4 字节对齐；
- 到达间隔中位 **61ms / p95 83ms / 最大 114ms**（抖动极小，这就是不爆音的底气）；
- 流内 RMS=0.32 有声；试听延迟 ≈ 60ms 块 + 网络 + 180ms 预填充 + 43ms 节点 ≈ **0.3s**。
- 录音产物 29.16s RMS=0.30 有声；合并 mp4 ffprobe：**video 29.117s / audio 29.035s，
  音画偏差 82ms**（不可感知）。

### 一个重要的"假缺口"教训
收尾日志里 `时长 31.3s` 但只写 1747 帧(29.1s)，看似节拍器丢槽 2.15s、视频快放——
其实是 `dur` 在**音频收尾（ffmpeg 转 mp3 耗时 2s+）之后**才取时间，把收尾耗时算进了墙钟。
节拍器从未丢槽。已改为在 `_recording=False` 瞬间取 `real_dur`。
> 教训：用"结束时刻-开始时刻"做时长统计时，中间夹了慢操作就会自己骗自己；
> 先取时间戳，再做慢事。

本轮改动：`MirrorService.kt`（60ms 块、keep-alive、8 块缓冲）、`server.py`
（/audio_stream 无静音注入+客户端上限、/live 播放器整体重写、real_dur）。
验证脚本 `pc/_av_test.py` 保留可复用；实测样例 `output/mirror_20260911_135234.mp4`。

## 十八：本地窗口实时试听（老电脑浏览器卡 → 声卡直出）

用户反馈：浏览器在老电脑上卡，要求把实时试听加到**本地"手机屏幕"窗口**并带开关。
环境里现成有 `sounddevice 0.5.5`（PortAudio），零安装成本。

### 实现（live_window.py）
- 新增 `AudioMonitor` 类：线程收 `/audio_stream` 原始 PCM → 环形缓冲（2s）→
  `sd.OutputStream` 回调拉取播放。与浏览器版同一套防爆音设计：
  字节余数跨块携带（4 字节帧对齐）、180ms 预填充、断流淡入/将断淡出、
  落后 0.8s 强制重对齐；stop 时 close 响应掐断阻塞读，防止连接泄漏
  （服务端 /audio_stream 有 4 客户端上限，反复开关也不会挤爆）。
- 窗口底部加「🔊 声音:关/开」平铺按钮；状态直接显示在按钮上
  （连接中…/试听中/重连中…/关/声卡打开失败）；关窗自动停声卡。
- 缺 sounddevice 时按钮降级为"声音不可用"，窗口其余功能不受影响。

### 两个坑
1. **`sd.OutputStream` 纯输出流的回调签名是 `(outdata, frames, time, status)`，
   没有 indata**（那是输入/双工流才有的）——签名多写一个参数就是每块回调抛
   TypeError，表现是"缓冲涨满 2s 但永远不出声"。
2. primed 翻转发生在声卡线程，状态上报要挪到锁外做 UI 调度。

### 实测（`_audio_local_test.py`，引擎级不走 GUI）
手机投屏+Poweramp → start() → 状态 连接中…→试听中，8s 到账 1.5MB，
缓冲稳定在 180ms 预填充水位（消费跟得上）；stop() 干净收尾。PASS。
收尾日志：mp4 合并校正 -0.015s（锚点几乎完美对齐）。

## 十九：接手 Devin CLI 的半成品——画质/音质分档 + 帧率优化（已构建安装）

用户拿 **Devin CLI**（另一个 AI agent）继续本工程：先做了「投屏授权缓存持久化（永不超时）
+ 清除缓存按钮」并装了 APK；随后提出大需求——「传输帧率最高超不过 40 帧，解决；手机端加
画质（4 档）与音质（4 档）选择框」，Devin 列计划、用户确认（画质 25/40/60/80），改到一半
**配额耗尽断在半路**：构建失败（`const val IntArray` ×5、`ENCODING_PCM_24BIT` 不存在），
部分修复后没有重建安装。

### 我接手时的现场（三处问题）
1. **编译错误**：`getMinBufferSize(rate, AUDIO_CHANNEL, encoding)`——`encoding` 变量
   在 Devin 回退 16bit 时被删，调用还留着 → 改 `AUDIO_ENCODING`。
2. **画质档位失效（功能性）**：`MAX_FRAME_SIZE=40KB` 写死。40/60/80 档的每一帧都超 40KB
   → 被强行缩 70% + 重压回 JPEG 25，高画质档完全没用 → 改为按档位上限
   `FRAME_SIZE_CAPS = 40KB / 160KB / 500KB / 1.5MB`，随档位加载。
3. **音质档位**：Android 采集路径没有 24bit（`ENCODING_PCM_24BIT` 不存在，24bit packed
   在 AudioPlaybackCapture 上不可靠）→ 四档定为 48k/96k/192k/192k **16bit**（块 60/40/30/20ms），
   UI 文案如实标 16bit（192k16bit 裸 PCM ≈6.1Mbps）。**加两级回退**：getMinBufferSize 报错
   或 AudioRecord 初始化失败 → 自动回退 48000Hz 并同步给 postAudioStart（PC 按实际率处理），
   保证录音功能永不因档位失效。
4. 上传线程 2→3（Devin 原计划内的帧率优化）。

### PC 端配套（否则高档音质试听直接变慢放）
- `live_window.py` AudioMonitor：播放设备固定 48k；入环前按实际采样率做**整数倍均值滤波
  降采样**（96k→2:1、192k→4:1，等效低通无混叠）；新增 5s 轮询线程同步手机端当前采样率。
- `/live` 页 JS：`audioStreamRate` 从 /status 轮询同步；`handleBytes` 按 k 倍平均入环。
- 两个前端同款处理，波形语义与音量不变。

### 关于「授权永不弹窗」的真相
MediaProjection 授权是 **binder 令牌，无法跨进程持久化**（Intent.toUri 会丢掉 extras 里的
IBinder）。Devin 存进 SharedPreferences 的 data 字段实际是空的——好在 MainActivity 的
`data != null` 检查让它优雅降级回重新授权，不会卡死。真实效果：**App 进程存活期间不弹窗
（内存复用 heldProjection），进程被杀后系统必然要求重新授权**——这是 Android 安全设计，
绕不过。清除缓存按钮保留（无害）。

### 构建与安装
gradle assembleDebug 通过；`adb install -r` Success；RECORD_AUDIO 已 grant。
按用户要求不做功能测试，由用户亲自测试。

> 教训：接手另一个 AI 的半成品，先通读源码现场（不能只看它的对话记录）——对话里的
> 「修复」可能引入新变量又没声明（本次 `encoding`、`chunkBytesActual` 都是我现场收的）。

## 二十：三模式无缝切换 + 去掉音质极高档 + 画质切换真生效 + 相对路径化

用户四点：①加"仅音频/仅画面"两模式且运行中无缝切换；②去掉音质极高档（没法用）；
③回答"网速电脑都够为什么帧率低"；④回答"画质切换看不到提升"；⑤所有文件用相对路径。
**另：用户再次明确"我亲自测试"，我不该再跑手机端自动化（跑了一次被叫停）——记住。**

### 1) 三模式（手机端，运行中即时生效）
- 模式：0=音视频 / 1=仅音频（不采集发送画面）/ 2=仅画面（不发送声音）。
  companion `@Volatile mirrorMode` + `instance` 引用，MainActivity 下拉框直设，
  采集回调与音频循环逐帧/逐块读取——切换零延迟、零重连。
- 仅音频：采集回调直接 return（省电省 CPU）；PC 视频停在最后一帧，mp4 继续带声音；
  从头就是仅音频且没发过画面 → PC 只出 mp3（无视频轨可合）。
- 仅画面：音频**继续读取排空缓冲但不发送、序号不前进**。
- **PC 端配套（关键）**：音频收尾按"块到达时间账本"重建时间轴——到达间隔 >0.25s 的
  缺口按墙钟补静音（上限 1h）。这样切模式造成的发送暂停在录制文件里是静音而不是
  时间轴压缩，**音画始终对齐**（此前直接拼接会导致切回来后音频滞后缺口时长）。
- 实时试听天然无缝：环形缓冲 underrun 本来就出静音。

### 2) 音质 4 档 → 3 档
去掉"极高 192kHz/20ms"（用户实测没法用），列表与 UI 均改 3 档，读取时 coerceIn 兜底
旧存档。

### 3) 画质切换真正生效
- 手机端：改档即时改 JPEG 质量/帧上限；**分辨率变了自动重建虚拟屏**（约 1s 空窗）。
- PC 端：连续 5 帧新尺寸（剔除队列旧残帧）→ **当前 mp4 分段落盘（含音轨合并），
  按新尺寸重开一段**；音频同步重开一段、锚点=分段时刻（否则 av_off 校正会算错）。
- 之前"看不到提升"的两个原因：①观看面太小——窗口 ~420px 宽，400 宽和 1080 宽缩放后
  肉眼无差，全屏（窗口按 F）/浏览器最大化/看 mp4 文件才看得出；②旧版切档要重启投屏
  才生效。现在运行中切完立即生效，但**看清差异仍需要够大的显示面**。
- 附：档位 2(1080 宽) 和 3(2340>真机宽→原生) 在 1080 宽手机上分辨率相同，只差 JPEG 质量。

### 4) 相对路径化
- `start_server.bat`/`open_live_window.bat`：`cd /d "%~dp0"` + `%~dp0live_window.py`；
- `server.py`：ffmpeg 查找改为工程内相对路径优先 → PATH → 本机绝对兜底；
- 测试脚本（`_av_test.py` 等）：adb 用 `../../..` 相对工程根，output 用脚本目录绝对化
  （os.path.join(__file__)，本质相对工程），ffprobe 保留环境绝对（解释器/外部二进制
  属本机环境，不算工程文件路径）。

### 5) 帧率问题的回答（见最终回复）
输出 60fps 是时间轴密度；画面更新率=手机采集率。瓶颈在手机端（内容渲染率+镜像管线），
不在网速与电脑（PC 遥测队列 0 丢 0）。手机遥测"采集 X 送达 Y"可直接看瓶颈在哪。

构建安装完成；测试由用户进行。

## 二十一：预览发糊修复 + 反向控制（PC 鼠标 → 手机点击）

用户反馈：mp4 能看出画质差距，但**预览**怎么调都模糊（且画质越高越流畅）；
问 PC 端是不是有压缩。新需求：**反向控制**——鼠标模拟手指点击，手机端用悬浮窗
标记点击位置。

### 预览发糊的真相
- 预览**没有压缩**：/stream 是 JPEG 原样直转，窗口只是缩放显示。模糊来自：
  ①窗口仅 ~424px 宽——画质1 的 400 宽图要**放大**显示（必然糊）；
  ②画质4 的 1080 宽图被 PIL **BILINEAR** 大比例缩到 424（质量差）。
- "画质越高越流畅"：低档频繁触发"超帧上限→缩 70%→重压 25"的双压路径，延迟尖刺；
  高档基本不触发，生产节奏稳。
- 修：缩放改 **LANCZOS**（细节保留最好）；看清差异仍需全屏（窗口按 F）。

### 反向控制（App 级注入，唯一合法途径是无障碍）
- 通道：PC 排队命令 → **搭 /upload、/audio 响应的顺风车**下发（手机每帧/每块
  都会收响应），延迟 ≤ 一帧间隔，无需长连接/轮询。
- 手机端：`MirrorAccessibilityService.dispatchGesture()` 注入 60ms 短按
  （配置已有 `canPerformGestures`）；悬浮窗标记用 `TYPE_APPLICATION_OVERLAY`
  圆圈闪现 450ms（SYSTEM_ALERT_WINDOW 权限，启动时引导授权一次）。
- 坐标用**归一化 0..1**（相对镜像画面），手机端乘真实屏分辨率——
  与投屏档位的缩放解耦，PC 端不用关心当前分辨率。
- 就绪反馈：手机上传带头 `X-Ctrl: 1/0`（无障碍连接+悬浮窗授权）→
  /status `live.ctrl` → 窗口状态条提示"反向控制未就绪(手机开无障碍)"。
- 两个请求头/响应改动：uploadFrame 增加 X-Ctrl 头并解析响应 cmds；
  postAudioChunk 同样解析（仅音频模式下反向控制也能用）。
- 手机端需一次性开启：设置→无障碍→投屏测试（App 内新增按钮直达）。

### 注意
- 反向控制点击只支持**单指短按**（用户明确"仅鼠标"）；长按/滑动未做。
- 测试由用户进行（这轮没碰真机）。

### 补充：拖动/滑动（同日追加）
- 窗口按下/松开判定：位移 <12px → 点击（/remote_tap）；否则 → 滑动
  （/remote_swipe，起点/终点归一化坐标 + 实际拖动时长 150~3000ms）。
- 服务端新路由 `/remote_swipe` 排队；无障碍新增 `swipe()`：Path moveTo+lineTo 的
  StrokeDescription 按时长注入直线滑动（可用作滚动/翻页）。
- 手机端标记起点绿圈，ms 后在终点再标记一次；命令类型分派 tap/swipe。

### 补充2：反向控制三连修（点击不生效/坐标偏移/滑动逻辑）
1. **“只有 UI 没真点下去”**：手势路径只有 moveTo 没有 lineTo —— **零长度路径
   在很多 ROM（尤其 EMUI）上会被系统直接丢弃**，dispatchGesture 返回 true 但不执行。
   修：moveTo+lineTo（同点）、时长 60→100ms、加 GestureResultCallback 记录
   已执行/被取消；注入失败时 sendResult 上屏提示（手机界面可见）。
2. **点击位置偏移**：`resources.displayMetrics` 在 400 宽虚拟屏创建后会被 ROM 的
   配置变更**污染成虚拟屏尺寸**（宽 400 而不是 1080），坐标被缩进左上角。
   修：统一用 `WindowManager.defaultDisplay.getRealMetrics()`（物理屏尺寸，免疫）。
3. **拖动逻辑**：手势时长原来直接映射实际拖动时长 —— 慢慢拖 2 秒 = 2 秒的"慢爬"
   手势，系统当成长按不放。修：截断到 200~800ms 自然滑动时长。
4. 点击 POST 改异步发送（之前同步 POST 会冻住预览窗口）。

### 补充3：两点滑动模式 + 注入偏移校准
用户反馈：能用但偏移依旧、拖动仍不顺手。偏移根因远程定不死（displayMetrics 已换
getRealMetrics 仍偏），改为给用户**校准工具**：
- **两点滑动**：窗口底部「⟺ 两点滑动」按钮 → 依次点两个位置 → 自动从第1点滑到
  第2点（固定 500ms 自然滑动），完成后自动退出该模式。
- **偏移校准**：方向键微调注入偏移（±15 手机像素/次），Home 归零；偏移随命令
  （offx/offy）下发，手机端在归一化换算后叠加；存 `pc/calib.json` 持久化。
  绿圈落点对准即校准完成——任何恒定偏移源都能被它吃掉。
- 若校准后仍偏且**偏移量随位置变化**（非线性），那是镜像内容与物理屏存在裁剪/
  偏移差异，需要拿具体数值再查（让用户开开发者选项"指针位置"读数）。

## 二十二：手机同时向多台 PC 推流

需求：手机可以同时连接两台及以上的电脑。PC 端零改动（每台电脑照常跑自己的
server），全部改动在手机端发送架构：

- **目标列表**：连接成功即写入偏好（"ip:port" 集合，去重，持久化）；换一台电脑
  就改 IP 再点一次①，列表累加。新增「断开所有电脑」按钮清空列表。
- **扇出架构**：`PcSender`（每台：帧队列 + 音频队列 + 独立计数/存活标志）；
  采集一帧 → 逐台入各自队列（各自丢最旧）；每台 PC 独立上传线程 ×3 + 独立
  音频发送线程——**单台卡顿/掉线只影响自己**，不拖累其他 PC 和采集节奏。
- **控制信令群发**：/audio_start、/stop 逐台通知；反向控制命令任何一台 PC
  都能下发（响应里带 cmds 就执行）。
- **掉线策略**：单台连续失败 60 次 → 标记死亡、该 PC 线程退出（状态栏提示），
  其余 PC 继续；全部失联才停止投屏。
- 通知栏显示目标 PC 数量与列表；遥测 queue 为各队列之和。

使用：电脑 A 起服务 → 手机①连接 → 电脑 B 起服务（同网段，端口 5423）→ 手机
改 IP 点① → 点③开始投屏——两台电脑同时出画面/声音/录音。注意各 PC 需要
各自的 start_server.bat（同机多实例需改端口）。

## 二十三：右键两点滑动 + 预览窗口录制开关（PC 端改动，无需重装 APK）

### 右键两点滑动
右键点第一个位置记起点（状态栏提示），再右键点第二个位置 → 直接完成滑动
（等于"按按钮 + 两次左键"但省掉按钮那一步）。左键按钮流程保留不变。

### 预览窗口录制开关
- 新增 `/record/start`：开始一段录制（`_start_recording_locked` + 音频同时开新段，
  锚点=现在，与视频段对齐）。开录后由**下一帧**创建 VideoWriter，因此"仅音频"模式
  下开录 = 只出 mp3。
- 新增 `/record/stop`：收尾当前录制（独立 mp3 + 音轨合并进 mp4），无进行中录制时
  幂等返回。
- 窗口底部第一行右侧「● 开始录制 / ■ 停止录制」按钮，状态跟随 /status.recording；
  手机推流与电脑录制**解耦**：手机只管推，录不录由电脑按钮决定；手机点"停止投屏"
  仍会强制收尾（避免孤儿文件）。
- 状态栏临时提示机制：update_bar 每 20ms 重写文本，提示类消息单独存
  (文本, 到期时间) 否则会被秒刷掉——校准提示、右键提示都走这套。

冒烟实测（PC 端合成帧，不碰手机）：/record/start → recording=True → 推 20 帧 →
/record/stop → 产出 `mirror_20260912_090211.mp4`（video 3.12s / 103KB）。
顺手清理了历史中断会话留下的孤儿 `output/*.pcm`。

## 二十四：窗口默认行为三改（仍未动手机端）

1. **默认不录制**：删掉 upload_frame 里"首帧自动开录"的逻辑——未点「● 开始录制」
   时帧只更新实时画面、**不入队**（避免开录瞬间旧帧混进新录制时间轴）；
   `_start_recording_locked` 会清空帧队列与到达记录，时间轴从开录那刻干净重锚。
   `/start` 路由（显式开始）保留。
2. **默认开启声音**：窗口 `run()` 里直接 `audio.start()`，连上就听；手机没推流时
   安静等待，不报错、不提示。
3. **默认不置顶**：`-topmost` 初始 False（T 键仍可切换置顶）。

冒烟实测：A) 不点录制推 2s 帧 → recording=False、**无 mp4 落盘**、实时画面照常
（400x866 有图）；B) 点录制 → 推 2s → 停止 → 正常产出 mp4。测试产物与临时文件
已清理，端口已释放。
