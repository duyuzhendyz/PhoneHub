# LiveMap · 功能4「查看手机移动路线图」

按 12 节详细规格重写的**轨迹记录与回放**工程（不是之前的"实时推点"版）。
手机端纯 GPS 采样 → 本地库暂存 → 补传给电脑 → 双端都能看、能删。

> **状态（2026-09-17）**：本工程已**合并进 PhoneHub 主程序**。这里的 `android/` 与 `pc/` 是「源」，
> 主工程里是同步副本。手机端落点为 `app/src/main/java/com/phonehub/livemap/`（4 个 .kt 整包拷入，
> `TrackService` 加了 `import com.phonehub.R`），电脑端落点为 `desktop/livemap/`
> （`livemap_server.py` 由 `pc/map_server.py` 改造为可嵌入：`start_livemap_server/stop_livemap_server`，
> 端口 5678，随 `connection_manager` 生命周期启停）。手机端「移动路线图」页改成了主程序深色 UI 控制台，
> 电脑端「移动路线图」页进页面直接内嵌地图。

## 目录

```
cs_apps/LiveMap/                              # 测试工程（源，独立仍可运行）
├── shared/map.html                 # 电脑端与手机端**共用**的地图页（同一份文件；改完同步到两处）
├── pc/map_server.py                # 电脑端服务：SQLite 分天存储 + 查询/删除 API + 7 天清理（删除接口保留，地图页不再调用）
├── pc/selftest.py                  # 电脑端自检（不接手机，27 项断言）
└── android/                        # 手机端独立 Gradle 工程（包名 com.phonehub.livemap）
    └── app/src/main/java/com/phonehub/livemap/
        ├── TrackService.kt         # 采集前台服务：纯 GPS + 模式判定 + 漂移过滤 + 补传
        ├── TrackDb.kt              # 本地库：轨迹点表 + 查询缓存表
        ├── SyncApi.kt              # HTTP：上传 / 查询（带缓存）/ 删除 / 清空
        ├── MainActivity.kt         # 控制台：地址、起停、状态、查看、清空
        └── TrackViewActivity.kt    # WebView 查看页（注入数据给 map.html）
    └── app/src/main/assets/map.html   # shared/map.html 的副本（改完要同步）

# ↓↓↓ 已同步进主工程（落点） ↓↓↓
#   app/src/main/java/com/phonehub/livemap/   ← 上面 4 个 .kt（TrackService 加 import com.phonehub.R）
#   app/src/main/assets/map.html              ← shared/map.html 副本
#   desktop/livemap/{livemap_server.py, map.html, __init__.py}  ← pc 服务改造为可嵌入
#   desktop/pages/location_map.py             ← 进页面直显地图
#   app/.../mainactivity.kt 第 6 页 getLocationView()           ← 深色 UI 控制台
```

## 一、电脑端

```bash
cd cs_apps/LiveMap/pc
python map_server.py            # 默认 5678，默认监听 0.0.0.0（同局域网设备都能看）
python selftest.py 5699         # 自检：27 项全通过
```

启动时会打印所有可访问地址：

```
本机访问     http://127.0.0.1:5678/
局域网访问   http://192.168.3.9:5678/    ← 同一 WiFi/网线的任何设备都能打开
自检        局域网地址可连通（防火墙已放行）
```

浏览器打开 `http://127.0.0.1:5678/`。

### 开放给同局域网的其他设备（默认已开放）

服务默认绑 `0.0.0.0`，所以**同一 WiFi / 同一网段的手机、平板、另一台电脑**直接在浏览器里
输 `http://<电脑IP>:5678/` 就能看，不用装任何东西、不用登录（可访问地址在启动日志里也列了）。

| 选项 | 说明 |
|---|---|
| （默认） | 监听所有网卡，局域网开放 |
| `--local` | 只监听 `127.0.0.1`，别的设备访问不到 |
| `--host=<IP>` | 只监听某块网卡 |
| `--read-only` | 只读模式：局域网其他设备只能看，**不能删/改数据**（本机不受限） |

打不开多半是 Windows 防火墙拦了，管理员权限执行一次（启动日志里也会给这条命令）：

```bat
netsh advfirewall firewall add rule name="LiveMap 5678" dir=in action=allow protocol=TCP localport=5678
```

启动时会**自检**（自己连一遍局域网地址），连不上就把上面那条命令打印出来。
页面**默认开启「自动刷新」**（15 秒一次，适合把电脑当大屏挂着看），点一下按钮可关闭；
刷新时**保留你当前的视野**，不会把你拖好的位置拽回全览。

**存储**：`pc/data/livemap.db`，**按天分表** `pts_YYYYMMDD`（分表依据是电脑接收时间，
规避手机时间被篡改）。启动时 + 每 6 小时清理一次，**按天整表 DROP**，只留最近 7 天。

### 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/push` | `{"device":"...","points":[{id,lat,lng,t,speed,accuracy,net,mode},...]}` |
| GET | `/api/track` | `?range=today\|yesterday\|7d` 或 `?start=<ms>&end=<ms>` |
| GET | `/api/days` | 有数据的日期列表 |
| POST | `/api/delete` | `{"ids":[...]}` 单条/批量删除（地图页已不再调用，供脚本/手机端「清空全部」按钮使用） |
| POST | `/api/clear` | 清空全部（同上：地图页不再调用，手机 App 的「清空全部轨迹」按钮仍在用） |
| GET | `/api/status` | 库路径、天数、点数 |
| GET | `/` | 地图页 |

点字段：`id / t(手机采样ms) / recv(电脑接收ms) / lat / lng / speed / accuracy / net / mode / low`。
`low=1` 表示 accuracy > 100m（只标记不丢）；`net=0` 表示手机当时无网（离线存的点）。

### Cloudflare 内网穿透（规格六）

```bash
cloudflared tunnel --url http://127.0.0.1:5678
# 拿到 https://xxxx.trycloudflare.com，填到手机端的「电脑端地址」里
```

电脑端只存数据，不做任何中转转发。

## 二、手机端

```bash
cd cs_apps/LiveMap/android
<gradle-8.9>/bin/gradle assembleDebug --no-daemon --console=plain --offline
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

界面四块：电脑端地址 → 「开始记录」→ 查看轨迹（今天/昨天/最近7天/自定义）→ 状态。

**采集规则（`TrackService.kt`）**

| 规格 | 实现 |
|---|---|
| 定位源 | 只用 `LocationManager.GPS_PROVIDER`，不联网也能出经纬度（不用 Fused，避免混入网络定位） |
| 采样频率 | 移动 3 秒 / 静止 1 分钟；模式一变就重设 `minTime`（这是**定位**频率，不是记点频率，见「最小位移」） |
| 移动判定 | 速度 = 位移 ÷ 间隔，**连续 2 次 > 0.5 m/s** 才切移动 |
| 静止判定 | **连续 3 次 < 0.3 m/s** 才切静止 |
| 中间地带 | 0.3~0.5 m/s 维持当前模式，计数器清零（防红灯误判） |
| 漂移过滤 | 单段 > 500 km/min（≈8333 m/s）整点丢弃，且不更新参照点 |
| 最小位移 | 离**上一个已记录的点** ≤ 50 m 的定位**不落库、不上传**（`MIN_DIST_M` 可调） |
| 精度 | accuracy > 100 m 只打 `low` 标记，不丢点 |
| 无网 | 点落本地库，`net=0`；有网自动补传（也可手动「立即补传」），按时间戳升序，成功后删本地点 |
| 无 GPS | 长时间没信号就不记，恢复后从恢复点继续连 |

**查看（`TrackViewActivity.kt`）**：手机端用 WebView 加载与电脑端**同一份** `map.html`，
数据经 `PhoneHub.query()` 注入 —— 命中本地缓存（7 天有效）就不请求电脑，
点「刷新」走 `queryFresh()` 强制重拉。轻点或长按某个点＝弹出该点详情
（时间、坐标、速度、精度、有/无信号、电脑接收时间）。

> **地图页不再提供删除/清空入口**：多选、删除选中、清空全部按钮，以及「长按＝删除该点」
> 都已移除（`TrackViewActivity` 里对应的 `deleteIds` / `clearAll` 桥接也一并删掉）。
> 想清数据请用手机 App 主界面的「清空全部轨迹」按钮，或直接调电脑端 `/api/clear`。

## 三、地图页（`shared/map.html`）

- **零外部依赖**：不引 Leaflet、不引 CDN 的 JS/CSS。Canvas 自绘 + 自己算 XYZ 瓦片
  （高德底图），瓦片取不到时**自动降级**成经纬网格 + 比例尺，不会再出现一片全黑。
- GPS 是 WGS84、高德底图是 GCJ-02，页面内置 `WGS84→GCJ-02` 转换后绘制（境外不转换）。
- 轨迹按时间连成线：**无信号路段灰色虚线**，正常段绿色实线；起点绿、终点红；
  精度 > 100m 的点画成橙圈。
- 顶部：今天 / 昨天 / 最近7天 / 自定义时间段 + 刷新 / 自动刷新；底部统计：点数、里程、
  起止时间、无信号点数、精度差点数、数据来自「电脑端」还是「手机缓存」。
  轻点或长按某个点看详情。**页面不提供任何删除/清空操作**（只读查看）。
- 渲染细节（修过的坑）：所有重绘走 `requestAnimationFrame` 合并，一帧只画一次；
  拖拽是「中心世界坐标平移 -位移」，缩放要先把锚点换算成经纬度、再在**同一尺度**下求差，
  两者都保证光标下的地理点不漂；瓦片并发有上限且用完即减，没到位时拿祖先瓦片放大兜底，
  不会越拖越空。回归测试见 `pc/check_render.js`。
- **手机端交互**：
  - 点击不出现蓝框：页面里 `* / html,body / button / canvas` 全部
    `-webkit-tap-highlight-color:transparent`、`outline:none`、`user-select:none`、
    `-webkit-touch-callout:none`；`contextmenu` 与画布上的 `selectstart` 也被拦掉
    （长按菜单和系统选中框同样是一圈蓝框的来源）。`TrackViewActivity` 里再关掉
    WebView 的滚动条与边缘发光（`OVER_SCROLL_NEVER`），并 `setSupportZoom(false)`，
    把缩放完全交给页面 Canvas，避免 WebView 自己再缩一次整页造成拉扯。
  - **双指捏合缩放 + 移动**：`onDown/onMove/onUp` 统一入口 + 一张 `pointers` 表，
    两根手指时按「手势基准」做相似变换——缩放取 `两指距离 / 基准距离`，平移让
    **基准中点下的那个地理点**始终落在当前两指中点。因为每次都从基准重算（而不是
    逐帧累加增量），无论先动哪根手指、中途怎么变，都不会累积误差。
    松开一根后自动拿剩下那根当新的拖拽基准，不会跳一下，也不会被误判成点击。
  - 老 WebView（没有 `PointerEvent`）自动退化为 `TouchEvent`，逻辑同一份。

## 四、验证记录

- 2026-09-15：`pc/selftest.py` **27 项全通过**（漂移丢弃、无网标记、低精度标记、
  升序、单条/批量删、时间段查询、跨天分表、过期整表清理、清空、局域网开放与只读来源判断、
  页面无外链资源）。
- 2026-09-16：`pc/check_render.js` **21 项全通过**（node + DOM stub 真跑页面 JS）：
  拖拽锚点偏移 0 米、连续拖拽 0 米、反复缩放锚点 0 米、自动刷新不抢视野、
  瓦片并发有上限且缓存有上限；双指捏合 7 项（张开=放大 1 级、中点不漂、
  整体平移中点跟着走、只动一根时另一根下的地理点不动、松一根后单指续拖不跳变、
  指针表收干净、事件分支绑定正确）；另加 1 项断言页面源码里**不再出现**
  `doDelete/doClear/multiBtn/delSelBtn/clearBtn/chosen/api\/delete/api\/clear` 等删除残留。
  `node check_render.js --touch` 再跑一遍 **24 项全通过**，覆盖老 WebView 的
  TouchEvent 兜底分支（含真·touch 事件驱动的捏合）。
- 2026-09-15：页面 JS `node --check` 通过；投影往返误差 `1.4e-14` 度，
  WGS84→GCJ02 潍坊偏移 525 米（合理），境外东京不偏移。
- 2026-09-15：`assembleDebug` BUILD SUCCESSFUL（0 warning / 0 error），APK 857 KB；
  包内 `assets/map.html` 已确认含捏合代码与无蓝框样式、且不含分享按钮。

## 五、已知取舍

- 采样成功并补传成功后，**本地点会删掉**（规格五要求）；所以手机端离线查看靠的是
  查询缓存，不是本地轨迹库。想让离线也能看最近的原始点，把 `uploadNow()` 里
  `db.deleteIds(okIds)` 改成标记 `uploaded=1` 即可。
- 「今天 / 最近7天」的缓存 key 精确到天（因为结束时间一直在涨），
  要看最新点请点地图页右上角「刷新」（强制走网络）。
- 加了「最小位移 50m」之后，**静止不动基本不记点**（GPS 抖动在一个 50m 圈内会被全部跳过），
  所以不再有「停车一晚 1440 点」的问题。副作用是轨迹被稀释成「每 50m 一个点」：
  走路 1.4m/s 大约 36 秒一个点，开车 60km/h 大约 3 秒一个点。想更密就把
  `TrackService.MIN_DIST_M` 调小（设 0 = 不过滤，回到每帧都记）。
- 注意**漂移阈值仍按规格写的 500 km/min（≈8333 m/s）**，非常宽松；现实里 GPS 偶尔跳
  几百米到几公里是不会被它拦下的（会被当正常移动记进来）。想收紧就把 `DRIFT_MPS`
  改小，比如 `100 * 1000.0 / 3600.0`（≈100 km/h 的位移速度上限）。
