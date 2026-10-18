# -*- coding: utf-8 -*-
"""在 192.168.3.40（LAPTOP-FC9K8KN0）上执行 PowerShell 命令。

用法：
    python remote.py "命令1" "命令2" ...
    python remote.py -f 脚本.ps1

为什么要这个脚本：Windows 10 自带的 ssh.exe 是 OpenSSH 8.1，而对方是 9.5，
服务端启用了 publickey-hostbound 扩展，8.1 不认识 → 握手到签名阶段就失败
（表现为 Server accepts key 之后 we did not send a packet）。
paramiko 是独立的 SSH 实现，不受这个版本缺陷影响。

命令通过 **base64(UTF-16LE)** 传给 powershell -EncodedCommand，
这样任何引号/中文/换行都不会被 shell 转义破坏。
"""
import base64
import sys
import paramiko

HOST = "192.168.3.40"
PORT = 22
USER = "华为"
KEY = r"F:\PhoneHub\.ssh\id_ed25519_laptop"
# ⚠️ 生成时 -N '""' 让密码短语变成了**两个字面引号**，不是空串
KEY_PW = '""'


def connect():
    k = paramiko.Ed25519Key.from_private_key_file(KEY, password=KEY_PW)
    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(HOST, port=PORT, username=USER, pkey=k, timeout=20,
              allow_agent=False, look_for_keys=False)
    return c


def run(c, script, timeout=180):
    """执行一段 PowerShell 脚本，返回 (stdout, stderr, exit_code)。

    用 -EncodedCommand 传（base64 + UTF-16LE），彻底避开引号/中文转义问题。
    """
    prelude = "[Console]::OutputEncoding=[Text.Encoding]::UTF8;\r\n"
    enc = base64.b64encode((prelude + script).encode("utf-16-le")).decode("ascii")
    si, so, se = c.exec_command("powershell -NoProfile -EncodedCommand " + enc,
                                timeout=timeout)
    out = so.read().decode("utf-8", "replace")
    err = se.read().decode("utf-8", "replace")
    return out, err, so.channel.recv_exit_status()


def main():
    args = sys.argv[1:]
    if not args:
        print(__doc__)
        return 1

    if args[0] == "-f":
        with open(args[1], encoding="utf-8") as f:
            cmds = [f.read()]
    else:
        cmds = args

    c = connect()
    try:
        for cmd in cmds:
            out, err, code = run(c, cmd)
            if out:
                sys.stdout.write(out)
                if not out.endswith("\n"):
                    sys.stdout.write("\n")
            if err.strip():
                sys.stderr.write("[stderr] " + err)
            if code != 0:
                print("[exit %d]" % code)
    finally:
        c.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
