#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按 dex 里对库 R 类的字段引用，重建 androidx.*/com.google.android.material 的 R 类。
   AAR 的 classes.jar 不带 R 类，AGP 会按各库包名生成；我们手工生成一份放进 libr-src/。"""
import re, os, glob, json
from androguard.core.dex import DEX
from loguru import logger
logger.remove()

dex = sys.argv[1] if (sys := __import__('sys')).argv and len(sys.argv) > 1 else 'build/dex/classes.dex'
rjava = 'build/gen/R.java'

lines = open(rjava, encoding='utf-8').read().split('\n')
classes = {}
cur = None
i = 0
while i < len(lines):
    L = lines[i]
    m = re.match(r'    public static final class (\w+) \{', L)
    if m:
        cur = m.group(1); classes[cur] = ({}, {}); i += 1; continue
    if cur and L in ('    }', '    };'):
        cur = None; i += 1; continue
    if cur:
        m = re.match(r'\s*public static final int\[\] (\w+) = \{(.*)', L)
        if m:
            name = m.group(1); buf = m.group(2)
            while '};' not in buf:
                i += 1
                buf += ' ' + lines[i].strip()
            classes[cur][1][name] = re.sub(r'\s+', ' ', buf.split('};')[0]).strip()
            i += 1; continue
        m = re.match(r'\s*public static final int (\w+)\s*=\s*([^;]+);', L)
        if m:
            classes[cur][0][m.group(1)] = m.group(2).strip()
    i += 1

d = DEX(open(dex, 'rb').read())
need = {}
for f in d.get_fields():
    cn = f.get_class_name() or ''
    m = re.match(r'L(.+?)/R\$(\w+);', cn)
    if not m:
        continue
    pkg = m.group(1).replace('/', '.')
    if pkg == 'cn.sxufe.igolib':
        continue
    need.setdefault(pkg, {}).setdefault(m.group(2), set()).add(f.get_name())

os.system('rm -rf libr-src')
missing = []
for pkg, inners in need.items():
    path = os.path.join('libr-src', *pkg.split('.'))
    os.makedirs(path, exist_ok=True)
    out = ['package %s;' % pkg, '', 'public final class R {']
    for inner, names in sorted(inners.items()):
        scalars, arrays = classes.get(inner, ({}, {}))
        body = []
        for nm in sorted(names):
            if nm in scalars:
                body.append('        public static final int %s = %s;' % (nm, scalars[nm]))
            elif nm in arrays:
                body.append('        public static final int[] %s = {%s};' % (nm, arrays[nm]))
            else:
                missing.append('%s.%s' % (inner, nm))
        if body:
            out.append('    public static final class %s {' % inner)
            out.extend(body)
            out.append('    }')
    out.append('}')
    open(os.path.join(path, 'R.java'), 'w', encoding='utf-8').write('\n'.join(out))
print('libr-src: %d packages, missing names: %d %s' % (len(need), len(missing), missing[:6]))
