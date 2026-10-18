# PhoneHub · 真副屏（VirtualDisplay）

> **把手机变成电脑多出来的一块显示器**（扩展桌面，不是镜像）。
> 这是 `cs_apps` 下的独立测试程序，**没碰主程序**。
>
> 上一个 `cs_apps/SecondScreen` 做的是**镜像**（抓主屏给手机看）——那不算副屏，作废保留。
> 本程序才是要的东西：电脑桌面**真的变宽**，窗口能拖到手机上。

创建：2026-10-10

---

## 为什么需要驱动

Windows 不会凭空多出一块屏。要"多一块显示器"，只能靠 **IDD（Indirect Display Driver）**
虚拟显示器驱动 —— spacedesk 也是自带一个这样的驱动。

本程序自带 **Virtual Display Driver (VDD)**（开源，微软签名，IddCx 1.2）：
- 版本 `25.7.23`，x64，`UmdfExtensions = IddCx0102`
- **Win10 19045 可用**（和这台机器上已有的向日葵 `OrayIddDriver` 同为 IddCx 1.2）
- 来源：`github.com/VirtualDrivers/Virtual-Display-Driver`（本目录 `driver/` 已带安装包）

> 这台机器上还装着一个**孤儿**的 Oray 虚拟显示驱动（向日葵卸载后残留，没有配套软件
> 去驱动它，所以那 10 个虚拟屏槽位一直是空的）。本程序不用它。

---

## 三步走

### 1. 装驱动（管理员，一次性）

双击 **`install_vdd.bat`**（会自己请求提权）。脚本做四件事：
1. 把驱动签名证书导进本机 `Root` / `TrustedPublisher`
2. `nefconc install MttVDD.inf Root\MttVDD` 安装驱动（返回 3010 = 成功但需重启，不是失败）
3. 写默认配置 `C:\VirtualDisplayDriver\vdd_settings.xml`
4. 检查设备是否出现，并把设备标成**开机禁用**（安全网，见下面「风险与恢复」）

> ⚠️ **装完必须重启一次**，否则会出现「物理屏被虚拟屏顶掉」的情况
> （这台机器实测过，见文末）。

**重启后**先双击 **`enable_vdd.bat`** 启用驱动。

**当前复制测试**（先不扩展）：已把 `C:\VirtualDisplayDriver\vdd_settings.xml` 的 `<count>` 设为 2，
VDD 重启后运行 `DisplaySwitch.exe /clone`。Windows 会把两路 VDD 输出折叠成同一逻辑桌面；
不要选「扩展」。若以后要测真扩展，再在「显示设置」改成「扩展这些显示器」。

> ⚠️ 当前系统仍把实体内屏 `DISPLAY\\LGD043D` 标成「已断开连接」。因此此轮复制是**VDD 虚拟输出 ↔ VDD 虚拟输出**，
> 还不是实体内屏 ↔ 虚拟屏。手机帧流已证实和 PC 桌面图像一致，硬件内屏重新接回还没解决。

### 2. 起电脑端服务

双击 **`pc\start_server.bat`**（或 `python server.py`）。正常输出：

```
[真副屏] INFO 真副屏服务已启动: http://localhost:5433/  (手机用 /m)
[真副屏] INFO 虚拟显示器驱动: Virtual Display Driver
[真副屏] INFO 开始抓屏: 显示器 #2 Virtual Display Driver 1920x1080 @(1366,0) (虚拟屏)
```

先在**电脑浏览器**打开 `http://localhost:5433/` 自测：
- 顶部能选显示器（虚拟屏会标 `[虚拟]`）
- 下面一排能改**虚拟屏数量 / 分辨率 / 刷新率** → 「写入配置并重启驱动」

### 3. 手机端

- 编译：双击 `android\build_apk.bat` → `android\app\build\outputs\apk\debug\app-debug.apk`
- 安装：双击 `install_apk.bat`（手机要先开「无线调试」）
- 打开「真副屏」→ 填电脑 IP + 端口 **5433** → 开始连接

| 手势 | 效果 |
|---|---|
| 单指点一下 | 左键单击 |
| 单指按住拖动 | 拖动窗口 / 选择文字 |
| 双指上下滑 | 滚轮 |
| 右下角「右键」 | 右键 |
| 返回键 | 回到连接面板 |

### 当前复制模式实测（2026-10-11）

用户要求先试「复制」而不是扩展。我把 VDD 配置数量设为 **2 块虚拟输出**，备份原配置在
`before_clone_test_vdd_settings.xml`，然后执行 Windows **DisplaySwitch `/clone`**：

- PnP 枚举到 **2 个已启动的 VDD monitor**（MTT1337 UID256 / UID257）；Windows 复制拓扑当前只有一个逻辑桌面源，
  复设 `/clone` 后现为 `\\.\DISPLAY20` = **1366×768 PRIMARY**（初次试设曾落到 800×600）。
- 电脑端 ffmpeg 抓帧：**1280×960，32.9 fps**。
- 手机 App 通过 `192.168.3.62:5433` 接入；服务端同时看到本地查看器 + 手机共 **2 个 MJPEG 客户端**。
- 手机截图与 PC 最新 JPEG 对齐比较：RGB 平均绝对误差 **4.3/255**，画面同步正常。
- 自动化流程：`pc\\_phone_e2e.py`（会 force-stop/relaunch 自家 App、点其连接按钮，鼠标注入设为 DRY_RUN；不操作其它 App）。

**重要限制：这次复制的是 VDD 的两路虚拟输出，不是笔记本内屏。** 当前系统仍把实体内屏
`DISPLAY\\LGD043D` 报为「已断开连接」；Intel/NVIDIA 设备本身状态均为「已启动」，所以目前证据指向
**显示拓扑/内屏路径没接回**，不能据此说显卡硬件坏了。手机画面传输链路已实测通过，但实体内屏参与复制还未通过验证。

---

## 目录

```
VirtualDisplay/
├─ install_vdd.bat / install_vdd.ps1     # 装虚拟显示器驱动（管理员，装完需重启）
├─ enable_vdd.bat                        # 重启后启用虚拟屏（清掉开机禁用标记）
├─ disable_vdd.bat                       # 出问题时的恢复脚本
├─ uninstall_vdd.bat                     # 卸驱动
├─ install_apk.bat                       # 装手机 App
├─ driver/
│  ├─ VirtualDisplayDriver/              # MttVDD.inf / MttVDD.dll / mttvdd.cat / vdd_settings.xml
│  └─ nefcon/x64/nefconc.exe             # Nefarius 驱动安装器（原始 zip 已删）
├─ pc/
│  ├─ server.py                          # 抓虚拟屏 → MJPEG → 手机；含虚拟屏控制接口
│  ├─ start_server.bat
│  ├─ _smoke_test.py                     # 无头自测（不连手机）
│  └─ _phone_e2e.py                      # 真机 + PC 联测（ADB，当前复制拓扑用）
└─ android/                              # com.ph.virtualdisplay（完整 Gradle 工程）
```

---

## 服务端接口

| 路由 | 作用 |
|---|---|
| `GET /` | 电脑端自测页（选显示器 + 虚拟屏配置） |
| `GET /m` | 手机端全屏页（浏览器也能用） |
| `GET /stream` | MJPEG 流 |
| `GET /frame.jpg` | 最新一帧 JPEG |
| `GET /api/screen` | 显示器列表（含 `virtual` 标记）+ 帧率/后端/观看数 |
| `POST /api/monitor` | `{"index":2}` 切显示器；`0` = 自动挑虚拟屏 |
| `POST /api/mouse` | `{"x","y","op","delta"}`，op = move/click/down/up/right/wheel |
| `GET /api/cursor` | 真实鼠标位置（相对当前抓的那块屏，归一化） |
| `GET /api/vdisplay` | 驱动状态 / 虚拟屏列表 / 当前 vdd_settings.xml |
| `POST /api/vdisplay` | `{"count":1,"width":1920,"height":1080,"refresh":60,"restart":true}` → 写配置 + 重启设备 |

### 关键实现点

- **自动挑虚拟屏**：显示器名字里带 `virtual / idd / indirect / mtt / oray / spacedesk / parsec`
  就算虚拟屏，默认抓它；也可以显式指定 index 或填 `0` 回到自动。
- **显示器枚举自己写**（ctypes `EnumDisplayMonitors` + `EnumDisplayDevicesW`），
  这样能拿到**名字**——mss 只给矩形，认不出哪块是虚拟屏。
- **鼠标注入按整个虚拟桌面映射**（`MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK`），
  所以点在手机上，指针就落在**那块虚拟屏**上，不会跑到主屏。
- **改配置要重启设备**：驱动只在启动时读 `vdd_settings.xml`，
  所以 `POST /api/vdisplay` 会写文件 + `pnputil /restart-device`。

---

## 抓屏性能（这台机器：i5-4210U / 8G / Win10）

| 后端 | 实测 |
|---|---|
| **ffmpeg gdigrab**（默认） | **稳定 ~30 fps**（1280 宽，q:v 8） |
| mss + cv2（兜底） | ~10 fps |

这台机器上不可用的快路子（都实测过）：`dxcam` / ffmpeg `ddagrab`
（`DXGI_ERROR_UNSUPPORTED`，双显卡 Optimus 不支持桌面复制）、`h264_qsv`（驱动没带 MFX runtime）。

---

## 环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `PHONEHUB_VD_PORT` | 5433 | 端口 |
| `PHONEHUB_VD_MONITOR` | 0 | 抓第几块屏；`0` = 自动挑虚拟屏 |
| `PHONEHUB_VD_WIDTH` | 1280 | 降采样目标宽度 |
| `PHONEHUB_VD_FPS` | 30 | 目标帧率 |
| `PHONEHUB_VD_QSCALE` | 8 | ffmpeg `-q:v`（2~31，越小越清晰） |
| `PHONEHUB_VD_BACKEND` | auto | `auto` / `ffmpeg` / `mss` |
| `PHONEHUB_VD_SETTINGS` | `C:\VirtualDisplayDriver\vdd_settings.xml` | 配置文件位置 |
| `PHONEHUB_VD_DRY_RUN` | 0 | =1 不真注入鼠标（自测用） |
| `PHONEHUB_VD_ALWAYS` | 0 | =1 无视有没有人看一直抓屏（压测用） |

---

## 自测

### 电脑服务接口自测（不用手机）

```
cd pc
python _smoke_test.py
```
结果写 `pc\_smoke_out.txt`。（会用一个临时配置文件，不动真实的 vdd_settings.xml）

### 真机复制模式联测（会重启本测试 App）

前提：VDD 配置 `<count>2</count>`，Windows 执行过 `DisplaySwitch.exe /clone`；
手机 App 已安装且保存了电脑 IP + 5433；先关闭另一个占用 5433 的 `server.py`。

```
cd pc
python _phone_e2e.py
```

脚本临时启动服务（鼠标注入 `DRY_RUN=1`），重启「真副屏」App 并点连接按钮，检查手机是否连上 MJPEG，
再比较手机截图与 PC 最近一帧；结束后会清理测试服务及 ffmpeg 子进程。结果写 `pc\_phone_e2e.txt`。

本机 2026-10-11 复制测试结果：2 个 VDD monitor PnP 设备已启动、Windows 折叠为一个 **800×600** 逻辑桌面；
PC 抓屏 1280×960 @ **32.9 fps**；手机连接成功（本地 viewer + 手机共 2 客户端），
手机与 PC 图像 MAE **4.3/255**。鼠标注入未测（DRY_RUN）。

---

## ⚠️ 风险与恢复（**这台机器上真踩到了**）

### 实际发生的事（2026-10-10 安装记录）

装完驱动后 nefcon 返回 **3010**（= 装成功了，但**必须重启才生效**）。
当时没重启，结果：

```
活动显示器数 = 1
  #1 \\.\DISPLAY14  800x600 @(0,0) PRIMARY   ← 虚拟屏把物理屏顶掉了
```

物理屏（`\\.\DISPLAY1` Intel）的 StateFlags 从 `0x5` 变成 `0x0`（脱离桌面），
**整台电脑只剩那块 800×600 的虚拟屏**。

试过但**没用**的救法（都在这台机器上试过）：

| 尝试 | 结果 |
|---|---|
| `SetDisplayConfig(SDC_TOPOLOGY_EXTEND \| SDC_APPLY)` | 31 (ERROR_GEN_FAILURE) |
| `SetDisplayConfig(... \| SDC_SAVE_TO_DATABASE)` | 87 (ERROR_INVALID_PARAMETER) |
| `QueryDisplayConfig` | 87（结构体尺寸都对：PATH=72/MODE=64/SRC=20/TGT=48，仍失败） |
| `DisplaySwitch.exe /extend` `/internal` | 无效，仍只有虚拟屏 |
| `pnputil /disable-device` `/restart-device` | 「设备正在等待系统重新启动」——被挂起的安装挡住 |
| `ChangeDisplaySettingsExW("\\.\DISPLAY1", 1366x768)` | -2 (DISP_CHANGE_BADMODE) |

**结论：设备处于「等待重启」状态时，显示子系统是半坏的，什么都修不动。**

### ✅ 但是找到了不用重启的逃生门

```bat
pnputil /remove-device "ROOT\DISPLAY\0001"
```

**`remove-device` 不受「设备正在等待系统重新启动」的限制**（`disable-device` 会被挡），
删掉设备节点后**物理屏立刻回来**（实测 `\\.\DISPLAY1` 马上恢复成 1366×768 PRIMARY）。
VDD 要是再抢主屏，直接跑这一条就行。

想再把设备建回来（驱动已装好时不用重装）：

```bat
nefconc --create-device-node --hardware-id Root\MttVDD --class-name Display ^
        --class-guid {4D36E968-E325-11CE-BFC1-08002BE10318}
```

（建完节点**驱动绑定仍需重启**。）

### 所以现在的安全网

`install_vdd.ps1` 装完后，已经把设备标成**开机禁用**：

```
HKLM\SYSTEM\CurrentControlSet\Enum\ROOT\DISPLAY\0001\ConfigFlags = 1
```

这样**重启后虚拟屏一定不会抢主屏**，物理屏必然回来。
之后想启用，双击 `enable_vdd.bat`（会把 ConfigFlags 清 0 并 enable 设备）。

### 出问题时的恢复顺序

1. **先按 `Win + P`** → 选「仅电脑屏幕」/「扩展」
2. 跑 **`disable_vdd.bat`**（标记开机禁用 + 禁用设备 + 拉回 internal）
3. 还不行就**重启**（已标记开机禁用，重启一定安全）
4. 彻底不要了：**`uninstall_vdd.bat`**，或安全模式里设备管理器卸载

> 官方 README 也警告：**装/卸大版本显卡驱动前先卸 VDD**，否则可能出现显示优先级错乱 / 开机黑屏。
> 进安全模式：强制关机 2~3 次 → 疑难解答 → 高级选项 → 启动设置 → 重启 → F4。

### 教训（写下来别再犯）

- **驱动装完必须立刻重启再验证**，不要在一个"挂起安装"的系统上反复折腾显示拓扑。
- nefcon 的 **3010 不是失败**（脚本已改成接受 0 和 3010）。
- 装之前就该先把 `ConfigFlags=1` 的安全网准备好。

---

## 还没做的

- [ ] 手机端只做了鼠标，没有键盘输入
- [ ] 手机端不能缩放/平移（只有 fitCenter 完整显示）
- [ ] 没有托盘/后台常驻，电脑端就是个控制台窗口
- [ ] 没做音频（副屏一般不需要）
- [ ] 定型后才考虑并进主程序：手机端 `allFuncList` 里
      `FuncInfo("设置","⚙️",16)` → `FuncInfo("副屏", …)`，电脑端加 `pages/virtual_display.py`
