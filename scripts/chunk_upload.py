#!/usr/bin/env python3
"""Split a package APK into 8MB chunks for the `packages` orphan branch (jsDelivr, 20MB/file limit).
Usage: chunk_upload.py <id> <version> <apk> [android_release]
Prints the config/packages.json entry; chunk files land in ./packages-out/<id>-<version>/.
Play services must be a single installable APK per variant - never ship the raw zip to users."""
import hashlib, json, os, sys
CHUNK = 8 * 1024 * 1024
def main():
    pid, version, apk = sys.argv[1], sys.argv[2], sys.argv[3]
    android = int(sys.argv[4]) if len(sys.argv) > 4 else None
    data = open(apk, 'rb').read()
    assert data[:2] == b'PK', 'not an apk/zip'
    outdir = os.path.join('packages-out', f'{pid}-{version}' + (f'-a{android}' if android else ''))
    os.makedirs(outdir, exist_ok=True)
    chunks = []
    for i in range(0, len(data), CHUNK):
        name = f'part{i // CHUNK:03d}'
        open(os.path.join(outdir, name), 'wb').write(data[i:i + CHUNK])
        chunks.append(f'https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/{os.path.basename(outdir)}/{name}')
    entry = {'id': pid, 'version': version, 'size': len(data),
             'sha256': hashlib.sha256(data).hexdigest(), 'chunks': chunks}
    if android: entry['android'] = android
    print(json.dumps(entry, ensure_ascii=False, indent=1))
if __name__ == '__main__': main()
