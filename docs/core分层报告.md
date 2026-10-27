# PhoneHub `core/` 纯逻辑层报告

> 时间：2026-10-28 06:10 — 07:00
> 目标：抽出一个**零 Android 依赖**的 `com.phonehub.core`，让协议/策略/换算能在纯 JVM 里被单测钉住
> 结论：**核心达成** —— core 10 文件 406 行、0 个 Android 引用、57 个新用例全绿，
> 并留下一条**架构守卫测试**防止退化
> 提交链：`40abafa` → `78f7aa6` → `b1456cb`

---

## 一、为什么值得做（这个工程的约束决定的）

**本机没有硬件虚拟化**（i5-4210U，无 VT-x）—— 官方 AVD、雷电、夜神全部起不来，
真机也不在开发环里。这意味着：

> 除了「编译过」和「打包成功」，**纯 JVM 单测是唯一能自动验证行为的手段**。

而改造前，投屏的 ABR 策略、反控坐标换算、文件大小格式化这些**纯算术**都长在
`PhoneHubMirrorService.xxx()` / `ConnectionManager.xxx()` 这种扩展函数里，
体内混着「读 SharedPreferences / 读 StateFlow / 写编码器 / 打日志」。
想测其中算的部分，必须先造一整个 Service 或 ConnectionManager —— 在纯 JVM 里不可能。

所以 core 层的价值不是"分层好看"，而是：**把能测的部分从不能测的部分里切出来**。

判据（写死在守卫测试里）：`com.phonehub.core` 下
**不许 import android.* / androidx.***，也不许出现内联的 android 全限定名。

---

## 二、结果

```
core/
├── model/                    纯数据（24 个类型，从三个巨型类的嵌套类型搬出）
│   ├── ConnectionModels.kt   43 行  PcStatus / ConnectionState / ChannelType / LocationPoint
│   ├── MirrorModels.kt       85 行  MirrorCommand / CameraPushCommand / PcCameraPushCommand /
│   │                                AudioControlCommand / RemoteCmd / FramePacket / TileMeta / AudioChunk
│   ├── FileModels.kt         47 行  FileReceiveState / PendingFileTransfer / TransferProgress /
│   │                                PcDriveInfo / PcFileInfo
│   ├── ClipboardModels.kt    16 行  ClipboardItem
│   ├── UiModels.kt           12 行  FuncInfo
│   └── AnnotationModels.kt   15 行  ArrowOp / TextOp / MosaicOp
├── mirror/AbrPolicy.kt      109 行  ★ 自适应码率纯策略（sanitizeRtt / ewma / floorBps / decide）
├── input/CoordinateMapper.kt 33 行  ★ 归一化坐标 → 像素
├── text/FileSize.kt          22 行  ★ formatFileSize
└── clipboard/ClipboardSearch.kt 24 行 ★ 历史/收藏检索
                          合计 10 文件 406 行，Android 引用 0
```

| 指标 | 改前 | 改后 |
|---|---|---|
| core 层 | 不存在 | 10 文件 / 406 行 / **0 Android 引用** |
| `connectionmanager.kt` | 988 行 | **659 行** |
| `mainactivity.kt` | 2155 行 | **1973 行** |
| `phonemirrorservice.kt` | 1113 行 | **1007 行** |
| 纯 JVM 用例 | 16 | **73**（新增 57） |

---

## 三、四个逻辑模块搬了什么

### 1. `AbrPolicy` —— 自适应码率（最有价值的一个）

从 `mirror_abr.kt` 的 `measureRtt` / `resetAbrState` / `maybeAdaptBitrate` 里
把「算术 + 分支」抽出来。留下的只有副作用：读时钟、加锁、写 `abrBitrate`、调 `enc.setBitrate()`、打日志。

| 纯函数 | 作用 |
|---|---|
| `sanitizeRtt(raw, floor, max)` | 采样过滤：≤0 或超时丢弃；**亚毫秒按下限计入** |
| `ewma(prev, sample, count)` | 首样本作基准，之后 0.8/0.2 加权 |
| `floorBps(px, min, perPx, max)` | 与分辨率无关的码率下限，夹在 `max/2` 内 |
| `decide(...)` | 升降档状态机 + clamp + 抗抖动档硬顶 |

`decide()` 返回 `AbrDecision(nextBitrateBps, goodStreak, changed)`，调用方按 `changed`
决定是否重设编码器 —— 这样「码率不变也要回写 streak」这条容易写错的行为被显式化了。

### 2. `CoordinateMapper` —— 反控坐标

`performScreenTouch()` 里的两行换算。语义刻意保持「先乘 → 取整 → 再加偏移」，
因为桌面端的 `offx/offy` 是针对**取整后像素**校准的；改成先加偏移会整体偏 1 像素。
也刻意**不做 clamp**（原实现就没有），在注释里写清楚了。

### 3. `FileSize` / 4. `ClipboardSearch`

`formatFileSize` 整体搬走（删掉扩展函数，调用点零改动）；
两个 `searchClipboard*` 保留 `ConnectionManager` 包装层读 flow，纯过滤下沉到 core。

---

## 四、刻意没搬的（以及为什么）

纯度扫描出来的"假阳性"，每条都记在注释里：

| 没搬的 | 卡在哪 |
|---|---|
| `PendingSendInfo` / `ResumeInfo` | 持有 `android.net.Uri` + `java.io.File` + `CompletableDeferred` → 属"平台相关的传输状态"，放到同包的 `transferinternals.kt`（`com.phonehub`，**不进 core**） |
| `CompletedTransfer` | 含 `Uri` |
| `NotificationItem` / `NotificationAction` | 含 `Notification` |
| `FileEntry` | 含 `ContentResolver` |
| `UrlHistoryItem` / `FileHistoryItem` | 含 `SharedPreferences` |
| `BrushOp` / `RectOp` | 含 `android.graphics.Path` / `RectF` |
| `PageDrag` / `RevealSnapshot` / `SlideSnapshot` | 含 `View` |
| `AnnotationOverlayView` | 整个是 `View` 子类（`inner class`） |
| `PcAudioBridge` | 是 `@JavascriptInterface` 桥，不是数据类型 |
| `PcSender` | 是线程状态（阻塞队列 + 原子计数），不是数据 |

---

## 五、过程中发现的真问题（都修了，且都值得记）

1. **纯度扫描被错误的成员跨度骗了。**
   第一版 `ktsplit` 给 `PendingSendInfo` 报「2 行」，实际它有 10 行且含 `Uri`。
   拿到编译错误才发现。→ 结论：**扫描工具的结论必须用编译验证**，不能直接当事实。

2. **限定引用漏扫了 test 源码。**
   `ConnectionManager.ConnectionState` 这种写法在类型搬走后失效。第一次只扫了
   `app/src/main/java`，`DemoShotTest.kt` 里 3 处漏网，`compileDebugUnitTestKotlin` 才炸。
   → 教训：**重构的类型移动必须连 `src/test` 一起扫**。

3. **`floorBps` 第一版写成 Double 运算，被编译器挡下来。**
   原实现 `px * ABR_MIN_BPS_PER_PX` 里常量是 `Int=10`，本来就是整数乘。
   改 Double 会引入四舍五入差异。已改回 Long 全程整数。

4. **单测抓到 `formatFileSize` 的边界怪癖**（这条是测试的胜利，不是 bug 修复）：
   `1024*1024 - 1` 字节 = 1023.999 KiB，`"%.0f"` 会**四舍五入成 `1024 KB`**。
   这是迁移前就有的表现，测试如实钉住它并写清"若将来改成 1023 KB 会红，先确认下游是否依赖该格式"。

5. **Locale 陷阱**：`"%.1f MB".format()` 走默认 Locale，FR 地区会变逗号。
   实现保持原样（不改线上表现），单测里固定 `Locale.US` 规避。

---

## 六、架构守卫测试（`CorePurityTest`）

```kotlin
// core 下不许出现：
//   import android.*  /  import androidx.*
//   内联的 android.xxx 全限定名
// 判定前先去掉注释与字符串字面量（core 的文档注释会正常提到 "Android"）
```

为什么必须要有它：**往 core 里 import android 编译照样过**（测试和主代码都链着
android.jar），但那批类就再也不能在纯 JVM 测试里用了 —— 这种退化是**静默的**。
守卫还带一条自测用例，证明「注释里的 android 字样不算违规」，避免守卫误报。

配套：`app/build.gradle.kts` 把 `src/main/java/com/phonehub/core` 目录加进
`tasks.withType<Test> { inputs.files(...) }`。否则改了 core 而 Gradle 报
`UP-TO-DATE`，守卫根本不跑（这是 AGENTS.md 里记过的老坑，PublicXmlTest 当年就栽过）。

---

## 七、验证（本轮实测）

| 项 | 结果 |
|---|---|
| core 纯 JVM 用例 | **57 / 57 全过**（AbrPolicy 18 / CoreModels 15 / Clipboard 8 / Coordinate 6 / FileSize 6 / Purity 4） |
| 全量用例 | **73 个用例，72 过 / 1 失败** |
| 唯一失败 | `MirrorFullscreenLayoutTest` —— **环境问题，与代码无关**：Robolectric 无法创建 `C:\Users\Administrator\.robolectric-download-lock`，失败发生在加载 Android SDK jar 阶段（栈里 `com.phonehub` 出现 0 次、`org.robolectric` 26 次）。改造前后都是这一条，属既有问题 |
| 编译 | `:app:compileDebugKotlin` 通过 |
| 打包 | `assembleDebug` **BUILD SUCCESSFUL**（2m35s） |
| 守卫 | `grep -rn "android\." app/src/main/java/com/phonehub/core/` = **0**；`CorePurityTest` 绿 |

> 说明：本轮把「纯 JVM 可测的用例」从 16 个提到 **57 个（新增部分全是纯 JUnit，不依赖
> Robolectric）**，正是为了绕开上面那条环境问题 —— 新用例在这台机器上可以稳定跑绿。

---

## 八、下一步（core 还能继续下沉的东西）

按性价比：

1. **瓦片比对/合并**（`mirror_encode.kt`）：`tileDiffers` / `mergeDirtyRects` / `encodeRects`
   现在直接用 `android.graphics.Rect`。做法：在 core 定义纯 `TileRect(x,y,w,h)` +
   `TileDiff` 纯算法，平台侧只做 `Rect` ↔ `TileRect` 转换。收益最大（投屏画质核心），
   但改动比本次大，要单独一轮。
2. **协议编解码**：`TileMeta.headerValue()` 已在 core（可测），但**解码**只在 PC 端 Python 里。
   若手机端将来要解析 PC 回包，应把 codec 放 core 并双向单测。
3. **`cm_actions.kt` 的 41 个 handler** 里还有可下沉的纯分支（如 clipdata 解析、
   命令字符串映射），但价值低于 1、2。
4. `getPageView(index)` 的硬编码索引 → 注册表（与 core 无关，是 UI 侧的遗留问题）。

---

## 九、提交记录

| 提交 | 内容 | 验证 |
|---|---|---|
| `40abafa` | core 1/3：24 个纯数据类型 → `core/model`（+36 处限定引用修正） | compile ✅ 6m31s |
| `78f7aa6` | core 2/3：AbrPolicy / CoordinateMapper / FileSize / ClipboardSearch + 接线 | 测试编译通过 |
| `b1456cb` | core 3/3：57 个纯 JVM 用例 + core 纯度守卫 + gradle 输入声明 | 57/57 ✅ |
