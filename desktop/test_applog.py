# -*- coding: utf-8 -*-
"""applog 自检：日志落盘、print 捕获、100MB/7 天/7 份 参数、pythonw 兼容。

跑法（必须用带 PyQt5 的 3.8）：
    "F:\\Program Files\\python38\\python.exe" desktop\\test_applog.py
"""
import io
import os
import sys
import time
import logging

_HERE = os.path.dirname(os.path.abspath(__file__))
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

FAILED = []


def check(name, ok, detail=None):
    if ok:
        print("[ OK ] %s" % name)
    else:
        print("[FAIL] %s   <- %r" % (name, detail))
        FAILED.append(name)


print("=== 1) 常量符合要求（100MB / 7 份 / 7 天）===")
import applog  # noqa: E402

check("MAX_BYTES = 100 MB", applog.MAX_BYTES == 100 * 1024 * 1024, applog.MAX_BYTES)
check("BACKUP_COUNT = 7", applog.BACKUP_COUNT == 7, applog.BACKUP_COUNT)
check("KEEP_DAYS = 7", applog.KEEP_DAYS == 7, applog.KEEP_DAYS)
check("日志文件以 .log 结尾", applog.LOG_PATH.endswith(".log"), applog.LOG_PATH)

print("\n=== 2) setup() 建好文件 handler ===")
logger = applog.setup()
from logging.handlers import RotatingFileHandler

file_handlers = [h for h in logger.handlers if isinstance(h, RotatingFileHandler)]
check("恰好一个 RotatingFileHandler", len(file_handlers) == 1, logger.handlers)
fh = file_handlers[0]
check("handler 指向 LOG_PATH", os.path.abspath(fh.baseFilename) == os.path.abspath(applog.LOG_PATH),
      fh.baseFilename)
check("handler maxBytes = 100MB", fh.maxBytes == applog.MAX_BYTES, fh.maxBytes)
check("handler backupCount = 7", fh.backupCount == 7, fh.backupCount)

print("\n=== 3) logger.info 能落盘 ===")
marker = "TEST_APPLOG_LOGGER_%d" % int(time.time() * 1000)
logger.info(marker)
for h in logger.handlers:
    try:
        h.flush()
    except Exception:
        pass
_content = io.open(applog.LOG_PATH, encoding="utf-8", errors="replace").read()
check("logger 消息出现在日志文件里", marker in _content)

print("\n=== 4) print() 也被捕获（关键：.pyw 下 print 不能崩）===")
print_marker = "TEST_APPLOG_PRINT_%d" % int(time.time() * 1000)
print(print_marker)
for h in logger.handlers:
    try:
        h.flush()
    except Exception:
        pass
_content = io.open(applog.LOG_PATH, encoding="utf-8", errors="replace").read()
check("print 的内容出现在日志文件里", print_marker in _content)

print("\n=== 5) sys.stdout / sys.stderr 已替换成写日志的流 ===")
check("sys.stdout 不是原生 stdout", not isinstance(sys.stdout, io.TextIOWrapper),
      type(sys.stdout))
check("sys.stderr 不是原生 stderr", not isinstance(sys.stderr, io.TextIOWrapper),
      type(sys.stderr))
check("isatty() 返回 False（很多库靠它判断有没有控制台）", sys.stdout.isatty() is False)

print("\n=== 6) 模拟 pythonw：stdout/stderr 为 None 时 print 不崩 ===")
# 直接构造一条「None 输出流」的路径，验证 _StreamToLogger 兜住了
_old_out, _old_err = sys.stdout, sys.stderr
try:
    sys.stdout = None
    sys.stderr = None
    # .pyw 下 main.pyw 会**最先**调 setup()，所以这里模拟同样的顺序
    globals()["applog"]._configured = False   # 允许重新安装流
    applog.setup()
    print("TEST_APPLOG_PYW_%d" % int(time.time() * 1000))   # 若没兜住，这行会抛 AttributeError
    check("stdout/stderr 为 None 时 print 不崩", True)
    check("setup() 后 sys.stdout 不再是 None", sys.stdout is not None, sys.stdout)
except Exception as e:                                    # noqa: BLE001
    check("stdout/stderr 为 None 时 print 不崩", False, "%s: %s" % (type(e).__name__, e))
finally:
    if sys.stdout is None:
        sys.stdout = _old_out
    if sys.stderr is None:
        sys.stderr = _old_err

print("\n=== 7) 7 天清理：删旧的、留新的 ===")
import tempfile

_tmp_dir = tempfile.mkdtemp(prefix="applog_prune_")
_base = "PhoneHub.log"
_old_file = os.path.join(_tmp_dir, _base + ".3")
_new_file = os.path.join(_tmp_dir, _base + ".1")
_unrelated = os.path.join(_tmp_dir, "other.log.1")
for p in (_old_file, _new_file, _unrelated):
    io.open(p, "w", encoding="utf-8").write("x")
_ten_days_ago = time.time() - 10 * 86400
os.utime(_old_file, (_ten_days_ago, _ten_days_ago))
os.utime(_unrelated, (_ten_days_ago, _ten_days_ago))
applog._prune_old_files(_tmp_dir, _base, applog.KEEP_DAYS)
check("超过 7 天的滚动文件被删", not os.path.exists(_old_file))
check("7 天内的滚动文件保留", os.path.exists(_new_file))
check("别的日志文件不误删", os.path.exists(_unrelated))

print("\n=== 8) setup() 幂等（重复调用不叠加 handler）===")
_before = len(applog.setup().handlers)
for _ in range(3):
    applog.setup()
check("重复 setup() 不新增 handler", len(applog.setup().handlers) == _before,
      (len(applog.setup().handlers), _before))

print("")
if FAILED:
    print("FAILED: %d 项 -> %r" % (len(FAILED), FAILED))
    sys.exit(1)
print("ALL PASS")
