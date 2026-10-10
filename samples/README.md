# 工具箱 · 应用开发说明（`.ptim` + `window.DyuzNative`）

这份是写 `.ptim` 应用时对着看的速查表。需求原文在仓库根目录 `news.md`，本文件只补充**实现细节**。

## 1. 打包

```
example.ptim            ← 本质是 ZIP 改后缀
│  manifest.json        ← 必须在**压缩包根目录**
├─images/
│      main.png
└─main/
        index.html      ← manifest.entry 指向这里
        settings.html   ← manifest.settings 指向这里（可选）
        app.js / app.css / ...
```

打包（本仓库自带脚本）：

```
cd samples
python pack_ptim.py example_app example.ptim
```

## 2. `manifest.json`

必填：`id`（形如 `P.{自定义}.model`，中间段可以再带点）、`name`、`version`、`entry`。
其余字段与 `news.md` §5 一致。**本实现新增一个可选字段**：

| 字段 | 必填 | 说明 |
|---|---|---|
| `settings` | 否 | 应用**自己**的设置页（相对安装目录，如 `main/settings.html`）。工具箱主界面长按应用 →「设置」会直接打开它。**不写这个字段**（或写的文件在包里不存在）时，点「设置」会提示「该应用没有设置页」。 |

`permissions` 只能从 `news.md` §6 的 34 条白名单里选，写了白名单外的**校验阶段就拒绝安装**。

## 3. JS Bridge

全局对象 `window.DyuzNative`，所有方法都是 **Promise**，可以直接 `await`。
失败时 Promise reject，`e.message` 是给人看的中文说明（没有错误码）。

```js
try {
  const r = await DyuzNative.clipboard.read();
  console.log(r.text);
} catch (e) {
  console.log('失败：' + e.message);
}
```

**调用未在 `manifest.json` 里声明的能力会弹窗提示，并 reject。**
页面隐藏时，未列入 `keepRun` 的能力会自动停掉（传感器、活动识别、录音都会停）。

### 3.1 传感器

```js
await DyuzNative.sensor.start('accelerometer', { interval: 200 });  // 采样间隔 ms，默认 100
const off = DyuzNative.sensor.on('accelerometer', d => console.log(d.x, d.y, d.z));
await DyuzNative.sensor.stop('accelerometer');
off();   // 取消订阅
```

可用名称：`accelerometer` `gyroscope` `magnetic` `light` `proximity` `pressure`
`humidity` `temperature` `gravity` `step` `rotation`。

### 3.2 应用间通信

```js
await DyuzNative.apps.requestPermission('P.dyuz.other.model');   // 首次弹窗授权，之后永久有效
const r = await DyuzNative.apps.send('P.dyuz.other.model', 'actionName', { hello: 'world' });
// r.delivered === false 表示目标没在运行，消息已排队，等它下次打开时补投
DyuzNative.apps.onMessage(({ from, action, data }) => console.log(from, action, data));
```

> ⚠️ 目标应用**不在运行**时是「排队补投」，不是常驻后台接收。

### 3.3 其余能力

| 调用 | 返回 | 说明 |
|---|---|---|
| `DyuzNative.toast(msg)` | `{ok}` | |
| `DyuzNative.log(msg, level?)` | `{ok}` | 写进 `filesDir/logs/`（保留 2 天） |
| `DyuzNative.clipboard.read()` | `{text}` | |
| `DyuzNative.clipboard.write(text)` | `{ok}` | |
| `DyuzNative.network({url, method, headers, body})` | `{status, body}` | 原生发 HTTP，绕过页面 CORS |
| `DyuzNative.file.list(path)` | `{files:[{name,isDir,size}]}` | 只能操作本应用数据目录 |
| `DyuzNative.file.read(path)` | `{text}` | 同上 |
| `DyuzNative.file.write(path, text)` | `{ok}` | 同上 |
| `DyuzNative.file.remove(path)` | `{ok}` | 同上 |
| `DyuzNative.location()` | `{latitude,longitude,accuracy,time}` | 需要定位权限 |
| `DyuzNative.camera({facing})` | `{path,size}` | 拍照存 JPEG，`facing`: `back`/`front` |
| `DyuzNative.microphone.start()` | `{recording,path}` | 录 AAC(.m4a) |
| `DyuzNative.microphone.stop()` | `{path,size}` | |
| `DyuzNative.notification({title,text})` | `{ok}` | |
| `DyuzNative.foregroundService.start({title,text})` | `{ok}` | |
| `DyuzNative.mediaProjection()` | `{granted,width,height,densityDpi}` | 弹系统屏幕录制授权框 |
| `DyuzNative.mediaProjection.capture()` | `{path,width,height}` | 抓一帧存 PNG（需先授权） |
| `DyuzNative.mediaProjection.stop()` | `{ok}` | 丢弃授权 |
| `DyuzNative.overlay(true)` | `{granted}` | 传 `true` 会跳系统设置页 |
| `DyuzNative.notificationListener(true)` | `{enabled}` | 传 `true` 会跳系统设置页 |
| `DyuzNative.accessibility(true)` | `{enabled}` | 传 `true` 会跳系统设置页 |
| `DyuzNative.phoneState()` | `{networkOperatorName,simOperatorName,networkCountryIso,phoneType}` | |
| `DyuzNative.callPhone(number)` | `{ok}` | |
| `DyuzNative.activityRecognition()` | `{type,confidence,stdDev}` | `type` 只有 `still`/`moving`，见下 |
| `DyuzNative.activityRecognition.start()` | `{ok}` | 每秒推一次事件 |
| `DyuzNative.activityRecognition.on(fn)` | 取消订阅函数 | 事件名 `change` |
| `DyuzNative.activityRecognition.stop()` | `{ok}` | |
| `DyuzNative.installApk(path)` | `{ok}` | 拉起系统安装器 |
| `DyuzNative.deletePackages(pkg)` | `{ok}` | 拉起系统卸载确认 |
| `DyuzNative.bootCompleted()` | `{supported}` | |
| `DyuzNative.queryAllPackages()` | `{apps:[{packageName,label,system}]}` | |
| `DyuzNative.exactAlarm(true)` | `{granted}` | 传 `true` 会跳系统设置页 |
| `DyuzNative.wakeLock.acquire()` | `{ok}` | 最长 10 分钟，防应用忘释放 |
| `DyuzNative.wakeLock.release()` | `{ok}` | |

### 3.4 已知限制

- **`activityRecognition` 不是官方 Activity Recognition API**：宿主没有集成 Google Play 服务
  （那要新增 `play-services-location` 依赖）。这里用加速度计模长的波动做粗粒度推断，
  只能区分 `still` / `moving`。
- **`mediaProjection` 只提供「授权 + 抓一帧」**，不做连续取流。要实时画面得应用自己想办法。
- **`camera` 只拍照**，不做预览流；`microphone` 一次只能录一路。
- 每个应用**独立 localStorage**、独立数据目录，**禁止跨应用访问文件**。

## 4. 目录（手机上）

| 用途 | 路径 |
|---|---|
| 应用安装文件 | `Android/data/com.phonehub/files/apps/<id>/` |
| 应用数据（`file.*` 只能动这里） | `Android/data/com.phonehub/files/appdata/<id>/` |
| 应用 WebView 数据（含 localStorage） | `Android/data/com.phonehub/files/webview/<id>/` |
| 日志 | `/data/data/com.phonehub/files/logs/`（`adb shell` 可拉） |

覆盖更新同 `id` 时**只重建安装目录**，`appdata/` 与 `webview/` 不动 → 用户数据保留。
卸载时三个目录一起删。
