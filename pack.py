#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 aapt 产出的 base.apk 与 classes.dex 合成一个对齐良好的 APK。
   - resources.arsc / *.png / *.dex 不压缩（Android 11+ 要求 resources.arsc 未压缩且 4 字节对齐）
   - 用 Android 的 alignment extra 字段（0xD935）补齐到 4 字节"""
import os, struct, sys, zipfile

def pad_extra(current, name_len, need_align=4):
    """算出需要塞多少字节的 extra，让数据区从 4 字节对齐的位置开始。"""
    base = current + 30 + name_len
    pad = (-base) % need_align
    if pad == 0:
        return b''
    if pad < 4:           # extra 字段本身也要 4 字节起（id+len）
        pad += need_align
    return struct.pack('<HH', 0xD935, pad - 4) + b'\x00' * (pad - 4)

def build(src_apk, dex, dst_apk):
    zin = zipfile.ZipFile(src_apk)
    items = []
    names = zin.namelist()
    for n in names:
        items.append((n, zin.read(n), n.lower().endswith('.arsc') or n.lower().endswith('.png') or n.lower().endswith('.so')))
    items.append(('classes.dex', open(dex, 'rb').read(), True))
    if os.path.isdir('lib'):
        for root, _dirs, files in os.walk('lib'):
            for fn in files:
                p = os.path.join(root, fn)
                items.append((os.path.relpath(p).replace(os.sep, '/'), open(p, 'rb').read(), False))

    # AndroidManifest 放最前，classes.dex 紧跟，其余保持原顺序
    items.sort(key=lambda x: (0 if x[0] == 'AndroidManifest.xml' else (1 if x[0] == 'classes.dex' else 2)))

    zf = zipfile.ZipFile(dst_apk, 'w')
    for name, data, store in items:
        zi = zipfile.ZipInfo(name, date_time=(1981, 1, 1, 1, 1, 0))
        zi.compress_type = zipfile.ZIP_STORED if store else zipfile.ZIP_DEFLATED
        zi.external_attr = 0o644 << 16
        extra = pad_extra(zf.fp.tell(), len(name.encode())) if store else b''
        zi.extra = extra
        zf.writestr(zi, data)
    zf.close()
    print('packed', dst_apk)

if __name__ == '__main__':
    build(sys.argv[1], sys.argv[2], sys.argv[3])
