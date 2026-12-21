"""把 aapt2 生成的 APK 骨架、网页资源和 classes.dex 重新封装成一个结构干净的 APK。

Windows 上 aapt2 -A 会把资源路径写成反斜杠，安卓里会找不到文件，
所以这里统一用正斜杠自己写一遍 zip。
"""
import os
import sys
import zipfile

STAMP = (2026, 1, 1, 0, 0, 0)


def add(zout, arcname, data, stored=False):
    zi = zipfile.ZipInfo(arcname, date_time=STAMP)
    zi.external_attr = 0o644 << 16
    zi.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
    zout.writestr(zi, data)


def main():
    base, out, assets_dir, dex_dir = sys.argv[1:5]
    with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, 'w') as zout:
        for item in zin.infolist():
            if item.is_dir():
                continue
            name = item.filename.replace('\\', '/')
            data = zin.read(item.filename)
            add(zout, name, data, stored=(name == 'resources.arsc'))

        for root, _dirs, files in os.walk(assets_dir):
            for f in sorted(files):
                full = os.path.join(root, f)
                rel = os.path.relpath(full, assets_dir).replace('\\', '/')
                with open(full, 'rb') as fh:
                    add(zout, 'assets/' + rel, fh.read())

        for f in sorted(os.listdir(dex_dir)):
            if f.endswith('.dex'):
                with open(os.path.join(dex_dir, f), 'rb') as fh:
                    add(zout, f, fh.read())


if __name__ == '__main__':
    main()
