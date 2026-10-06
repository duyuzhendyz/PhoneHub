# HISTORY.md — PhoneHub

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
