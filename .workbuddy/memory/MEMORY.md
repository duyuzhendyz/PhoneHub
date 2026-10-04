# PhoneHub 项目长期记忆（精简版）

> 详细踩坑记录见同目录 **`PITFALLS.md`**（音频/隧道、UI 细节、public.xml、splash、反射、真机调试）。
> 本文件只放「每次动手都必须先过一遍」的高频铁律。

## 一、协作铁律（最高优先级）
- **只有用户明确要求才算任务**；自己生成的计划 ⬜ 不是任务。用户说「继续」= 继续手上事。**每批交办做完先汇报做完没**，别开新战场。
- **动手前先确认是不是「当初特意去掉的」**（grep `已按需求\|已移除\|按需求去掉\|已去掉\|暂时禁用\|【禁止删除】`）：远程文件管理多选框、下载通知取消系列、手机端多选/长按/Tab 栏均已作废/移除，别擅自恢复。`【禁止删除】PAW…` 注释必须保留。已删文档（`优化.md`/`路线图.md`）别再找。
- **别搞复杂，只要他要的**——给清单就给清单，别附扫描/分析/建议。
- **真机测试用户自己做**；PC 侧用合成数据/离屏自验。任务完成即止，不写冗长收尾。
- **拿到现象再动手，别靠猜**：遇到「还是 / 依旧」类反馈，先问清具体现象；闪退先取堆栈（`adb logcat -d -b crash` / `dumpsys dropbox --print`）；**抓不到证据就直说抓不到**，别拿推测当结论连续改几版。
- **做组件先 grep 同类页面照抄**，别自己发明方案。

## 二、Git / 工作区
- 远端 `github.com/duyuzhendyz/PhoneHub.git` master，**仓库已私有**（2026-09-26）。推送：`git -c credential.helper= -c credential.helper=manager push origin master`；**成功一律看 `git ls-remote`**（私有仓库下不带 helper 会卡住等密码）。凭据在 Windows 凭据管理器。
- 改仓库设置走 REST API（本机**没装 `gh`**）：token 从 `credential fill` 返回的 `password=`（40 位 PAT）取，`curl --ssl-no-revoke -X PATCH -H "Authorization: Bearer $TOKEN" https://api.github.com/repos/duyuzhendyz/PhoneHub -d '{"private":true}'`。**别打印 token**。Windows curl 不认 bash 路径（`-o /c/...` 会写歪）。
- **绝不要手写 `.git/packed-refs`**（`\n`→`\r\n` 会毁掉全部引用）。**提交不用 `git add -A`**：`cs_apps/` 只本地保留（未跟踪），用显式路径 add。
- **工作区会被外部整目录删除**（非我删）→ 大改动尽早提交；恢复用 `git diff --name-only --diff-filter=D -z` 分批 `git checkout --`，**禁止 `git checkout -- .`**。
- `.workbuddy-ai` 是指向 `.workbuddy` 的 junction；`.workbuddy-ai/` 已进 `.gitignore`，别删这行。

## 三、构建 / 运行环境
- **gradle 必须从 `F:\PhoneHub` 跑**（`C:\PhoneHub` 是 junction，报 `assembleDebug not found`）。Kotlin daemon 被杀 → 加 `-Pkotlin.compiler.execution.strategy=in-process`（必须 `-P`）；编译失败别连着 install。
- **改了 `public.xml`（增删 id）必须 `gradle clean assembleDebug`**（增量编译缓存 R 类 → `NoSuchFieldError`）。
- 沙箱 shell 开头：`export PATH="/c/Users/Administrator/.workbuddy/binaries/PortableGit/versions/1.2.0/usr/bin:/c/Windows/System32:/c/Windows:$PATH"`
- **Python 用系统 3.8**：`F:/Program Files/python38/python.exe`，`py_compile` 查语法。ffmpeg 在 `desktop/ffmpeg/bin/ffmpeg.exe`。`desktop/settings.json` 只有 `secret_token`（默认 `541881452418845`），两端一致。
- **桌面端改动必须重启程序才生效**。外网 `curl` 必须 `--ssl-no-revoke`；内嵌网页兼容 **Chromium 83**（`inset:0` 87+ / `flex gap` 84+ 失效）。
- junction 坑：`open()` / `adb.exe` 不跟随 `C:\PhoneHub`，用 `F:/`。

## 四、真机 / 端口
- 真机荣耀 9X Android10：`adb` 在 `android-sdk/platform-tools`，**daemon 每次 Bash 被回收** → connect 与后续同一条命令。**EMUI 吞 Logcat** → 只看落盘：手机 `PHlog.txt`、桌面 `~/PhoneHub/log_desktop.txt`。
- 端口：**58627** 主(Flask) / **5423** 投屏 / **4598-4599** 电脑声音网页 / **5678** LiveMap / **1845** web_pcscreen。
- **隧道下每个服务端口都要「两处适配」**：①电脑端 handler 兼容 `/<端口>` 前缀；②手机端地址按当前通道推导（PAW → `<隧道根>/<端口>`、ADB → `127.0.0.1:<端口>`、WiFi → `<电脑IP>:<端口>`），别写死局域网 IP。
- **Cloudflare 两端禁止自动获取公网地址，只能用户手填**。

## 五、Android 主题 / UI 硬规则（详版见 PITFALLS.md §D）
- AppTheme = `Theme.Material3.Dark.NoActionBar`；按钮底色**唯一色源 = `?attr/colorPrimary`（#A9C7FF）**，**不要用 `AppBackground.accent`**（accent 只做点击/选中反馈）。
- M3 下 `<Button>` = MaterialButton，改底色**只能用 `backgroundTintList`**；⚠️ **绝不「先 `backgroundTintList=TRANSPARENT` 再 `setBackground`」**（背景整片消失、只剩一行字）。封装：`applyDarkTheme()` / `applySolidStyle()`。
- 弹窗一律 `MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Material3_MaterialAlertDialog)`。Switch 不写死 `thumbTint`/`trackTint`。下拉框 `backgroundTint=colorPrimary` + `popupBackground=colorSurface`。SeekBar 必须显式配色。
- **新增 id 的正确流程**（2026-10-04 定，**务必照做**）：⚠️ id 段**不保证「z 前缀都在末尾」**
  —— 可能已有 `zSetup*` 之类占着靠后的编号，「z 前缀天然排最后」这个想当然的认知会让编号顶乱、
  甚至造成 id 值重复（2026-10-04 实测踩中）。
  1. 先 `grep 'type="id"' public.xml | tail -8` **确认真实末尾**；
  2. 新 id **接在末尾 + 续编号**；
  3. 名字必须**真的排在最后一个已有 id 之后**（末尾若是 `zSetup*` 就用 `zTone*`，T > S）；
  4. **字母序与编号顺序要同时递增**（`zToneHue=e1, zToneLum=e2, zTonePreview=e3, zToneSat=e4, zToneSwatch=e5`），
     不能名字递增而编号乱排；
  5. 改完跑脚本自检**五项**：id 数 / 编号连续 / 字母序无乱序 / 全表 id 唯一 / 老 id 值未变。
  另外：改了 `public.xml` 必须 **`gradle clean assembleDebug`**（增量编译缓存 R 类 →
  `NoSuchFieldError`）。**千万别重排整段。** clean 全量构建 30 分钟左右，别随便触发。
- **overlay（splash / 悬浮控件）必须放成容器最后一个子 View**（FrameLayout 先加的在底层，否则被整个盖住且不报错）。
- **预览/画面区千万别写 `visibility="gone"`**（会被渐显收集跳过 + 占位失衡），空画面显示黑底 + 状态文字。
- **ScrollView 里不用 `0dp+weight`、不放 ListView**；`ScrollView.addView` 不能传自建 LayoutParams。
- 切页渐显 `collectStaggerItems()`：「块组件」整体算一项不下钻（isClickable / 有背景容器 / 预览面）；收无文字 Button 和 EditText；根容器 `depth==0` 不入；`doOnPreDraw` 里置 alpha=0。
- ⚠️ **`mainContainer.getChildAt(1)` 是 `pageContainer` 不是 tab 条**，隐藏/恢复顶栏用 `getChildAt(0)`。
- 图标统一线性矢量 `ic_ph_*.xml`，布局不留 emoji。**`map.html` 有两份要同步**（`app/src/main/assets/` + `desktop/livemap/`）。
- 本机 Bash 小坑：`md5sum` 会 SIGTERM（用 `stat -c%s` + `diff -q`）；`arp -a`/`ipconfig` 是 GBK。**验证 UI 颜色用 screencap + PIL 采样，别肉眼猜**（adb pull 目标写 `F:/...`）。别用 `adb shell input tap` 乱点真机。
