# 本轮对话总结与后续工作

更新时间：2026-10-07 20:15（GMT+8）

## 今天做了哪几件事（按顺序，全部已提交）

| # | 主题 | 提交 |
|---|------|------|
| 1 | 投屏窗口 Tk → Qt，标题栏兼容深色 | `61d0fda` |
| 2 | 封面模糊：手机端提参数 + 控制面板停止裁切 | `47a9487` |
| 3 | 封面改从电脑本地曲库读（`media_library.py`） | `9214c5b` |
| 4 | 投屏试听刺啦声/破音（96k→48k 降采样重写） | `2b1c220` |
| 5 | 通知改永不折叠 + 常驻滚动条 | `9355074` |
| 6 | 通知列表改增量更新（只动变化的那一条） | `1b89d9e` |
| 7 | 通知清除同步 + 单击打开/右键菜单 + 缩略图 | `8f1ad2f` `d196dbd` |
| 8 | 修「指令挂错 when 分支」（最贵的一个 bug） | `892ac45` |
| 9 | 通知区加「刷新」按钮 | `a42832a` |
| 10 | 文件下载卡死 + 去掉外层进度弹窗 | `a6a654d` |
| 11 | 上传按钮禁用时机 | `e8d40e3` |
| 12 | 下载/上传加真进度条动画 | `f56d39c` |

## 当前真实状态

### 已可用（自检覆盖）
- 投屏窗口（Qt，独立进程，主题跟随、自适应缩放、反向控制）
- 投屏试听（96k→48k Hamming 加窗降采样，无混叠）
- 控制面板（三栏：快捷操作/播放器+通知/应用启动器）
- 通知：实时增删改、单击打开、右键菜单删除、缩略图、手动刷新
- 播放器封面：从 `H:\Adminisrator\Music\good` 读（100% 命中，480×480）
- 文件管理：下载/上传不卡 UI、真进度条动画、按钮启用时机

### 待验证（按约定留给用户真机测）
- 投屏画面观感、点击/拖动手感、全屏/置顶
- 切主题时投屏窗口的跟随刷新（2s 内）
- 真机文件下载的进度条实际流畅度

### 今天修的几个"根因型"问题（值得记住的教训）
1. **Kotlin when 分支挂错函数，编译器不报错** — 跨端协议必须端到端验证
2. **PyQt5 跨线程更新 UI 不能用 `QTimer.singleShot`** — 用 `pyqtSignal`
3. **Qt 布局是懒算的** — `processEvents()` 转一次不够
4. **`adb_command` 不传 callback 是同步阻塞的** — 且写死 15s 超时
5. **别凭空造信号名** — 先 `grep "= pyqtSignal"`

## 「阶段三」指什么？—— 待你确认

我这边**没有找到三阶段计划的出处**：
- `a.md`（本文件）只记录了第 1 件事，早就过期
- `save.md` 里有「七阶段功能清单」，其**阶段三= 屏幕媒体**（功能7 投屏 / 功能8 共享摄像头 /
  功能9 电脑播放手机声音），但那是**功能规划表**，不是进度表，而且这三项代码都已存在
- 今天这一系列是「修 bug」为主，没有阶段划分

**请告诉我阶段三具体指什么**（或者指哪份文档/哪次讨论），我再动手。

## 关键文件速查

| 用途 | 路径 |
|------|------|
| 投屏窗口（Qt）+ 音频降采样 | `desktop/live_window.py` |
| 投屏服务（独立进程拉起） | `desktop/mirror_server.py` |
| 控制面板（播放器/通知/启动器） | `desktop/control_panel.py` |
| 封面读本地曲库 | `desktop/media_library.py` |
| 通用封面压缩缓存 | `desktop/media_cover.py` |
| 文件管理 | `desktop/pages/file_manager.py` |
| 主题/标题栏 | `desktop/styles.py` + `desktop/ui/palette.py` |
| 手机端通知监听 | `app/src/main/java/com/phonehub/notificationlistener.kt` |
| 手机端指令路由 | `app/src/main/java/com/phonehub/connectionmanager.kt` |

## 自检清单（回归必跑）

```batch
cd F:\PhoneHub\desktop
for %f in (_smoke_control_panel.py _smoke_media_library.py _smoke_audio_artifact.py _smoke_live_kb.py _smoke_mirror_render.py _smoke_download_nofreeze.py) do @echo %f & "F:\Program Files\python38\python.exe" -u %f
```

Android 侧：`gradle.bat :app:compileDebugKotlin --offline -Pkotlin.compiler.execution.strategy=in-process`
（改 `public.xml` 才需要 `clean assembleDebug`，约 30 分钟）