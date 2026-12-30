#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""一键准备构建依赖（只在第一次跑）：

  Android 官方构件  build-tools r34（d8/apksigner）、platform-33（给 aapt）、platform-35（给 javac）
  Material Components 1.6.1 及其 androidx 依赖（解 AAR → mdc-jars/ + res_mdc/，并对 aapt v1 做兼容改写）
  onnxruntime-android 16.3（→ jni/ort-classes.jar + lib/arm64-v8a/*.so）
  ddddocr 的 common.onnx + CHARSET_BETA 字符集映射（→ assets/）

用法：python3 tools/bootstrap.py
"""
import io, os, re, sys, zipfile, urllib.request, ast, json, shutil

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEPS = os.path.join(ROOT, 'deps')
GOOGLE = 'https://dl.google.com/dl/android/maven2/'
CENTRAL = 'https://repo1.maven.org/maven2/'
ANDROID_REPO = 'https://dl.google.com/android/repository/'

BUILD_TOOLS_ZIP = ANDROID_REPO + 'build-tools_r34-linux.zip'
PLATFORM_AAPT_ZIP = ANDROID_REPO + 'platform-33_r02.zip'
PLATFORM_JAVAC_ZIP = ANDROID_REPO + 'platform-35_r01.zip'
ONNXRUNTIME = 'com.microsoft.onnxruntime:onnxruntime-android:1.16.3'


def log(*a):
    print(*a, flush=True)


def fetch(url, dest, tries=3):
    if os.path.exists(dest) and os.path.getsize(dest) > 0:
        return True
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    last = None
    for _ in range(tries):
        try:
            with urllib.request.urlopen(url, timeout=120) as r, open(dest, 'wb') as f:
                shutil.copyfileobj(r, f)
            return True
        except Exception as e:      # noqa
            last = e
    log('  ! 下载失败', url, last)
    if os.path.exists(dest):
        os.remove(dest)
    return False


# ---------------------------------------------------------------- Android SDK 构件

def android_pieces():
    zip_bt = os.path.join(DEPS, 'build-tools_r34.zip')
    if fetch(BUILD_TOOLS_ZIP, zip_bt) and not os.path.isdir(os.path.join(DEPS, 'build-tools')):
        with zipfile.ZipFile(zip_bt) as z:
            z.extractall(os.path.join(DEPS, 'build-tools'))
        log('  build-tools →', os.path.join(DEPS, 'build-tools'))
    zip_p33 = os.path.join(DEPS, 'platform-33.zip')
    if fetch(PLATFORM_AAPT_ZIP, zip_p33) and not os.path.isdir(os.path.join(DEPS, 'platform-33')):
        with zipfile.ZipFile(zip_p33) as z:
            z.extractall(os.path.join(DEPS, 'platform-33'))
        log('  platform-33 →', os.path.join(DEPS, 'platform-33'))
    zip_p35 = os.path.join(DEPS, 'platform-35.zip')
    if fetch(PLATFORM_JAVAC_ZIP, zip_p35) and not os.path.isdir(os.path.join(DEPS, 'platform-35')):
        with zipfile.ZipFile(zip_p35) as z:
            z.extractall(os.path.join(DEPS, 'platform-35'))
        log('  platform-35 →', os.path.join(DEPS, 'platform-35'))


# ---------------------------------------------------------------- Material / androidx

def maven_path(group, art, ver):
    return '%s/%s/%s/%s-%s' % (group.replace('.', '/'), art, ver, art, ver)


def resolve_mdc():
    jars_dir = os.path.join(ROOT, 'mdc-jars')
    res_dir = os.path.join(ROOT, 'res_mdc')
    os.makedirs(jars_dir, exist_ok=True)
    os.makedirs(res_dir, exist_ok=True)
    deps = [l.strip() for l in open(os.path.join(ROOT, 'tools', 'deps.txt'), encoding='utf-8') if l.strip() and not l.startswith('#')]
    got = 0
    for d in deps:
        group, art, ver = d.split(':')
        base = maven_path(group, art, ver)
        tmp = os.path.join(DEPS, 'maven', os.path.basename(base))
        ok = fetch(GOOGLE + base + '.aar', tmp + '.aar') or fetch(CENTRAL + base + '.aar', tmp + '.aar')
        if not ok:
            ok = fetch(GOOGLE + base + '.jar', tmp + '.jar') or fetch(CENTRAL + base + '.jar', tmp + '.jar')
        if not ok:
            log('  ! 缺依赖', d)
            continue
        got += 1
        if os.path.exists(tmp + '.aar'):
            merge_aar(tmp + '.aar', art + '-' + ver, jars_dir, res_dir)
        else:
            shutil.copy(tmp + '.jar', os.path.join(jars_dir, '%s-%s.jar' % (art, ver)))
    log('  Material/androidx 依赖：%d/%d' % (got, len(deps)))
    prep_values(res_dir)
    gen_ids(res_dir)


def merge_aar(aar_path, name, jars_dir, res_dir):
    with zipfile.ZipFile(aar_path) as z:
        names = z.namelist()
        if 'classes.jar' in names:
            open(os.path.join(jars_dir, name + '.jar'), 'wb').write(z.read('classes.jar'))
        for n in names:
            if not n.startswith('res/') or n.endswith('/'):
                continue
            parts = n.split('/')
            if len(parts) < 3:
                continue
            d = os.path.join(res_dir, parts[1])
            os.makedirs(d, exist_ok=True)
            dest = os.path.join(d, parts[2])
            if os.path.exists(dest):
                dest = os.path.join(d, name.replace('-', '_') + '_' + parts[2])
            open(dest, 'wb').write(z.read(n))


def prep_values(res_dir):
    """把 aapt2 专属写法改成 aapt v1 能吃的（只针对 values 目录）。"""
    import glob
    n = 0
    for path in glob.glob(os.path.join(res_dir, 'values*', '*.xml')):
        s = open(path, encoding='utf-8').read()
        o = s
        # <macro name="x">V</macro> -> 内联
        macros = dict((m.group(1), m.group(2).strip()) for m in re.finditer(r'<macro\s+name="([^"]+)"\s*>(.*?)</macro>\s*', s, re.S))
        if macros:
            s = re.sub(r'<macro\s+name="[^"]+"\s*>.*?</macro>\s*', '', s, flags=re.S)
            s = re.sub(r'@macro/([A-Za-z0-9_]+)', lambda m: macros.get(m.group(1), m.group(0)), s)
        # <id name="x"/> -> <item type="id" name="x"/>
        s = re.sub(r'<id\s+name="([^"]+)"\s*/>', r'<item type="id" name="\1"/>', s)
        # 框架属性去掉 format（aapt v1 不允许重复声明 android:*）
        s = re.sub(r'<attr\s+format="[^"]*"\s+name="(android:[^"]+)"\s*/>', r'<attr name="\1"/>', s)
        # 百分号 dimen -> 0dp
        s = re.sub(r'(<dimen\s+name="[^"]+"\s*>)\s*\d+%\s*(</dimen>)', r'\1 0dp\2', s)
        if s != o:
            open(path, 'w', encoding='utf-8').write(s)
            n += 1
    log('  values 预处理 %d 个文件' % n)


def gen_ids(res_dir):
    """aapt v1 不支持跨文件 @id 解析：把所有 @+id 补进一个 ids.xml。"""
    import glob
    defined = set()
    for f in glob.glob(os.path.join(res_dir, 'values*', '*.xml')):
        s = open(f, encoding='utf-8', errors='ignore').read()
        defined.update(re.findall(r'<item\s+type="id"\s+name="([^"]+)"', s))
        defined.update(re.findall(r'<item\s+name="([^"]+)"\s+type="id"\s*/>', s))
    ids = set()
    for f in glob.glob(os.path.join(res_dir, '**', '*.xml'), recursive=True):
        s = open(f, encoding='utf-8', errors='ignore').read()
        ids.update(re.findall(r'@\+id/([A-Za-z0-9_]+)', s))
    missing = sorted(ids - defined)
    out = ['<?xml version="1.0" encoding="utf-8"?>', '<resources>']
    out += ['    <item type="id" name="%s"/>' % i for i in missing]
    out.append('</resources>')
    open(os.path.join(res_dir, 'values', 'zz_generated_ids.xml'), 'w', encoding='utf-8').write('\n'.join(out))
    log('  补 id %d 个' % len(missing))


# ---------------------------------------------------------------- onnxruntime

def resolve_ort():
    group, art, ver = ONNXRUNTIME.split(':')
    base = maven_path(group, art, ver)
    aar = os.path.join(DEPS, 'onnxruntime-android.aar')
    if not fetch(GOOGLE + base + '.aar', aar) and not fetch(CENTRAL + base + '.aar', aar):
        log('  ! onnxruntime 下载失败')
        return
    jni_dir = os.path.join(ROOT, 'jni')
    lib_dir = os.path.join(ROOT, 'lib', 'arm64-v8a')
    os.makedirs(jni_dir, exist_ok=True)
    os.makedirs(lib_dir, exist_ok=True)
    with zipfile.ZipFile(aar) as z:
        open(os.path.join(jni_dir, 'ort-classes.jar'), 'wb').write(z.read('classes.jar'))
        for n in z.namelist():
            if n.startswith('jni/arm64-v8a/') and n.endswith('.so'):
                open(os.path.join(lib_dir, os.path.basename(n)), 'wb').write(z.read(n))
    log('  onnxruntime → jni/ort-classes.jar + lib/arm64-v8a/*.so')


# ---------------------------------------------------------------- ddddocr 模型

def resolve_ddddocr():
    model = os.path.join(ROOT, 'assets', 'ddddocr.onnx')
    charset = os.path.join(ROOT, 'assets', 'dddd_charset.txt')
    if os.path.exists(model) and os.path.exists(charset):
        return
    try:
        with urllib.request.urlopen('https://pypi.org/pypi/ddddocr/json', timeout=60) as r:
            meta = json.load(r)
        version = meta['info']['version']
        whl = [u for u in meta['releases'][version] if u['filename'].endswith('.whl')][0]
        url = whl['url']
    except Exception as e:   # noqa
        log('  ! 查询 ddddocr 失败：', e)
        return
    dest = os.path.join(DEPS, 'ddddocr.whl')
    if not fetch(url, dest):
        return
    os.makedirs(os.path.join(ROOT, 'assets'), exist_ok=True)
    with zipfile.ZipFile(dest) as z:
        for n in z.namelist():
            if n.endswith('/common.onnx'):
                open(model, 'wb').write(z.read(n))
                log('  ddddocr.onnx ←', n)
            if n.endswith('/charsets.py'):
                src = z.read(n).decode('utf-8')
                tree = ast.parse(src)
                beta = None
                for node in tree.body:
                    if isinstance(node, ast.Assign) and getattr(node.targets[0], 'id', '') == 'CHARSET_BETA':
                        beta = ast.literal_eval(node.value)
                if beta:
                    alpha = set('0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ')
                    rows = [(i, c) for i, c in enumerate(beta) if c in alpha and len(c) == 1]
                    with open(charset, 'w', encoding='utf-8') as f:
                        for i, c in rows:
                            f.write('%d\t%s\n' % (i, c))
                    log('  dddd_charset.txt ← CHARSET_BETA（%d 条）' % len(rows))


def main():
    os.makedirs(DEPS, exist_ok=True)
    log('[1/4] Android SDK 构件')
    android_pieces()
    log('[2/4] Material Components 1.6.1 + androidx')
    resolve_mdc()
    log('[3/4] onnxruntime-android')
    resolve_ort()
    log('[4/4] ddddocr 模型')
    resolve_ddddocr()
    log('依赖准备完成。接下来：./build.sh（需要系统里有 aapt：apt-get install -y aapt）')


if __name__ == '__main__':
    main()
