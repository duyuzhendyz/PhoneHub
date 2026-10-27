# ktsplit —— 把巨型 Kotlin 文件按「成员」切开的工具链

这组脚本是 2026-10-27 拆分 PhoneHub 三个巨型类（9025 / 6640 / 3359 行）时现写的，
**不是玩具**：拆分覆盖 21.5k 行、做了 4 轮编译验证，全部靠它们完成。
以后再遇到「一个文件 6000 行」的情况，直接复用。

⚠️ 只在本机 Python 3.8（`F:\Program Files\python38\python.exe`）验证过；
脚本只用标准库，任何 3.8+ 都能跑。输出中文，Windows 下建议先
`set PYTHONIOENCODING=utf-8`，否则打印会 `UnicodeEncodeError`。

---

## 为什么是「扩展函数」而不是「拆成多个类」

Kotlin 里 `object` / `class` 的成员必须在**同一个文件**的类体里，所以物理拆文件只有三条路：

| 方案 | 代价 |
|---|---|
| 拆成多个类 + 依赖注入 | 要改所有调用点，且这些巨型类共享大量可变状态，等于重写 |
| 属性委托 / 抽象基类 | 状态字段仍要搬，风险更高 |
| **同包顶层扩展函数**（本方案） | 成员 `fun` 搬走，`internal fun 类名.foo()`；**调用点零改动** |

本方案刻意划的边界：

- ✅ **只搬 `fun`**。`val` / `var` 一律不搬 —— Kotlin **扩展属性没有 backing field**，
  搬出去不能存状态。
- ✅ 搬走的函数统一 `internal`（原来是 `private`），并把原类里被它们引用的
  `private` 成员提升为 `internal`（`ktmove.py --promote`）。
- ❌ `override` 函数**不能**改扩展（编译器直接拒绝）——脚本会自动跳过并保留在原文件。
- ❌ `inner class` 依赖外部实例，用它的函数只能留在原类。
- ⚠️ 同包 ⇒ 调用点零 import；但**跨包调用点**要补 `import com.phonehub.xxx`。

---

## 脚本清单与用法

### 1. `ktsplit.py` —— 只读：把类体切成成员

```bash
python ktsplit.py X.kt              # 打印成员清单（按行数排序）
python ktsplit.py X.kt --json o.json
python ktsplit.py X.kt --dump 函数名  # 打印单个成员源码
```

要点：
- 先做**注释/字符串掩码**（`strip_mask`），否则字符串里的 `{` 会把花括号配平算错。
- 成员**结束位置 = 下一个成员的起始行 - 1**，不靠缩进猜 —— 多行参数表、
  多行字符串都不会切错。这一点是踩过坑改出来的，别退化回「按缩进找闭合括号」。

### 2. `ktmove.py --promote` —— private → internal

```bash
python ktmove.py --file X.kt --promote
```

只动类体内部（含 `companion object`），也处理 `@Volatile private var` 这种
**注解和修饰符同一行**的写法（第一版漏了它，编译报 `Cannot access 'lastSendSource'`）。

### 3. `ktmove.py --plan` —— 看「分节 → 成员」的分桶

```bash
python ktmove.py --file X.kt --receiver 类名 --plan
```

按作者自己写的分节注释 `// ===== 剪贴板 =====` 归桶。
**只认类体直接成员层（depth==1）的分节注释** —— 函数体内部的 `// ---- xxx`
如果也算分节，会把成员切到错误的桶里（踩过）。

### 4. `split_apply.py` —— 按分组把函数搬到新文件

```bash
python split_apply.py --file X.kt --receiver ConnectionManager --groups cm_groups.json --dry
python split_apply.py --file X.kt --receiver ConnectionManager --groups cm_groups.json
```

`groups` JSON 每项 `{"file": "新文件名", "sections": [...], "funcs": [...]}`，
`"file": null` 表示「这个分节的函数**留下**」。
同名重载（如两个 `sendFile`）会一起搬，没影响。

### 5. `fiximports.py` / `fix_companion.py` —— 补 import

```bash
python fiximports.py MainActivity 原文件.kt ui_a.kt ui_b.kt      # 嵌套类型
python fix_companion.py PhoneHubMirrorService 原文件.kt m_a.kt   # companion 成员
```

- 外层 `object` 的**嵌套类型**（`ChannelType` 等）跨文件后必须
  `import com.phonehub.MainActivity.X`。
- **companion object 的成员**更要显式 import
  （`import com.phonehub.Klass.Companion.X`）—— 接收者是外层类，companion 不在作用域里。

### 6. `make_registry.py` —— 把巨型 `when` 改成注册表

```bash
python make_registry.py            # dry
python make_registry.py --apply
```

针对 `handlePcMessage` 这一类「函数末尾一个 400+ 行的 `when`」写的：
每个分支搬成独立函数，生成 `PC_ACTIONS` 表 + `dispatchPcAction()`。

**边界判定用花括号配平**，不用缩进 —— 分支体里的注释也是 12 空格缩进，
按缩进判断会把它吞进上一个分支（踩过，报 "Expecting a top level declaration"）。

**语义等价的前提**（用前请确认）：
- `when` 必须在函数末尾，分支里的 `return` 只表示「本条消息处理完」。
- 分支里若有 `return@外层函数名`，脚本会改成 `return@新函数名`。

---

## 拆分后一定要做的编译验证

```powershell
cd F:\PhoneHub
$env:GRADLE_USER_HOME="F:\PhoneHub\.gradlehome"
$env:GRADLE_OPTS="-Dorg.gradle.native.dir=F:\PhoneHub\.gnative -Djava.io.tmpdir=F:\PhoneHub\.tmp"
$env:LOCALAPPDATA="F:\PhoneHub\.localappdata"; $env:TEMP="F:\PhoneHub\.tmp"; $env:TMP="F:\PhoneHub\.tmp"
& "F:\PhoneHub\gradle-dist\gradle-8.9\bin\gradle.bat" :app:compileDebugKotlin --console=plain --offline --no-daemon
```

`:app:compileDebugKotlin` 一轮 2~7 分钟，`assembleDebug` 更久。
**每搬一批就编译一次**，别攒到最后 —— 编译器的报错是按批次的，一次改太多会互相淹没。

---

## 一定会遇到的六类编译错误（按出现频率）

| 报错 | 真因 | 修法 |
|---|---|---|
| `Unresolved reference: ChannelType` | 外层类的嵌套类型不在作用域 | `fiximports.py` 补 import |
| `Cannot access 'xxx': it is private in 'Klass'` | 状态字段没提升可见性 | 重跑 `--promote`（含 `@Volatile private` 写法） |
| `Unresolved reference: @MainActivity` | `this@Outer` 标签在扩展函数里不存在 | 注入 `val self = this`，把标签换成 `self`（**不能**直接换 `this`，见下） |
| `Type mismatch: Button but Context expected` | 上一条改错的后遗症 | 同上 |
| `Unresolved reference: MODE_PRIVATE` / `MEDIA_PROJECTION_SERVICE` | 继承自 Context 的常量 | 显式写成 `Context.MODE_PRIVATE` |
| `None of the following functions can be called...` | `Toast.makeText(this, ...)` 里的 `this` 变成了 Button | 同 `self` 修法 |

⚠️ **`this@Outer` 绝对不能直接替换成 `this`**：它绝大多数出现在
`setOnClickListener { }` / `object : Runnable` 这类**自带接收者**的嵌套作用域里，
直接写 `this` 会指到 Button/Lambda 上。必须注入局部别名（词法作用域，嵌多少层都对）。

---

## 一次性配置（本次拆分的三份 groups）

- `cm_groups.json` → connectionmanager.kt（8 个文件）
- `ma_groups.json` → mainactivity.kt（14 个文件）
- `ms_groups.json` → phonemirrorservice.kt（6 个文件）

留着当模板：新拆一个文件时，先 `--plan` 看分节名，再照着写一份 groups。
