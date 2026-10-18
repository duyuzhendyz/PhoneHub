# PhoneHub · 副屏测试（SecondScreen）

> 目标：**让手机当电脑的第二块屏幕**。
> 这是一个**独立测试程序**，不碰主程序（PhoneHub 的 Android/桌面端都没改）。
> 跑通、定型之后再考虑并进主程序。

创建：2026-10-10

---

## 一句话原理

```
电脑：ffmpeg gdigrab 抓屏 → 缩放 → JPEG ──HTTP(MJPEG)──▶ 手机
手机：全屏显示画面 ──触摸──▶ POST /api/mouse ──▶ 电脑 SendInput 注入鼠标
```

画面走 **MJPEG**（`multipart/x-mixed-replace`），手机端自己解析这个流、用
`BitmapFactory` 解码 —— 不依赖 WebView 对 MJPEG 的支持，稳。

---

## 目录

```
SecondScreen/
├─ pc/
│  ├─ server.py            # 电脑端服务（Flask，端口 5433）
│  ├─ start_server.bat     # 双击启动
│  ├─ _smoke_test.py       # 无头自测（不需要手机，不真的动鼠标）
│  └─ requirements.txt
├─ android/                # 完整 Android 工程（namespace com.ph.secondscreen）
│  ├─ build_apk.bat        # 双击编译 APK
│  └─ app/src/main/...
├─ install_apk.bat         # 编译好的 APK 一键装到手机
└─ README.md               # 本文件
```

---

## 怎么跑

### 1. 电脑端

双击 `pc\start_server.bat`（或命令行 `python server.py`，用的是系统 Python 3.8）。

看到这两行就成了：

```
[副屏] INFO 副屏服务已启动: http://localhost:5433/  (手机用 /m)
[副屏] INFO 抓屏后端: ffmpeg (D:\...\ffmpeg.exe)
```

先在**电脑浏览器**打开 `http://localhost:5433/` 自测：能看到自己的屏幕、能切显示器，
说明服务没问题。

### 2. 手机端

- 编译：双击 `android\build_apk.bat` → 产物 `android\app\build\outputs\apk\debug\app-debug.apk`
- 安装：双击 `install_apk.bat`（手机要先开「无线调试」，荣耀 9X 是 `adb tcpip 5555`，
  **手机一重启就失效，要重开**）
- 打开「副屏测试」→ 填电脑 IP + 端口 5433 → 开始连接

> 手机和电脑要在同一局域网。本机电脑 IP 用 `ipconfig` 看（之前是 192.168.3.9 / .62）。

### 3. 手机操作说明

| 手势 | 效果 |
|---|---|
| 单指点一下 | 左键单击 |
| 单指按住拖动 | 拖动窗口 / 选择文字（等于鼠标左键按住） |
| 双指上下滑 | 滚轮 |
| 右下角「右键」按钮 | 右键 |
| 返回键 | 回到连接面板（再按一次退出） |

---

## 两种用法：镜像 vs 真·扩展

`server.py` 抓的是**某一块显示器**，用 `/api/screen` 列出来、`/api/monitor` 切换。
这决定了它是"镜像"还是"真副屏"：

### A. 镜像模式（默认，今天就能用）

抓主屏（显示器 1）。手机显示的就是电脑主屏的实时画面，手指还能反过来操控电脑。

**够用**：手机当遥控/看片/看聊天窗口。
**不够**：它不是"多出来的一块桌面"，不能把窗口拖到手机上。

### B. 真·扩展桌面（需要虚拟显示器驱动）

Windows 本身不会凭空多出一块屏，要装一个**虚拟显示器驱动**（Indirect Display Driver），
系统就会多出一块"显示器"；在电脑「显示设置」里把它设成**扩展**，
桌面就真的变宽了，窗口可以拖到手机上。然后在手机 App / 电脑网页里把显示器切成那一块。

> **这台电脑上已经装了 spacedesk**（`F:\spacedesk`）——它自带虚拟显示驱动，
> 是现成的验证途径：先用 spacedesk 把虚拟屏开出来，再在本测试程序的显示器下拉框里
> 选中它，就能看到"扩展桌面"的效果。
> 完全自研的话可以后面再引入开源 VDD（Virtual Display Driver）之类，属于下一步。

---

## 实测性能（这台机器：i5-4210U / 8G / Win10）

| 抓屏后端 | 实测帧率 | 说明 |
|---|---|---|
| **ffmpeg gdigrab**（默认，自动选用） | **稳定 29.6~32.5 fps**（20 秒连续采样） | 1024 宽、q:v 8、约 40~70KB/帧 |
| mss + cv2（纯 Python 兜底） | 约 10 fps | 抓屏 34ms + 编码 30ms |

> 采样命令：`PHONEHUB_SS_ALWAYS=1` 起服务、每 5 秒读一次 `/api/screen` 的 `fps`。
> 注意刚连上时那一小段会虚高（ffmpeg 启动时先吐一批），以稳态为准。

已经排除的更快路子（都在这台机器上试过、**不可用**）：

- `dxcam`（DXGI 桌面复制）：`DXGI_ERROR_UNSUPPORTED` —— 这台机器（双显卡 Optimus）的
  输出适配器不支持桌面复制。
- `ffmpeg ddagrab`：同样的 D3D11 设备不支持。
- `h264_qsv`（Intel 核显硬件编码）：`Error creating a MFX session: -9` —— 驱动没带 MFX runtime。

> 结论：**这台机器的天花板大概就是 30fps / 1024 宽**。要再往上只有两条路：
> ① 换更快的编码（硬件 H.264，但这台机器用不了）；
> ② 换 H.264 软件编码 + 手机端 MediaCodec 硬解（带宽小很多、CPU 也省，
> 但要重做协议和手机端播放器，属于下一阶段）。

---

## 可调参数（环境变量）

| 变量 | 默认 | 说明 |
|---|---|---|
| `PHONEHUB_SS_PORT` | 5433 | 服务端口 |
| `PHONEHUB_SS_BACKEND` | auto | `auto` / `ffmpeg` / `mss` |
| `PHONEHUB_SS_FPS` | 30 | 抓屏目标帧率 |
| `PHONEHUB_SS_WIDTH` | 1024 | 降采样目标宽度（调小=更快更糊） |
| `PHONEHUB_SS_QSCALE` | 8 | ffmpeg 的 `-q:v`（2~31，越小越清晰、越费带宽） |
| `PHONEHUB_SS_QUALITY` | 55 | 仅 mss 后端的 JPEG 质量 |
| `PHONEHUB_SS_MONITOR` | 1 | 默认抓第几块显示器 |
| `PHONEHUB_SS_DRY_RUN` | 0 | =1 时不真的注入鼠标（自测用） |
| `PHONEHUB_SS_ALWAYS` | 0 | =1 时无视有没有人看，一直抓屏（压测用） |

嫌卡就 `set PHONEHUB_SS_WIDTH=800` 再启动。

---

## 自测（不需要手机）

```
cd pc
python _smoke_test.py
```

会起一个临时服务（端口 5533），检查 `/api/screen`、`/api/monitor`、`/api/mouse`、
`/stream`（真的收一段流、验 JPEG 头）、`/frame.jpg`、`/`、`/m`，
结果写到 `pc\_smoke_out.txt`。

---

## 已知限制 / 下一步

- [ ] **不是真扩展桌面**（见上面 B）——需要虚拟显示器驱动。
- [ ] 触摸是"直接触摸"模型：想**只移动指针不点击**做不到（副屏场景下一般不需要）。
- [ ] 键盘输入没做（手机端只有鼠标）。
- [ ] 手机端没做"缩放/平移"（目前只有 fitCenter 完整显示；画面小屏看细节会吃力）。
- [ ] MJPEG 带宽约 1.5~2 MB/s（12~17 Mbps），局域网没问题，走隧道/4G 要压。
- [ ] 电脑端还没做托盘/后台常驻，就是个前台控制台窗口。

---

## 与主程序的关系（还没做，等定型）

主程序要做的话大致是：
- 手机端：`allFuncList` 里把 `FuncInfo("设置", "⚙️", 16)` 换成 `FuncInfo("副屏", …, N)`，
  新增 `page_second_screen.xml` + 页面绑定。
- 电脑端：新增 `pages/second_screen.py`，复用本工程的 `server.py`（照搬即可）。

**以上都还没动**，按用户要求先把这个测试程序跑通。
