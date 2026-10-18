# -*- coding: utf-8 -*-
"""扫描 IDXGIFactory1 的 vtable 槽位，找出 EnumAdapters 的真实索引。"""
import ctypes
from ctypes import POINTER, c_void_p, c_uint, c_int, c_ubyte, byref, cast


class GUID(Structure := type("S", (), {})):
    pass


class GUID(ctypes.Structure):
    _fields_ = [("Data1", ctypes.c_ulong), ("Data2", ctypes.c_ushort),
                ("Data3", ctypes.c_ushort), ("Data4", ctypes.c_ubyte * 8)]

    def __init__(self, s):
        s = s.replace("-", "")
        self.Data1 = int(s[0:8], 16)
        self.Data2 = int(s[8:12], 16)
        self.Data3 = int(s[12:16], 16)
        for i in range(8):
            self.Data4[i] = int(s[16 + i * 2:18 + i * 2], 16)


IID = GUID("770AAE78-F26F-4DBA-A829-253C83D1B387")
dxgi = ctypes.windll.dxgi
dxgi.CreateDXGIFactory1.argtypes = [POINTER(GUID), POINTER(c_void_p)]
dxgi.CreateDXGIFactory1.restype = c_int
f = c_void_p()
hr = dxgi.CreateDXGIFactory1(byref(IID), byref(f))
print("CreateDXGIFactory1 hr=%s factory=%s" % (hex(hr & 0xffffffff), f))


def vcall(o, idx, rt, at, *a):
    vt = cast(o, POINTER(POINTER(c_void_p)))[0]
    return ctypes.WINFUNCTYPE(rt, c_void_p, *at)(vt[idx])(o, *a)


for idx in range(0, 16):
    p = c_void_p()
    h = vcall(f, idx, c_int, [c_uint, POINTER(c_void_p)], 0, byref(p))
    print("idx %2d -> hr=%s  p=%s" % (idx, hex(h & 0xffffffff), p))
