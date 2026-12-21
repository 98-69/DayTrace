"""生成线上版本清单 site/version.json（供“检查更新”使用）。

用法：python make_version.py <输出路径> <版本号> <更新说明文件>
"""
import json
import sys

BASE = 'https://98-69.github.io/DayTrace'
SHARECODE = ''  # 需要分享码的托管才填；GitHub Pages 留空


def main():
    out_path, version, notes_path = sys.argv[1:4]
    try:
        with open(notes_path, encoding='utf-8') as f:
            notes = f.read().strip()
    except Exception:
        notes = ''
    q = ('?sharecode=' + SHARECODE) if SHARECODE else ''
    data = {
        'name': '日迹',
        'version': version,
        'notes': notes,
        'page': BASE + '/' + q,
        'apk': BASE + '/download/riji.apk' + q,
    }
    with open(out_path, 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    print('version.json ->', version)


if __name__ == '__main__':
    main()
