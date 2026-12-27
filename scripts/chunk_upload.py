#!/usr/bin/env python3
"""Split a package APK into 8MB chunks for the `packages` orphan branch (jsDelivr, 20MB/file limit).
Usage: chunk_upload.py <id> <version> <apk> [android_release]
Prints the config/packages.json entry (per-chunk size+sha256, cdn/fastly/gcore jsDelivr + GitHub raw four URLs);
chunk files land in ./packages-out/<id>-<version>[-a<android>]/.
Play services must be a single installable APK per variant - never ship the raw zip to users.
Streaming: never holds the whole APK in memory."""
import hashlib, json, os, sys
CHUNK = 8 * 1024 * 1024
def main():
    pid, version, apk = sys.argv[1], sys.argv[2], sys.argv[3]
    android = int(sys.argv[4]) if len(sys.argv) > 4 else None
    outdir = os.path.join('packages-out', f'{pid}-{version}' + (f'-a{android}' if android else ''))
    os.makedirs(outdir, exist_ok=True)
    whole = hashlib.sha256(); total = 0; chunks = []; idx = 0
    with open(apk, 'rb') as src:
        head = src.read(2); assert head == b'PK', 'not an apk/zip'
        src.seek(0)
        while True:
            name = f'part{idx:03d}'; ch = hashlib.sha256(); csize = 0
            with open(os.path.join(outdir, name), 'wb') as out:
                remaining = CHUNK
                while remaining > 0:
                    buf = src.read(min(1 << 20, remaining))
                    if not buf: break
                    out.write(buf); whole.update(buf); ch.update(buf)
                    csize += len(buf); remaining -= len(buf)
            if csize == 0:
                os.remove(os.path.join(outdir, name)); break
            total += csize
            rel = f'{os.path.basename(outdir)}/{name}'
            chunks.append({'size': csize, 'sha256': ch.hexdigest(), 'urls': [
                f'https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/{rel}',
                f'https://fastly.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/{rel}',
                f'https://gcore.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/{rel}',
                f'https://raw.githubusercontent.com/15482105zl-wq/DustGo/packages/{rel}']})
            idx += 1
    entry = {'id': pid, 'version': version, 'size': total,
             'sha256': whole.hexdigest(), 'chunks': chunks}
    if android: entry['android'] = android
    print(json.dumps(entry, ensure_ascii=False, indent=1))
if __name__ == '__main__': main()
