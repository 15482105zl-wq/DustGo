#!/usr/bin/env python3
"""Split a package APK into 8MB chunks for the `packages` orphan branch (jsDelivr, 20MB/file limit).
Usage: chunk_upload.py <id> <version> <apk> [android_release]
Prints the config/packages.json entry (per-chunk size+sha256, cdn/fastly/gcore jsDelivr + GitHub raw four URLs);
chunk files land in ./packages-out/<id>-<version>[-a<android>]/.
Play services must be a single installable APK per variant - never ship the raw zip to users.
Streaming: never holds the whole APK in memory."""
import hashlib, json, os, re, sys
CHUNK = 8 * 1024 * 1024
# Every gate below mirrors the app's isValidPkgEntry (Logic.kt) exactly:
# an entry this script emits must never be one the app rejects, because a
# single bad entry invalidates the whole config for every user.
CONFIG_IDS = {'gsf', 'gms', 'vending', 'gbox', 'gspace'}
MAX_APK_SIZE = 512 * 1024 * 1024
# isConfigVersion: digits with up to 5 dotted groups, optional -<digits>, <=32 chars.
VERSION_RE = re.compile(r'^\d+(\.\d+){0,5}(-\d+)?$')
PART_RE = re.compile(r'^part[0-9]{3}$')

def fail(msg):
    print(f'error: {msg}', file=sys.stderr)
    return 2

def main(argv):
    if len(argv) not in (4, 5):
        print(__doc__.splitlines()[1], file=sys.stderr)
        return 2
    pid, version, apk = argv[1], argv[2], argv[3]
    if pid not in CONFIG_IDS:
        return fail(f'invalid id {pid!r}: app only accepts {sorted(CONFIG_IDS)}; '
                    'any other id invalidates the whole config')
    if len(version) > 32 or not VERSION_RE.match(version):
        return fail(f'invalid version {version!r}: app gate is digits with up to 5 '
                    'dotted groups and optional -<digits>, max 32 chars '
                    '(no letters); a letter version invalidates the whole config')
    android = None
    if len(argv) == 5:
        if not argv[4].isdigit() or not 12 <= int(argv[4]) <= 17:
            return fail(f'invalid android_release {argv[4]!r}: expected an integer in 12..17 (app gate; future releases need an app update first)')
        android = int(argv[4])
    if pid == 'gsf' and android is None:
        return fail('gsf requires android_release 12..17 (app gate: gsf entry '
                    'without android invalidates the whole config)')
    if not os.path.isfile(apk):
        return fail(f'apk not found or not a regular file: {apk}')
    apk_size = os.path.getsize(apk)
    if apk_size == 0:
        return fail(f'apk is empty: {apk}')
    if apk_size > MAX_APK_SIZE:
        return fail(f'apk too large: {apk_size} bytes > app cap {MAX_APK_SIZE} '
                    '(512MiB); an oversize entry invalidates the whole config')

    dirname = f'{pid}-{version}' + (f'-a{android}' if android else '')
    out_root = os.path.realpath('packages-out')
    outdir = os.path.join(out_root, dirname)
    # dirname is built from validated parts only; still refuse anything that
    # would land outside packages-out or follow a pre-planted symlink.
    if os.path.dirname(outdir) != out_root:
        return fail(f'output dir escapes packages-out: {dirname}')
    if os.path.islink(outdir):
        return fail(f'output dir is a symlink, refusing: {outdir}')
    os.makedirs(outdir, exist_ok=True)
    # Drop stale chunks from a previous (possibly larger) run so leftover
    # partNNN files never get uploaded alongside the new set.
    for name in os.listdir(outdir):
        if PART_RE.match(name):
            os.remove(os.path.join(outdir, name))

    whole = hashlib.sha256(); total = 0; chunks = []; idx = 0
    with open(apk, 'rb') as src:
        if src.read(2) != b'PK':
            return fail(f'not an apk/zip (missing PK header): {apk}')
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
            rel = f'{dirname}/{name}'
            chunks.append({'size': csize, 'sha256': ch.hexdigest(), 'urls': [
                f'https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/{rel}',
                f'https://fastly.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/{rel}',
                f'https://gcore.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/{rel}',
                f'https://raw.githubusercontent.com/15482105zl-wq/DustGo/packages/{rel}']})
            idx += 1
    if not chunks or total == 0:
        return fail(f'no data read from apk: {apk}')
    if total != apk_size or total > MAX_APK_SIZE or len(chunks) > 256:
        return fail(f'entry would fail the app gate: size {total}, chunks {len(chunks)}')
    on_disk = sorted(n for n in os.listdir(outdir) if PART_RE.match(n))
    if on_disk != [f'part{i:03d}' for i in range(len(chunks))]:
        return fail(f'chunk files on disk {on_disk} do not match the {len(chunks)} chunks written')
    entry = {'id': pid, 'version': version, 'size': total,
             'sha256': whole.hexdigest(), 'chunks': chunks}
    if android: entry['android'] = android
    print(json.dumps(entry, ensure_ascii=False, indent=1))
    return 0

if __name__ == '__main__':
    sys.exit(main(sys.argv))
