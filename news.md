# 工具箱（Toolbox）需求文档

版本：v1.2  
作者：Dyuz  
平台：Android  
宿主版本：versionName 2.0 / versionCode 2  
SDK：minSdk 24 / targetSdk 36 / compileSdk 36

---

## 0. 项目铁律

1. **默认不跑构建/编译**。不自行 `build`、不自行 `install`。需要构建时由 Dyuz 明确说。
2. **改权限要同步提升 `PERM_REQUEST_VERSION`**。当前 `= 2`。以后每加一条新权限，+1，否则升级安装保留数据的老用户申请不到。
3. **术语统一**：通过 `.ptim` 导入的功能模块，一律叫 **“应用”**。
4. **顶部栏、底部栏是宿主已有的固定内容，工具箱不往里放任何东西**。工具箱所有 UI 都在内容区，用浮动按钮。

---

## 1. 背景与目标

当前每添加一个新功能都要重新打包 APK，效率低。  
做一个“工具箱”宿主 APK，后续新增功能以“应用”形式通过 `.ptim` 文件导入，无需重新打包即可使用。

**术语：**

- **应用**：通过 `.ptim` 导入的功能模块。
- **宿主**：工具箱 APK 本体。
- **`.ptim`**：本质是 ZIP 改后缀，灵感来自 "PhoneHub tool install model"。

**成功标准：**

- 导入 `.ptim` 后，主界面出现该应用，可点击进入运行。
- 全过程无需重新打包 APK。
- 应用可调用宿主已预授权的原生能力。

---

## 2. 范围

**做：**

- 工具箱主界面（列表 / 大图标）。
- `.ptim` 导入、校验、解压、安装、更新、卸载、禁用、搜索、排序、详情。
- WebView 运行 HTML/CSS/JS 应用。
- JS Bridge 暴露原生能力。
- 应用间通信（首次授权，永久有效）。
- 错误日志本地保存，仅查看，adb 可获取。

**不做：**

- iOS。
- 在线下载 `.ptim`、应用市场、远程更新。
- 应用签名校验（自己用）。
- 埋点、在线统计、崩溃上报。
- 多语言、暗色模式、横竖屏复杂适配。
- Android 权限动态新增（必须宿主打包时预声明）。
- 蓝牙、NFC、震动（宿主不补声明）。
- 顶部栏、底部栏内容（宿主已有固定内容，工具箱不碰）。

---

## 3. 主界面

进入工具箱后的界面。顶部栏和底部栏由宿主已有内容占据，工具箱**不修改、不叠加、不往里放任何东西**。工具箱的所有控件都放在**内容区**，以浮动按钮形式呈现。

```
--------------------------------
|                                |   顶部栏（宿主已有固定内容，工具箱不碰）
|--------------------------------|
|                                |
|                       [🔍] [☰] |   内容区右上角：搜索、视图切换 {2}
|                                |
|         应用列表 / 大图标        |
|                                |
|                                |
|                            [+] |   内容区右下角：添加应用 {1}
|--------------------------------|
|                                |   底部栏（宿主已有固定内容，工具箱不碰）
--------------------------------
```

**内容区浮动控件：**

- `{1}` 添加应用：内容区**右下角**浮动按钮（FAB）。
  - 点击进入系统文件选择器，选 `.ptim`。
- `{2}` 视图切换：内容区**右上角**浮动按钮。
  - 只显示符号，不显示文字。
  - 当前为大图标视图时显示 `☰`，点击切列表。
  - 当前为列表视图时显示 `▦`，点击切大图标。
  - 点击立刻切换，带渐显动画。
- 搜索：内容区右上角浮动按钮，位于 `{2}` 左侧。
  - 点击展开搜索栏，按应用名和描述搜索。
  - 搜索栏内右侧带排序入口。
- 排序：搜索栏展开时，搜索栏右侧显示排序按钮。
  - 字段：名称、安装时间、最近使用。

**默认状态：**

- 默认视图：大图标。
- 记住上次选择的视图。
- 支持滑动进入等效果，与项目已有两个界面一致。

**列表视图：**

- 左边：应用图标。
- 右上：应用名。
- 右下：简短描述（`manifest.json` 的 `description`）。
- 单击：打开应用。
- 长按：菜单（禁用 / 详情 / 卸载）。

**大图标视图：**

- 中间：应用图标。
- 下面：应用名。
- 不显示描述。
- 单击 / 长按行为同上。

**禁用状态：**

- 列表中显示但置灰、不可点击。
- 长按可重新启用。

**图标缺省：**

- 若 `manifest.json` 指定的图标不存在，显示简单占位图。

---

## 4. `.ptim` 文件格式

`.ptim` 是 ZIP 改后缀，解压即可。

```
example.ptim
│  manifest.json
│
├─images
│      main.png
│
└─main
        index.html
        xxx.css
        xxx.js
        ... 其它资源
```

**加载流程：**

1. 用户选择 `.ptim`。
2. 先只解压根目录的 `manifest.json`。
3. 校验：
   - 能否解析。
   - 必填字段是否齐全（`id`、`name`、`version`、`entry`）。
   - `id` 格式是否为 `P.{自定义}.model`。
   - `entry` 指向的文件是否存在。
   - `minHostVersion` 是否 ≤ 宿主版本。
   - `permissions` 是否都在宿主权限白名单内。
4. 校验失败：弹窗提示具体问题，终止安装。
5. 校验通过：解压全部文件，显示进度条（进度 = 解压进度）。
6. 解压完成：注册到宿主数据库，刷新主界面。

**安全要求：**

- 防 `../../` 路径穿越。
- 限制单文件与总大小，防 Zip Bomb。
- 用成熟解压库。

---

## 5. `manifest.json`

JSON 不允许注释。示例：

```json
{
  "id": "P.dyuz.example.model",
  "name": "示例应用",
  "version": "1.0.0",
  "author": "Dyuz",
  "description": "这里写这个应用是做什么的。",
  "icon": "images/main.png",
  "entry": "main/index.html",
  "minHostVersion": "2.0",
  "permissions": [
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE"
  ],
  "capabilities": [
    "sensor.accelerometer",
    "appCommunication"
  ],
  "keepRun": [
    "sensor.accelerometer"
  ],
  "network": {
    "allow": true,
    "allowHttp": true,
    "domains": ["*"]
  },
  "titleBar": {
    "show": true,
    "title": "示例应用",
    "showBack": true,
    "background": "#FFFFFF",
    "color": "#000000"
  },
  "window": {
    "orientation": "portrait",
    "fullscreen": false
  },
  "appCommunication": {
    "allow": true,
    "requireUserConsent": true,
    "consentOnce": true
  }
}
```

**字段说明：**

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 应用唯一 ID，格式 `P.{自定义}.model`。全局唯一。 |
| `name` | 是 | 应用名。 |
| `version` | 是 | 版本，字符串，如 `"1.0.0"`。 |
| `author` | 否 | 作者，默认 `Dyuz`。 |
| `description` | 否 | 描述，列表视图右下角显示，也用于搜索。 |
| `icon` | 否 | 图标路径，缺省显示占位图。 |
| `entry` | 是 | 入口 HTML，支持页面内跳转。 |
| `minHostVersion` | 否 | 最低宿主版本，低于则拒绝安装。 |
| `permissions` | 否 | Android 权限，必须在白名单内。 |
| `capabilities` | 否 | 要调用的原生能力白名单。 |
| `keepRun` | 否 | 页面隐藏后仍保持运行的能力。 |
| `network` | 否 | 网络策略。默认全允许、允许 HTTP。 |
| `titleBar` | 否 | **应用页面内部**的标题栏配置，与宿主顶部栏无关。 |
| `window` | 否 | 窗口方向、是否全屏。 |
| `appCommunication` | 否 | 应用间通信配置。 |

**关于 `enable`：**  
不写在 `manifest.json` 里。是否启用由宿主数据库管理。

**关于 `keepRun`：**  
未列入 `keepRun` 的能力，页面隐藏时自动停止。  
运行时也可传参覆盖：`start("accelerometer", { keepRun: true })`。

---

## 6. 权限白名单（`.ptim` 只能选这些）

宿主共 34 条权限，分四类。`.ptim` 的 `permissions` 只能从中选。

### 6.1 普通权限（安装即给）

| 权限 | 用途 |
|---|---|
| INTERNET | 联网 |
| ACCESS_NETWORK_STATE | 读网络状态 |
| ACCESS_WIFI_STATE | 读 WiFi 状态 |
| CHANGE_WIFI_STATE | 改 WiFi 状态 |
| FOREGROUND_SERVICE | 前台服务 |
| FOREGROUND_SERVICE_LOCATION | 前台服务·定位 |
| FOREGROUND_SERVICE_MEDIA_PROJECTION | 前台服务·投屏 |
| FOREGROUND_SERVICE_CAMERA | 前台服务·相机 |
| FOREGROUND_SERVICE_CONNECTED_DEVICE | 前台服务·连接设备 |
| FOREGROUND_SERVICE_DATA_SYNC | 前台服务·数据同步 |
| WAKE_LOCK | 阻止休眠 |
| REQUEST_DELETE_PACKAGES | 请求卸载应用 |
| RECEIVE_BOOT_COMPLETED | 开机自启 |
| QUERY_ALL_PACKAGES | 读已安装应用列表 |

### 6.2 危险权限（运行时弹窗）

| 权限 | 用途 |
|---|---|
| READ_EXTERNAL_STORAGE (≤32) | 读外部存储 |
| WRITE_EXTERNAL_STORAGE (≤29) | 写外部存储 |
| READ_MEDIA_IMAGES | 读图片 |
| READ_MEDIA_VIDEO | 读视频 |
| READ_MEDIA_AUDIO | 读音频 |
| POST_NOTIFICATIONS | 发通知 |
| ACCESS_FINE_LOCATION | 精确定位 |
| ACCESS_COARSE_LOCATION | 粗略定位 |
| CAMERA | 相机 |
| RECORD_AUDIO | 录音 |
| READ_PHONE_STATE | 读电话状态 |
| CALL_PHONE | 打电话 |
| ACTIVITY_RECOGNITION | 识别运动（Android 10+） |

### 6.3 特殊权限（跳系统设置页）

| 权限 | 用途 |
|---|---|
| MANAGE_EXTERNAL_STORAGE | 所有文件访问 |
| SYSTEM_ALERT_WINDOW | 悬浮窗 |
| REQUEST_IGNORE_BATTERY_OPTIMIZATIONS | 忽略电池优化 |
| SCHEDULE_EXACT_ALARM | 精确闹钟 |
| REQUEST_INSTALL_PACKAGES | 安装未知来源 APK |

### 6.4 绑定服务权限（用户手动开）

| 权限 | 用途 |
|---|---|
| BIND_NOTIFICATION_LISTENER_SERVICE | 通知使用权 |
| BIND_ACCESSIBILITY_SERVICE | 无障碍服务 |

### 6.5 不可用（宿主未声明，`.ptim` 写了会被校验拒绝）

- BLUETOOTH / BLUETOOTH_CONNECT / BLUETOOTH_SCAN
- NFC
- VIBRATE

---

## 7. 宿主能力依赖表

| `.ptim` 能力 | 依赖权限 | 状态 |
|---|---|---|
| `sensor.*` | 无 | 可用 |
| `location` | FINE/COARSE_LOCATION | 可用，按需申请 |
| `camera` | CAMERA | 可用，已授权 |
| `microphone` | RECORD_AUDIO | 可用，按需申请 |
| `notification` | POST_NOTIFICATIONS | 可用，按需申请 |
| `clipboard` | 无 | 可用 |
| `file` | 存储类权限 | 可用，需检查 |
| `network` | INTERNET 等 | 可用 |
| `toast` | 无 | 可用 |
| `log` | 无 | 可用 |
| `appCommunication` | 无 | 可用 |
| `foregroundService` | FOREGROUND_SERVICE + 类型 | 可用 |
| `mediaProjection` | FOREGROUND_SERVICE_MEDIA_PROJECTION | 可用 |
| `overlay` | SYSTEM_ALERT_WINDOW | 可用，需手动开 |
| `notificationListener` | BIND_NOTIFICATION_LISTENER_SERVICE | 可用，需手动开 |
| `accessibility` | BIND_ACCESSIBILITY_SERVICE | 可用，需手动开 |
| `phoneState` | READ_PHONE_STATE | 可用 |
| `callPhone` | CALL_PHONE | 可用 |
| `activityRecognition` | ACTIVITY_RECOGNITION | 可用（Android 10+） |
| `installApk` | REQUEST_INSTALL_PACKAGES | 可用 |
| `deletePackages` | REQUEST_DELETE_PACKAGES | 可用 |
| `bootCompleted` | RECEIVE_BOOT_COMPLETED | 可用 |
| `queryAllPackages` | QUERY_ALL_PACKAGES | 可用 |
| `exactAlarm` | SCHEDULE_EXACT_ALARM | 可用 |
| `wakeLock` | WAKE_LOCK | 可用 |
| `bluetooth` | BLUETOOTH 系列 | **不可用** |
| `nfc` | NFC | **不可用** |
| `vibrate` | VIBRATE | **不可用** |

---

## 8. 应用运行

- WebView 全屏加载 `entry` 指定的 HTML。
- **应用页面内部的标题栏**：由 `manifest.json` 的 `titleBar` 控制，在 HTML 页面内显示。
  - 这是应用自己画的标题栏，与宿主顶部栏无关，两者不冲突。
- 底部栏：不显示原生底部栏，由 HTML 自己决定。
- 返回键：WebView 后退；无历史时退出应用。
- 支持页面内跳转（同应用多 HTML 页面）。
- 每个应用独立 `localStorage`、独立文件目录。
- 禁止应用间直接访问文件。

---

## 9. JS Bridge

宿主暴露全局对象 `window.DyuzNative`。

**原则：**

- 只暴露白名单方法。
- Promise 风格，方便 `await`。
- 调用未授权能力时，直接弹窗提示。
- 页面隐藏时，未列入 `keepRun` 的能力自动停止。

### 9.1 传感器

```js
await DyuzNative.sensor.start("accelerometer", {
  interval: 100,
  keepRun: false
});

DyuzNative.sensor.on("accelerometer", data => {
  console.log(data.x, data.y, data.z);
});

await DyuzNative.sensor.stop("accelerometer");
```

- 采样间隔默认 `100ms`。
- 页面隐藏：若 `keepRun` 包含该能力，或运行时 `keepRun: true`，继续运行；否则自动停止。

### 9.2 应用间通信

```js
await DyuzNative.apps.requestPermission("P.dyuz.other.model");

await DyuzNative.apps.send("P.dyuz.other.model", "actionName", {
  hello: "world"
});

DyuzNative.apps.onMessage((fromAppId, action, data) => {
  console.log(fromAppId, action, data);
});
```

- 目标应用不必打开，允许后台接收。
- 首次向用户弹窗授权，之后永久允许。

### 9.3 其它能力

按 `capabilities` 清单逐个定义，命名统一 `DyuzNative.{模块}.{方法}`。  
第一批至少包含：`location`、`camera`、`microphone`、`notification`、`clipboard`、`file`、`network`、`toast`、`log`、`foregroundService`、`mediaProjection`、`overlay`、`notificationListener`、`accessibility`、`phoneState`、`callPhone`、`activityRecognition`、`installApk`、`deletePackages`、`bootCompleted`、`queryAllPackages`、`exactAlarm`、`wakeLock`。

具体方法签名在开发阶段细化。

---

## 10. 安装、更新、卸载、禁用、详情

**安装：**

- 选择 `.ptim` → 校验 `manifest.json` → 解压全部 → 注册。
- 进度条显示解压进度。
- 校验失败：弹窗提示具体问题，无错误码。

**更新：**

- 同 `id` 可覆盖更新。
- 保留用户数据。
- 不允许版本降级。

**卸载：**

- 删除应用文件 + 该应用数据。
- 长按菜单触发。

**禁用：**

- 列表显示但置灰、不可点击。
- 长按可重新启用。

**详情：**

- 长按菜单触发。
- 显示 `manifest.json` 元信息：名称、ID、版本、作者、描述、能力清单等。

---

## 11. 搜索与排序

- 搜索：内容区右上角浮动按钮，点击展开搜索栏，按应用名和描述搜索。
- 排序：搜索栏展开时，搜索栏右侧显示排序按钮，字段：名称、安装时间、最近使用。
- 这两个都放在**内容区**，不进顶部栏/底部栏。

---

## 12. 错误日志

- 只写入 `filesDir/logs/`。
- 只保留 2 天以内的日志。
- 只支持查看，不支持导出、上传。
- 工具箱内提供“查看日志”入口。
- 文件夹支持通过 `adb shell` 获取。

---

## 13. 错误处理

- 不使用错误码。
- 直接弹窗提示问题。
- 找不到匹配的问题描述时，弹原始报错信息。

常见场景：

- 非 ZIP 文件。
- 缺 `manifest.json`。
- `manifest.json` 解析失败。
- 缺必填字段。
- `id` 格式不合法。
- `entry` 指向的文件不存在。
- `minHostVersion` 不满足。
- `permissions` 含白名单外权限。
- 空间不足。
- 解压失败。

---

## 14. 数据结构（宿主本地）

**应用表：**

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | TEXT | 应用 ID，主键 |
| `name` | TEXT | 应用名 |
| `version` | TEXT | 版本 |
| `author` | TEXT | 作者 |
| `description` | TEXT | 描述 |
| `iconPath` | TEXT | 图标路径 |
| `entry` | TEXT | 入口 HTML |
| `installPath` | TEXT | 安装目录 |
| `installedAt` | INTEGER | 安装时间 |
| `lastUsedAt` | INTEGER | 最近使用时间 |
| `enabled` | INTEGER | 是否启用 |
| `manifestJson` | TEXT | 原始 manifest 备份 |

**应用通信授权表：**

| 字段 | 类型 | 说明 |
|---|---|---|
| `fromAppId` | TEXT | 请求方 |
| `toAppId` | TEXT | 目标方 |
| `grantedAt` | INTEGER | 授权时间 |

---

## 15. 验收标准

1. 主界面默认大图标视图，显示已安装应用。
2. 顶部栏、底部栏保持宿主已有内容，工具箱未添加任何东西。
3. `{1}` 浮动按钮位于内容区右下角，点击进入系统文件选择器。
4. `{2}` 浮动按钮位于内容区右上角，符号随状态变为 `☰` / `▦`，点击切换有渐显动画。
5. 搜索浮动按钮位于内容区右上角、`{2}` 左侧；点击展开搜索栏；搜索栏右侧有排序按钮。
6. 列表视图：左图标、右上名称、右下描述。
7. 大图标视图：中间图标、下面名称、不显示描述。
8. 选 `.ptim` 后，先校验 `manifest.json`，再显示进度条解压全部。
9. 校验失败弹窗提示具体问题。
10. 安装成功后主界面出现新应用，图标、名称、描述正确。
11. 单击应用打开 WebView 加载 `entry`。
12. 长按应用弹出菜单：禁用 / 详情 / 卸载。
13. 禁用后应用置灰、不可点击，长按可重新启用。
14. 卸载后应用消失，文件与数据删除。
15. 同 ID 覆盖更新保留用户数据，禁止降级。
16. 搜索按名称和描述生效。
17. 排序按名称、安装时间、最近使用生效。
18. JS Bridge 可启动 / 停止传感器并收到数据。
19. `keepRun` 能力在页面隐藏后继续运行；未列入的自动停止。
20. 应用间通信首次弹窗授权，之后永久允许，目标应用后台可接收。
21. 错误日志写入 `filesDir/logs/`，保留 2 天，工具箱内可查看，adb 可获取。
22. 视图选择、启用状态等持久化。
23. 全程无需重新打包 APK。
24. `.ptim` 写了白名单外权限时，校验阶段被拒，弹窗提示。

---

## 16. 开发阶段细化项（不阻塞需求确认）

- JS Bridge 各能力完整方法签名。
- 日志文件具体格式与轮转策略。
- 搜索栏、排序菜单、详情、卸载、禁用各 UI 视觉稿。
- 浮动按钮的具体尺寸、间距、阴影、点击热区。
- 应用间通信消息体格式与大小限制。
- WebView 安全策略细节（允许 `eval`、iframe、文件上传下载）。
- 占位图样式。
- `PERM_REQUEST_VERSION` 维护规则执行细节。

---

## 附：`PERM_REQUEST_VERSION` 维护规则

- 当前值：`2`。
- 触发时机：每次给宿主新增一条 Android 权限。
- 作用：让升级安装保留数据的老用户重跑一次权限申请。
- 操作：把常量 +1，然后让用户重新安装一次宿主（仍需重新打包，因为新权限本身必须进 Manifest）。
- 本次已包含的 4 条新权限：`READ_PHONE_STATE`、`CALL_PHONE`、`ACTIVITY_RECOGNITION`、`REQUEST_INSTALL_PACKAGES`。

---
