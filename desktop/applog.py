# -*- coding: utf-8 -*-
"""统一日志：**所有** print / logging 输出都落到本地一个日志文件。

    ~/PhoneHub/PhoneHub.log

规则（2026-10-20 用户要求）：
    · 单个文件上限 **100 MB**，写满自动滚动成 `PhoneHub.log.1`、`.2` ……
    · 最多保留 **7 个**历史文件，且超过 **7 天**的旧文件会被自动删掉。

为什么必须有这个模块：
    主程序已改成 `main.pyw`（pythonw 启动，不弹控制台窗口）。
    **pythonw 下 `sys.stdout` / `sys.stderr` 是 `None`**，任何裸 `print()`
    都会抛 `AttributeError: 'NoneType' object has no attribute 'write'`。
    这里把两者换成写日志的流：`print()` 照常可用，内容也一并进日志文件。
    （项目里 print() 用得很多，比如 connection_manager 的 [file] 那几行。）

用法：在**任何**业务模块之前调用一次 `setup()`，重复调用无副作用。
"""

import os
import sys
import time
import logging
from logging.handlers import RotatingFileHandler

# ---------------------------------------------------------------- 常量

LOG_DIR = os.path.join(os.path.expanduser("~"), "PhoneHub")

#: 唯一的日志文件。用户要求「在一个 .log 文件里看过去 7 天」。
LOG_PATH = os.path.join(LOG_DIR, "PhoneHub.log")

#: 单文件上限 100 MB。
MAX_BYTES = 100 * 1024 * 1024

#: 保留 7 个滚动文件（配合下面的「7 天」清理）。
BACKUP_COUNT = 7

#: 超过这么多天的滚动文件直接删掉。
KEEP_DAYS = 7

_LOGGER_NAME = "phonehub"

_configured = False


# ---------------------------------------------------------------- 流重定向


class _StreamToLogger(object):
    """把 `print()` 写进来的内容转成日志调用。

    只实现 print / logging / traceback 真正会用到的几个属性，
    不继承 io.TextIOBase（没必要，而且会拖进一堆抽象方法）。
    """

    encoding = "utf-8"
    errors = "replace"

    def __init__(self, logger, level=logging.INFO):
        self._logger = logger
        self._level = level

    def write(self, msg):
        if not msg:
            return 0
        # print() 经常一次写 "abc" 再写 "\n"；空行没意义，丢掉
        text = str(msg).rstrip("\r\n")
        if text.strip():
            try:
                self._logger.log(self._level, text)
            except Exception:
                pass
        return len(msg)

    def writelines(self, lines):
        for line in lines:
            self.write(line)

    def flush(self):
        for handler in self._logger.handlers:
            try:
                handler.flush()
            except Exception:
                pass

    def isatty(self):
        return False

    def fileno(self):
        # 有些库（colorama 等）会试探性地调它，必须抛得干净
        raise OSError("stream has no fileno")

    def close(self):
        pass


# ---------------------------------------------------------------- 清理


def _prune_old_files(directory, base_name, keep_days):
    """删掉超过 keep_days 天的滚动文件（不看活动文件本身）。"""
    cutoff = time.time() - keep_days * 86400
    try:
        names = os.listdir(directory)
    except OSError:
        return
    for name in names:
        if not name.startswith(base_name + "."):
            continue
        path = os.path.join(directory, name)
        try:
            if os.path.isfile(path) and os.path.getmtime(path) < cutoff:
                os.remove(path)
        except OSError:
            pass


# ---------------------------------------------------------------- 主入口


def setup(level=logging.INFO):
    """初始化日志（幂等）。返回 'phonehub' logger。"""
    global _configured

    logger = logging.getLogger(_LOGGER_NAME)
    logger.setLevel(level)
    # 自己管 handler，别让 root 再写一遍
    logger.propagate = False

    if _configured:
        return logger
    _configured = True

    try:
        os.makedirs(LOG_DIR, exist_ok=True)
    except OSError:
        pass

    # 先清一遍历史文件：超过 7 天的直接删
    _prune_old_files(LOG_DIR, os.path.basename(LOG_PATH), KEEP_DAYS)

    fmt = logging.Formatter("%(asctime)s  %(message)s", datefmt="%Y-%m-%d %H:%M:%S")

    has_file_handler = any(isinstance(h, RotatingFileHandler) for h in logger.handlers)

    if not has_file_handler:
        try:
            file_handler = RotatingFileHandler(
                LOG_PATH,
                maxBytes=MAX_BYTES,
                backupCount=BACKUP_COUNT,
                encoding="utf-8",
            )
            file_handler.setLevel(level)
            file_handler.setFormatter(fmt)
            logger.addHandler(file_handler)
        except Exception:
            # 日志建不起来也绝不能拦住程序启动
            pass

        # ★ 2026-10-23（用户要求）：**日志双写**。
        #   ① ~/PhoneHub/PhoneHub.log        —— 用户看
        #   ② <工程>/desktop/.cache/PhoneHub.log —— Agent 看
        #   为什么必须双写：受限沙箱里用户目录对子进程是只读的（ACL 只有
        #   CodexSandboxUsers:ReadAndExecute），而工程内一定写得进；
        #   两边各留一份，谁都不用去猜"日志到底落没落盘"。
        try:
            _mirror = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                   ".cache", "PhoneHub.log")
            os.makedirs(os.path.dirname(_mirror), exist_ok=True)
            _mh = RotatingFileHandler(
                _mirror,
                maxBytes=MAX_BYTES,
                backupCount=BACKUP_COUNT,
                encoding="utf-8",
            )
            _mh.setLevel(level)
            _mh.setFormatter(fmt)
            logger.addHandler(_mh)
        except Exception:
            pass

    # 控制台 handler：**只在真的有控制台时**加，而且必须绑到原始 stderr。
    # ⚠️ 绝对不能绑 sys.stderr —— 下面会把 sys.stderr 换成 _StreamToLogger，
    #    那样 console handler → sys.stderr → logger → console handler 会无限递归。
    original_stderr = sys.__stderr__
    if original_stderr is not None:
        has_console = any(
            type(h) is logging.StreamHandler and getattr(h, "_phonehub_console", False)
            for h in logger.handlers
        )
        if not has_console:
            try:
                console = logging.StreamHandler(original_stderr)
                console.setLevel(level)
                console.setFormatter(fmt)
                console._phonehub_console = True   # 标记，避免重复添加
                logger.addHandler(console)
            except Exception:
                pass

    # 把 stdout / stderr 接到日志（pythonw 下它们是 None，裸 print 会崩）
    try:
        sys.stdout = _StreamToLogger(logger, logging.INFO)
        sys.stderr = _StreamToLogger(logger, logging.ERROR)
    except Exception:
        pass

    return logger


def get_logger():
    """拿 'phonehub' logger（没初始化过就先初始化）。"""
    return setup()


def log_path():
    """日志文件的绝对路径（设置页展示/「打开日志」用）。"""
    return LOG_PATH
