# -*- coding: utf-8 -*-
"""调试：正确读取 IDXGIFactory1 的 vtable。"""
import ctypes
from ctypes import POINTER, c_void_p, c_uint, c_int, c_ubyte, byref, cast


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
print("factory hr=%s f=%s" % (hex(hr & 0xffffffff), f))

pp = cast(f, POINTER(c_void_p))
print("pp[0] (vtable addr) =", pp[0])
vt = cast(pp[0], POINTER(c_void_p))
print("vt[0]=", vt[0], " vt[1]=", vt[1], " vt[3]=", vt[3])

# 用正确姿势调 EnumAdapters(idx=3): HRESULT EnumAdapters(UINT, IDXGIAdapter**)
proto = ctypes.WINFUNCTYPE(c_int, c_void_p, c_uint, POINTER(c_void_p))
fn = proto(vt[3])
p_adapt = c_void_p()
hrA = fn(f, 0, byref(p_adapt))
print("EnumAdapters(0) hr=%s p_adapt=%s" % (hex(hrA & 0xffffffff), p_adapt))
