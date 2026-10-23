# -*- coding: utf-8 -*-
"""把「发送到手机」装进 Windows 右键菜单的「发送到」子菜单。

【用户要的效果】
资源管理器里右键一个（或几个）文件 → 发送到 → PhoneHub 发送到手机，
电脑端就把这些文件推给手机（复用已有的 PC→手机 文件传输通道）。

【怎么实现】
Windows 的「发送到」菜单就是下面这个文件夹里的**快捷方式**：
    %APPDATA%\\Microsoft\\Windows\\SendTo
所以只要往里面放一个指向 `send_to_phone.py` 的 .lnk 即可。

⚠️ 这里**只放 .lnk，不要放 .bat / .cmd**：
    SendTo 目录是按「快捷方式」解析的，.bat 在部分系统版本上根本不显示，
    用户会以为功能没装上（排查起来还很绕）。
    所以 .lnk 用 PowerShell 的 WScript.Shell COM 生成。

【为什么指向 pythonw.exe】
右键「发送到」不该闪出黑框。用 pythonw.exe 就没有控制台；
失败时怎么提示用户？由 `send_to_phone.py` 里的 Win32 MessageBox 负责 ——
那是个系统弹窗，不需要控制台。

【安装/卸载】
    python desktop\\sendto_menu.py install     # 装上
    python desktop\\sendto_menu.py uninstall   # 摘掉
    python desktop\\sendto_menu.py status      # 看装没装
设置页「右键菜单」卡片里也有同样的按钮。

⚠️ 本模块只被主程序/命令行调用，**不要 import PyQt5**：
    设置页导入它没问题，但命令行 `python sendto_menu.py install` 时
    不希望因为缺 GUI 依赖而失败。
"""
import os
import subprocess
import sys

_HERE = os.path.dirname(os.path.abspath(__file__))
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

import toolpaths  # noqa: E402  （工程内路径解析的唯一入口）

#: 右键菜单里显示的名字（.lnk 文件名去掉扩展名就是菜单项文字）
MENU_NAME = "PhoneHub 发送到手机"

#: 实际执行体
ACTION_SCRIPT = os.path.join(_HERE, "send_to_phone.py")

#: 菜单项图标（工程内自带；不存在就不设，用解释器默认图标）
ICON = os.path.join(_HERE, "icon.ico")


def sendto_dir():
    """返回 Windows「发送到」文件夹的绝对路径；拿不到 APPDATA 时返回 None。"""
    appdata = os.environ.get("APPDATA")
    if not appdata:
        return None
    return os.path.join(appdata, "Microsoft", "Windows", "SendTo")


def lnk_path():
    """返回菜单项 .lnk 的完整路径；无法确定目录时返回 None。"""
    d = sendto_dir()
    if not d:
        return None
    return os.path.join(d, MENU_NAME + ".lnk")


def is_installed():
    """菜单项是否已经装上（只检查 .lnk 在不在）。"""
    p = lnk_path()
    return bool(p) and os.path.exists(p)


def _ps_quote(s):
    """把字符串安全地嵌进 PowerShell 单引号字符串（内部单引号要写两遍）。"""
    return "'" + str(s).replace("'", "''") + "'"


def _run_powershell(command):
    """执行一段 PowerShell，返回 (returncode, stdout+stderr)。

    ⚠️ 用 -NoProfile 避免用户 profile 里的输出/报错干扰；
      -ExecutionPolicy Bypass 只是为了万一（我们走的是 -Command，不落 .ps1 文件）。
    """
    try:
        r = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive",
             "-ExecutionPolicy", "Bypass", "-Command", command],
            capture_output=True, text=True, timeout=30,
        )
        return r.returncode, (r.stdout or "") + (r.stderr or "")
    except FileNotFoundError:
        return 1, "找不到 powershell.exe"
    except subprocess.TimeoutExpired:
        return 1, "PowerShell 超时"


def install():
    """创建（或覆盖）「发送到」菜单项。返回 (ok, 给用户看的中文消息)。"""
    d = sendto_dir()
    lnk = lnk_path()
    if not d or not lnk:
        return False, "拿不到「发送到」文件夹路径（APPDATA 环境变量缺失）。"
    if not os.path.exists(ACTION_SCRIPT):
        return False, "缺少执行脚本：%s" % ACTION_SCRIPT
    pythonw = toolpaths.pythonw()
    if not pythonw:
        return False, "找不到 Python 解释器，无法创建菜单项。"
    try:
        os.makedirs(d, exist_ok=True)
    except OSError as e:
        return False, "创建「发送到」文件夹失败：%s" % e

    # ⚠️ Arguments 里的脚本路径要**带引号**：工程路径可能含空格（本机就是 F:\PhoneHub，
    #    但用户可能把工程放在 "D:\My Tools\PhoneHub"）。不带引号会被拆成两个参数。
    #    Windows 会把用户选中的文件路径**追加**在这个 Arguments 后面。
    icon_line = ""
    if os.path.exists(ICON):
        icon_line = "$sc.IconLocation = %s; " % _ps_quote(ICON + ",0")
    cmd = (
        "$ws = New-Object -ComObject WScript.Shell; "
        "$sc = $ws.CreateShortcut(%s); "
        "$sc.TargetPath = %s; "
        "$sc.Arguments = %s; "
        "$sc.WorkingDirectory = %s; "
        "$sc.Description = %s; "
        "%s"
        "$sc.Save()"
    ) % (
        _ps_quote(lnk),
        _ps_quote(pythonw),
        _ps_quote('"%s"' % ACTION_SCRIPT),
        _ps_quote(_HERE),
        _ps_quote("PhoneHub：把选中的文件发送到手机"),
        icon_line,
    )
    code, out = _run_powershell(cmd)
    if code != 0 or not os.path.exists(lnk):
        return False, "创建快捷方式失败：%s" % (out.strip() or "未知错误")
    return True, "已添加到右键「发送到」菜单：%s" % MENU_NAME


def uninstall():
    """删除菜单项。返回 (ok, 消息)。没装过也算成功（幂等）。"""
    lnk = lnk_path()
    if not lnk:
        return False, "拿不到「发送到」文件夹路径（APPDATA 环境变量缺失）。"
    if not os.path.exists(lnk):
        return True, "右键菜单项本来就没有，无需移除。"
    try:
        os.remove(lnk)
        return True, "已从右键「发送到」菜单移除。"
    except OSError as e:
        return False, "移除失败：%s" % e


def status():
    """给设置页/命令行用的一句话状态。"""
    if is_installed():
        return "已添加：右键 → 发送到 → %s" % MENU_NAME
    return "未添加"


if __name__ == "__main__":
    action = (sys.argv[1] if len(sys.argv) > 1 else "status").strip().lower()
    if action == "install":
        _ok, _msg = install()
    elif action == "uninstall":
        _ok, _msg = uninstall()
    elif action == "status":
        _ok, _msg = True, status()
    else:
        _ok, _msg = False, "用法: sendto_menu.py [install|uninstall|status]"
    print(("[OK] " if _ok else "[失败] ") + _msg)
    sys.exit(0 if _ok else 1)
