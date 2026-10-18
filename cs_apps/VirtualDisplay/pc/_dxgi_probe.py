# -*- coding: utf-8 -*-
"""DXGI Desktop Duplication 可行性探测（调试版：打印每步 hr）。"""
import ctypes, sys
from ctypes import wintypes, POINTER, c_void_p, c_uint, c_int, c_long, c_wchar, c_ubyte, Structure, byref, cast

sys.path.insert(0, r"F:\PhoneHub\cs_apps\VirtualDisplay\pc")
import server as S

dxgi = ctypes.windll.dxgi
d3d11 = ctypes.windll.d3d11


class GUID(Structure):
    _fields_ = [("Data1", ctypes.c_ulong), ("Data2", ctypes.c_ushort),
                ("Data3", ctypes.c_ushort), ("Data4", ctypes.c_ubyte * 8)]

    def __init__(self, s):
        s = s.replace("-", "")
        self.Data1 = int(s[0:8], 16)
        self.Data2 = int(s[8:12], 16)
        self.Data3 = int(s[12:16], 16)
        for i in range(8):
            self.Data4[i] = int(s[16 + i * 2:18 + i * 2], 16)


IID_IDXGIFactory1 = GUID("770AAE78-F26F-4DBA-A829-253C83D1B387")
IID_IDXGIOutput1 = GUID("00CDDEA8-939B-4B83-A8BB-1D8C4D6FE577")


def vcall(obj, idx, restype, argtypes, *args):
    vtbl = cast(obj, POINTER(POINTER(c_void_p)))[0]
    proto = ctypes.WINFUNCTYPE(restype, c_void_p, *argtypes)
    return proto(vtbl[idx])(obj, *args)


class RECT(Structure):
    _fields_ = [("left", c_long), ("top", c_long), ("right", c_long), ("bottom", c_long)]


class DXGI_OUTPUT_DESC(Structure):
    _fields_ = [("DeviceName", c_wchar * 32), ("DesktopCoordinates", RECT),
                ("AttachedToDesktop", c_int), ("Rotation", c_int)]


print("== 当前显示器拓扑 ==")
for m in S.list_monitors(force=True):
    print("  #%d %-24s %dx%d @(%d,%d) primary=%s virtual=%s"
          % (m["index"], m["name"] or "?", m["width"], m["height"], m["left"], m["top"],
             m["primary"], m["virtual"]))
virt = [(m["left"], m["top"], m["width"], m["height"]) for m in S.list_monitors(force=True) if m["virtual"]]

CreateDXGIFactory1 = dxgi.CreateDXGIFactory1
CreateDXGIFactory1.argtypes = [POINTER(GUID), POINTER(c_void_p)]
CreateDXGIFactory1.restype = c_int
factory = c_void_p()
hr = CreateDXGIFactory1(byref(IID_IDXGIFactory1), byref(factory))
print("CreateDXGIFactory1 hr=%s factory=%s" % (hex(hr & 0xffffffff), factory))


def enum_adapter(i):
    p_adapt = c_void_p()
    for idx in (3, 8):  # EnumAdapters, EnumAdapters1
        h = vcall(factory, idx, c_int, [c_uint, POINTER(c_void_p)], i, byref(p_adapt))
        if h == 0 and p_adapt:
            return p_adapt, idx
    return None, None


i = 0
while True:
    p_adapt, used = enum_adapter(i)
    if not p_adapt:
        print("  adapter %d: 无 (EnumAdapters/EnumAdapters1 均失败)" % i)
        break
    print("  -- adapter %d (via idx %s) --" % (i, used))
    j = 0
    while True:
        p_out = c_void_p()
        h2 = vcall(p_adapt, 3, c_int, [c_uint, POINTER(c_void_p)], j, byref(p_out))  # EnumOutputs
        if h2 != 0 or not p_out:
            break
        desc = DXGI_OUTPUT_DESC()
        h3 = vcall(p_out, 3, c_int, [POINTER(DXGI_OUTPUT_DESC)], byref(desc))  # GetDesc
        rc = (desc.DesktopCoordinates.left, desc.DesktopCoordinates.top,
              desc.DesktopCoordinates.right - desc.DesktopCoordinates.left,
              desc.DesktopCoordinates.bottom - desc.DesktopCoordinates.top)
        print("     output %d: rect=%s attached=%d name=%s"
              % (j, rc, desc.AttachedToDesktop, desc.DeviceName))
        # DuplicateOutput 可行性
        dev = c_void_p(); fl = c_int(); ctx = c_void_p()
        FEAT = c_int(0xB000)
        hd = d3d11.D3D11CreateDevice(p_adapt, 0, None, 0x20, byref(FEAT), 1, 7,
                                     byref(dev), byref(fl), byref(ctx))
        if hd == 0 and dev:
            p_out1 = c_void_p()
            qh = vcall(p_out, 0, c_int, [POINTER(GUID), POINTER(c_void_p)],
                       byref(IID_IDXGIOutput1), byref(p_out1))
            if qh == 0 and p_out1:
                p_dupl = c_void_p()
                dh = vcall(p_out1, 16, c_int, [c_void_p, POINTER(c_void_p)], dev, byref(p_dupl))
                is_v = rc in virt
                print("        DuplicateOutput hr=%s %s" % (hex(dh & 0xffffffff), "[虚拟屏]" if is_v else ""))
                if p_dupl:
                    vcall(p_dupl, 2, None, [])
            else:
                print("        QI IDXGIOutput1 hr=%s" % hex(qh & 0xffffffff))
            if dev:
                vcall(dev, 2, None, [])
            if ctx:
                vcall(ctx, 2, None, [])
        else:
            print("        D3D11CreateDevice hr=%s" % hex(hd & 0xffffffff))
        vcall(p_out, 2, None, [])
        j += 1
    vcall(p_adapt, 2, None, [])
    i += 1
print("=== 探测完成 ===")
