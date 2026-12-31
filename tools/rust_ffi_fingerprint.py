"""计算各平台 park-ffi 预编译产物的精确输入指纹（源码、嵌入资产与工具链版本）。"""
import argparse
import hashlib
from pathlib import Path
import platform
import subprocess

ROOT = Path(__file__).resolve().parents[1]
SCHEMA_VERSION = 'v1'

SHARED_FILES = (
    'Cargo.toml',
    'Cargo.lock',
    'tools/rust_ffi_fingerprint.py',
    'assets/block-vocabulary.json',
    'assets/public-contract.json',
    'assets/search/TSCharacters.txt',
    'assets/runtime/park_runtime.js',
    'assets/sources/index.json',
)

SHARED_DIRS = (
    'native/park-ffi',
    'native/park-domain',
    'native/park-runtime',
    'native/park-net',
    'native/park-storage',
    'native/park-media',
    'assets/i18n',
)

SKIP_NAMES = {'__pycache__', '.DS_Store', 'target'}


def rustc_version():
    return subprocess.check_output(['rustc', '--version'], cwd=ROOT, text=True).strip()


def xcode_version():
    if platform.system() != 'Darwin':
        return ''
    return ' | '.join(
        line.strip()
        for line in subprocess.check_output(['xcodebuild', '-version'], text=True).splitlines()
        if line.strip()
    )


def _iter_dir_files(directory):
    files = []
    for path in directory.rglob('*'):
        if any(part in SKIP_NAMES for part in path.relative_to(directory).parts):
            continue
        if path.is_file():
            files.append(path)
    return sorted(files, key=lambda p: p.relative_to(ROOT).as_posix())


def compute_fingerprint(kind, spec, *, extra_files=(), extra_tokens=(), include_park_bindgen=True):
    digest = hashlib.sha256()

    def feed(tag, value):
        digest.update(tag.encode('utf8'))
        digest.update(b'\0')
        digest.update(value.encode('utf8') if isinstance(value, str) else value)
        digest.update(b'\0')

    feed('schema', SCHEMA_VERSION)
    feed('kind', kind)
    feed('spec', spec)
    feed('rustc', rustc_version())
    for token in extra_tokens:
        if token:
            feed('token', token)

    paths = [ROOT / rel for rel in (*SHARED_FILES, *extra_files)]
    dirs = list(SHARED_DIRS)
    if include_park_bindgen:
        dirs.append('tools/park-bindgen')
    for rel in dirs:
        paths.extend(_iter_dir_files(ROOT / rel))

    seen = set()
    for path in sorted(paths, key=lambda p: p.relative_to(ROOT).as_posix()):
        rel = path.relative_to(ROOT).as_posix()
        if rel in seen:
            continue
        seen.add(rel)
        feed('file', rel)
        feed('bytes', path.read_bytes())

    return digest.hexdigest()


def android_fingerprint(abis, ndk_name):
    normalized = ','.join(sorted(item.strip() for item in abis.split(',') if item.strip()))
    return compute_fingerprint(
        'android',
        normalized,
        extra_files=('tools/build_android_core.py',),
        extra_tokens=(f'ndk={ndk_name}',),
        include_park_bindgen=True,
    )


def apple_fingerprint(slices):
    normalized = ','.join(sorted(slices))
    return compute_fingerprint(
        'apple',
        normalized,
        extra_files=('tools/build_apple_core.py',),
        extra_tokens=(xcode_version(),),
        include_park_bindgen=True,
    )


def windows_fingerprint(arch):
    return compute_fingerprint(
        'windows',
        arch,
        extra_files=('tools/build_windows_core.py',),
        include_park_bindgen=False,
    )


def main():
    parser = argparse.ArgumentParser(description='输出各平台 park-ffi 预编译产物的精确 SHA-256 指纹')
    sub = parser.add_subparsers(dest='platform', required=True)

    p_android = sub.add_parser('android')
    p_android.add_argument('--abis', required=True)
    p_android.add_argument('--ndk', required=True)

    p_apple = sub.add_parser('apple')
    p_apple.add_argument('--slices', required=True)

    p_windows = sub.add_parser('windows')
    p_windows.add_argument('--arch', required=True, choices=('x64', 'arm64'))

    args = parser.parse_args()
    if args.platform == 'android':
        print(android_fingerprint(args.abis, args.ndk))
    elif args.platform == 'apple':
        slices = [item.strip() for item in args.slices.split(',') if item.strip()]
        print(apple_fingerprint(slices))
    elif args.platform == 'windows':
        print(windows_fingerprint(args.arch))


if __name__ == '__main__':
    main()
