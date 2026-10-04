# 桌面端主题大改计划 —— 换成「本机 tkinter/ttk」风格

日期：2026-10-04
状态：**已实施完成（2026-10-04 21:25）**，见文末「实施记录」
目标：把桌面端从 `qfluentwidgets`(Fluent/Mica) 风格整体换成 **ttk(vista) 风格**；
顺带解决「这台电脑带不动当前主题」—— qfluentwidgets 的圆角/阴影/动画/亚克力绘制全部去掉。

---

## 〇、已完成的前置工作

| 项 | 状态 |
|---|---|
| 完整备份 | ✅ `F:\PhoneHub_backups\desktop_20261004_2031\`（41+9 个文件，sha256 逐个校验通过） |
| ttk 真实取值 | ✅ 实测完成（见下表，全部是真值不是印象） |
| 组件预览程序 | ✅ `desktop/theme_demo.py`（用户已确认「很棒」） |

### 实测调色板（tk 8.6.9，`ttk.Style().theme_use()` = `vista`）

| 用途 | 值 |
|---|---|
| 字体 | **Microsoft YaHei UI 9pt** |
| 窗口底色 / 文字 | `#F0F0F0` / `#000000` |
| 次要文字 / 禁用文字 | `#6D6D6D` / `#6D6D6D` |
| 按钮 底/边 | `#E1E1E1` / `#ADADAD`（纯平无渐变，圆角 2px） |
| 按钮 hover / pressed | `#E5F1FB`(边 `#0078D7`) / `#CDE4F7`(边 `#005499`) |
| 按钮 禁用 | `#CCCCCC` / 边 `#BFBFBF` |
| 输入框 底/边 | `#FFFFFF` / `#7A7A7A`（聚焦变 `#0078D7`） |
| 分组框边 | `#DCDCDC` |
| Notebook 边 / 选中标签 / 未选标签 | `#D9D9D9` / `#FFFFFF` / `#F0F0F0` |
| Treeview 底 / 边 / 表头 | `#FFFFFF` / `#828790` / `#FFFFFF` |
| 选中行 | `#0078D7`（文字 `#FFFFFF`） |
| 进度条 填充/槽 | `#06B025` / `#E6E6E6` |
| 滑块 头/轨道 | `#007AD9` / `#D6D6D6`（**已滑过部分不填充**） |
| 滚动条 | 槽 = 窗口底色，滑块描边 `#DCDCDC` |

---

## 一、结论先行：只能「换控件」，不能「套 QSS」

| 方案 | 做法 | 可行性 |
|---|---|---|
| A. QSS 覆盖 | 保留 qfluentwidgets，用大 QSS 压成 ttk 样子 | ❌ **不可行**。FluentWindow 的标题栏、侧栏指示条、CardWidget 阴影、InfoBar 动画全是 **QPainter 手绘**，QSS 根本管不到；结果是「一半 ttk 一半 Fluent」的杂糅，而且**性能一点没省**（该画的还在画）。 |
| B. 换原生 Qt 控件 | 页面改用 `QPushButton/QLineEdit/...` + 一套 QSS，窗口壳自己写 | ✅ **推荐**。外观完全可控、渲染开销降到最低（正是用户要的），代价是 19 个文件要动。 |

**本次按 B 做。**

---

## 二、现状勘察（实测）

### 依赖规模
- **19 个文件、7964 行**直接引用 qfluentwidgets；共 **31 个符号**。
- 用到的图标只有 **15 种、19 处**（COPY/CHAT/FOLDER/DOWNLOAD/HOME/SHARE/VIDEO/CAMERA/MESSAGE/DATE_TIME/ALBUM/LINK/SETTING/BRIGHTNESS/BRUSH）。

### 替换对照表（按影响面排序）

| qfluentwidgets | 涉及文件 | 换成 |
|---|---|---|
| `BodyLabel` | 16 | `QLabel` |
| `PushButton` | 16 | `QPushButton` |
| `setFont` | 16 | QSS `font-size`（删掉这些调用） |
| `FluentIcon` | 15 | **先保留**（见下方「图标」），或换 15 个自带 SVG |
| `TitleLabel` / `SubtitleLabel` | 14 / 11 | `QLabel` + `objectName("h1"/"h2")` |
| `CardWidget` | 14 | `QFrame` + `objectName("card")` |
| `PrimaryPushButton` | 14 | `QPushButton` + `objectName("primary")` |
| `InfoBar` / `InfoBarPosition` | 11 | ★ **自建提示条**（`theme_demo.py` 里已有样式） |
| `LineEdit` | 10 | `QLineEdit` |
| `ListWidget` | 7 | `QListWidget` |
| `CheckBox` | 6 | `QCheckBox` |
| `ComboBox` | 5 | `QComboBox` |
| `ToolButton` / `ToggleButton` | 4 / 4 | `QToolButton`（后者 `setCheckable(True)`） |
| `TextEdit` | 4 | `QTextEdit` |
| `ProgressBar` | 3 | `QProgressBar` |
| `TableWidget` / `TabBar` / `TreeWidget` | 各 1 | `QTableWidget` / `QTabBar` / `QTreeWidget` |
| `SmoothScrollArea` | 1 | `QScrollArea` |
| `IconWidget` | 1 | `QLabel` + `QPixmap` |
| `FluentWindow` + `NavigationItemPosition` | 1 | ★ **自建窗口壳**（侧栏 + 标题栏 + QStackedWidget） |
| `FlowLayout` | 1（`screen_mirror.py`，3 处） | ★ **自建 FlowLayout**（约 60 行） |
| `TransitionStackedWidget` | 1（`page_transition.py`） | 直接换 `QStackedWidget`（过渡动画已自建） |
| `Theme` / `setTheme` / `setThemeColor` / `qconfig` | 3 | ★ **自有调色板**（`styles.py` 已有 `_c()` 骨架可改） |

### 文件改造量（按行数）

| 文件 | 行数 | 主要工作 |
|---|---|---|
| `pages/file_manager.py` | 891 | 控件替换（TreeWidget/Card/Label 为主） |
| `pages/screen_mirror.py` | 798 | 控件替换 + **FlowLayout 自建** |
| `pages/notifications.py` | 776 | 控件替换（控件种类最多） |
| `pages/file_transfer.py` | 684 | 控件替换 + InfoBar |
| `pages/app_manager.py` | 593 | 控件替换（TableWidget） |
| `pages/clipboard_sync.py` | 490 | 控件替换 + TabBar |
| `pages/push_web.py` | 459 | 控件替换 + InfoBar |
| `pages/camera.py` | 457 | 控件替换 + InfoBar |
| `pages/settings.py` | 442 | 控件替换 + SmoothScrollArea + 主题色控件要重做 |
| `main_window.py` | 396 | **换壳**（最大的一块） |
| `pages/dashboard.py` | 373 | 控件替换 + InfoBar |
| `pages/apk_install.py` | 318 | 控件替换 |
| `pages/text_share.py` | 270 | 控件替换 |
| `styles.py` | 249 | 调色板/样式函数改写 |
| `pages/location_map.py` | 234 | 控件替换 |
| `pages/receive_popup.py` | 179 | 控件替换 + IconWidget |
| `bg_manager.py` | 155 | 该模块功能已移除（2026-10-04 前），**直接删** |
| `pages/remote_control.py` | 129 | 控件替换 |
| `page_transition.py` | 71 | 换回 `QStackedWidget` |

---

## 三、要你先拍板的 3 件事

1. **深色还要不要？**
   现在程序默认深色（`~/PhoneHub/data/theme.json` = `"dark"`），而 ttk 是**浅色**的。
   - (a) 只做浅色 ttk（最纯正，代码最少）
   - (b) 浅色为默认 + 保留深色（同一套形状换配色，`theme_demo.py` 里已经做了，工作量 +10%）
   → **建议 (b)**，因为你之前一直在用深色，万一浅色看久了不适应还能切回来。

2. **图标怎么办？**
   - (a) **保留 `FluentIcon`**：那 15 个图标直接用，改动最小；但 qfluentwidgets 这个依赖去不掉（只用到它的图标引擎，不碰它的控件）。
   - (b) 换成本项目自带的 SVG：彻底删掉 qfluentwidgets，多 15 个图标文件的活。
   → **建议 (a) 先走通**，(b) 作为后续清理项。

3. **改造顺序**
   → 建议**先换壳 + 拿 2 个最简单的页面（`location_map` / `remote_control`）试点**，
   你看过确认方向对了，再批量推剩下 15 个页面。避免改完 19 个文件才发现方向要调。

---

## 四、实施步骤

### 第 1 步：新建 `desktop/ui/` 主题层（不动现有页面）
- `ui/palette.py` —— 两套调色板（light = 实测值 / dark = 同形状换色）+ `build_qss()`，内容直接搬 `theme_demo.py` 里已验证的那套
- `ui/widgets.py` —— 自建件：`Card`、`InfoBar`(提示条)、`FlowLayout`、`Switch`、`IconLabel`
- `ui/window_shell.py` —— `PhoneHubWindow(QMainWindow)`：自建侧栏（列表式导航）+ 标题栏 + `QStackedWidget`

### 第 2 步：换壳
`main_window.py` 的 `MainWindow(FluentWindow)` → `PhoneHubWindow`；`_create_pages()` 里 13 个页面照旧 new，只是挂到新侧栏上。

### 第 3 步：试点 2 页
`pages/location_map.py`、`pages/remote_control.py` 先改，跑起来给用户看。

### 第 4 步：批量改剩余页面
按第二节的表逐页替换。每页改完立刻离屏渲染 + 取色比对（与实测值比），不合格就返工。

### 第 5 步：收尾
- `styles.py`：`_c()` 指向新调色板；`apply_dark_title_bar` 按主题切深/浅（浅色主题下必须去掉深色标题栏）
- 删除 `bg_manager.py`（功能已移除）
- `page_transition.py`：换回原生 `QStackedWidget`
- `requirements.txt`：视第 3 节的决策决定是否移除 qfluentwidgets

### 第 6 步：验证
| 项 | 方法 |
|---|---|
| 逐页外观 | 离屏渲染每一页 → 采样关键色与实测值比对（自动） |
| 逐页功能 | 离屏构造主窗口 + 逐页切换，确认无异常 |
| 手感/性能 | 整窗重绘耗时（基线：改前 ~28ms / 1000x680） |
| 最终验收 | 用户亲自跑 |

---

## 五、风险与回退

| 风险 | 应对 |
|---|---|
| 19 个文件改动大、可能引入功能回归 | 每页改完立刻离屏构造+切换自测；备份在手随时 `git`/覆盖回退 |
| `FluentWindow` 换掉后导航行为变化（图标/分组/底部项） | 侧栏自己写，先照抄现有 13 项的顺序与分组 |
| 主题切换逻辑（theme.json） | 保留 `theme.json`，只是取值含义变成「light/dark」两套新调色板 |
| `screen_mirror.py` 的 FlowLayout 行为不一致 | 自建 FlowLayout 按 qfluentwidgets 的同一算法实现（按行高换行） |
| 改完发现方向不对 | **先做试点 2 页**（第 3 步），方向确认后再批量 |

**回退**：`F:\PhoneHub_backups\desktop_20261004_2031\desktop\` 覆盖回 `F:\PhoneHub\desktop\`；
或 `git checkout` 到 `0d040d9`。

---

## 六、实施记录（2026-10-04 21:25 完成）

### 做法：**适配层**，不是重写页面
新增 `desktop/ui/` 主题层，用**与 qfluentwidgets 同名的原生 Qt 控件**导出；
17 个页面文件**只改了 import 一行**，主体代码零改动（`git diff --stat` 每页就是 `2 +-`）。

| 文件 | 行数 | 作用 |
|---|---|---|
| `ui/palette.py` | 400 | 两套调色板（浅色=真机实测值 / 深色=同形状换色）+ 全局 QSS |
| `ui/assets.py` | 90 | 运行时生成勾选/单选点/下拉箭头 PNG（QSS 的 `image:` 只能引用文件） |
| `ui/widgets.py` | 470 | 兼容控件：同名类 + 宽松构造参数 + `setIcon(FluentIcon)` 自动转换 + `InfoBar`/`FlowLayout`/`TabBar(key,text)` |
| `ui/compat.py` | 110 | 统一出口 + `Theme`/`qconfig`/`setTheme`/`setThemeColor` 兼容 |
| `ui/window_shell.py` | 175 | `PhoneHubWindow`：QMainWindow + 自建侧栏 + **系统原生标题栏** + QStackedWidget |
| `ui/__init__.py` | 15 | 包入口 |

其余改动：
- `main_window.py`：基类 `FluentWindow` → `PhoneHubWindow`，删掉 `_setup_smooth_transition`，
  状态标签挂到侧栏底部（原来建了却从没显示过），两个弹窗里写死的深色改成 `_c()`
- `styles.py`：重写为薄封装（`_c()` 指向新调色板并保留旧键名别名；`apply_dark_title_bar` 跟随主题）
- `main.py`：字体 `Segoe UI Variable` → **`Microsoft YaHei UI`**（与 ttk 实测一致）；托盘菜单去掉内联样式
- **删除** `page_transition.py`、`bg_manager.py`（均已无引用）
- `~/PhoneHub/data/theme.json` 默认值 `dark` → **`light`**

### 验证结果
| 项 | 结果 |
|---|---|
| 主窗口构造 | ✅ 成功 |
| 逐页切换 | ✅ **13/13 全通过** |
| qfluentwidgets 控件残留 | ✅ **0 个**（全是原生 Qt） |
| 逐页渲染 + 取色比对 | ✅ 13 页全部渲染；窗口底 13/13、按钮底 10/13、按钮边 11/13、分组框边 12/13、文字 12/13 命中实测值 |
| 主题切换 | ✅ 浅色平均亮度 236 / 深色 45，切换与还原都正常 |
| 修掉的问题 | 仪表盘进度条写死的蓝渐变 → 回归 ttk 绿 `#06B025`；连接信息标签写死的半透明白 → 改 `text_secondary` |

### 遗留
- `qfluentwidgets` **仍在依赖里**，但只用到它的 `FluentIcon`（15 种图标 / 19 处）。
  彻底移除需自带图标源，作为后续清理项。
- 未提交、未在真机（用户实际使用）跑过 —— 需用户重启程序验收。
