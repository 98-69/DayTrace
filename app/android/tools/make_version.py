"""生成线上版本清单 site/version.json（供“检查更新”使用）。

用法：python make_version.py <输出路径> <版本号> <更新说明文件> [changelog文件]

- 更新说明文件：纯文本，本次版本的全量公告（旧版兼容用，作为 notes 字段）。
- changelog 文件：JSON 数组 [{v, notes}, ...]，新的在前；前端据此按当前版本裁剪，
  只显示比用户当前版本更新的那些版本说明。可选，缺省时 version.json 不含 changelog。
"""
import json
import os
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
    changelog = []
    if len(sys.argv) > 4 and sys.argv[4]:
        try:
            with open(sys.argv[4], encoding='utf-8') as f:
                changelog = json.load(f)
        except Exception:
            changelog = []
    q = ('?sharecode=' + SHARECODE) if SHARECODE else ''
    data = {
        'name': '日迹',
        'version': version,
        'notes': notes,
        'page': BASE + '/' + q,
        'apk': BASE + '/download/riji.apk' + q,
    }
    if changelog:
        data['changelog'] = changelog
    with open(out_path, 'w', encoding='utf-8') as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    print('version.json ->', version, '(changelog %d 条)' % len(changelog))


if __name__ == '__main__':
    main()
