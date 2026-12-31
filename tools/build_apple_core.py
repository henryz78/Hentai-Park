"""在 Xcode 主机上构建 iOS 设备、模拟器和 macOS 的匹配绑定及静态库。"""
import argparse
import os
import json
from pathlib import Path
import platform
import plistlib
import re
import shutil
import subprocess
import tempfile

from rust_ffi_fingerprint import apple_fingerprint

ROOT = Path(__file__).resolve().parents[1]
APPLE = ROOT / 'clients/apple'
CARGO = ROOT / 'build/rust'
SLICES = {
    'iphoneos': ('aarch64-apple-ios',),
    'iphonesimulator': ('aarch64-apple-ios-sim', 'x86_64-apple-ios'),
    'macosx': ('aarch64-apple-darwin', 'x86_64-apple-darwin'),
}
VERIFY_TARGETS = {
    'macOS': ('macosx', 'Debug'),
    'iOS': ('iphoneos', 'Debug-iphoneos'),
    'iOS Simulator': ('iphonesimulator', 'Debug-iphonesimulator'),
}


def run(*args, env=None, cwd=ROOT):
    subprocess.run(args, cwd=cwd, env=env, check=True)


def apple_identity():
    version = re.search(r'^version:\s*(\d+\.\d+\.\d+)\+(\d+)\s*$', (ROOT / 'pubspec.yaml').read_text(encoding='utf8'), re.M)
    if not version:
        raise ValueError('缺少应用版本和构建号')
    return f'MARKETING_VERSION = {version[1]}\nCURRENT_PROJECT_VERSION = {version[2]}\n'


def source_resources(destination):
    directory = ROOT / 'assets/sources'
    destination.mkdir(parents=True)
    index = directory / 'index.json'
    names = [row['file'] for row in json.loads(index.read_bytes())['sources']]
    if len(set(names)) != len(names) or not all(re.fullmatch(r'[\w-]+\.js', name, re.ASCII) for name in names):
        raise ValueError('内置站点清单含无效文件名')
    for name in [index.name, *names]:
        shutil.copyfile(directory / name, destination / name)
    for pack in sorted((ROOT / 'assets/tag_translations').glob('*/*.json')):
        target = destination / 'tag_translations' / pack.parent.name / pack.name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(pack, target)
    terms = destination / 'worldbook_terms'
    terms.mkdir()
    for locale in ('ar','en','es','ja','ko','ru','zh-Hans','zh-Hant'):
        shutil.copyfile(ROOT / 'assets/worldbook_terms' / (locale + '.json'), terms / (locale + '.json'))
    run('node', 'clients/web/scripts/build-polyfills.mjs', destination / 'park_polyfills.js')


def book_resources(destination):
    destination.mkdir(parents=True)
    for index in range(6):
        name = f'park_book_{index}.png'
        shutil.copyfile(ROOT / 'assets/book-art/drawable-nodpi' / name, destination / name)


def verify_resources(resources, bundled):
    files = {path.relative_to(resources) for path in resources.rglob('*') if path.is_file()}
    if not bundled.is_dir() or files != {path.relative_to(bundled) for path in bundled.rglob('*') if path.is_file()}:
        raise ValueError('应用产物内置资源清单与原件不一致')
    for name in files:
        if (bundled / name).read_bytes() != (resources / name).read_bytes():
            raise ValueError(f'应用产物内置资源内容不一致：{name}')


def verify_app_bundle(app, target_name, sdk, resources, book_art, identity):
    contents = app / 'Contents' if target_name == 'macOS' else app
    bundled = contents / 'Resources' if target_name == 'macOS' else contents
    verify_resources(resources, bundled / resources.name)
    verify_resources(book_art, bundled / book_art.name)
    with (contents / 'Info.plist').open('rb') as info:
        metadata = plistlib.load(info)
    if (metadata['DTPlatformName'] != sdk or metadata['CFBundleIdentifier'] != 'com.hentaipark.hentaiPark'
            or metadata['CFBundleShortVersionString'] != identity['MARKETING_VERSION']
            or metadata['CFBundleVersion'] != identity['CURRENT_PROJECT_VERSION']):
        raise ValueError('应用目标平台、安装身份或版本与构建配置不一致')
    executable = (contents / 'MacOS' if target_name == 'macOS' else contents) / metadata['CFBundleExecutable']
    run('xcrun', 'vtool', '-show-build', executable)


def parse_slices(raw):
    requested = [item.strip() for item in raw.split(',') if item.strip()]
    if not requested or len(set(requested)) != len(requested) or any(item not in SLICES for item in requested):
        raise ValueError(f'无效的 Apple 切片配置：{raw}（可选：{", ".join(SLICES)}）')
    return tuple(sdk for sdk in SLICES if sdk in requested)


def build(stage, selected_slices, skip_debug_verify=False):
    common = dict(os.environ, CARGO_TARGET_DIR=str(CARGO), IPHONEOS_DEPLOYMENT_TARGET='15.0',
                  MACOSX_DEPLOYMENT_TARGET='12.0')
    cache_dir = ROOT / 'build/apple-core' / '-'.join(selected_slices)
    fingerprint = apple_fingerprint(selected_slices)
    fingerprint_file = cache_dir / '.fingerprint'
    cached_xcframework = cache_dir / 'park_ffiFFI.xcframework'
    cached_swift = cache_dir / 'park_ffi.swift'
    cache_hit = (
        fingerprint_file.is_file()
        and cached_xcframework.is_dir()
        and cached_swift.is_file()
        and fingerprint_file.read_text(encoding='utf8').strip() == fingerprint
    )

    package = stage / 'ParkCore'
    package.mkdir()
    shutil.copyfile(APPLE / 'Package.swift', package / 'Package.swift')
    shutil.copytree(APPLE / 'Sources', package / 'Sources', ignore=shutil.ignore_patterns('park_ffi.swift'))
    swift = package / 'Sources/ParkCore/park_ffi.swift'
    (package / 'Generated').mkdir()
    output = package / 'Generated/park_ffiFFI.xcframework'

    if cache_hit:
        print(f'复用匹配的 Apple 核心产物（指纹命中：{fingerprint[:12]}）', flush=True)
        shutil.copytree(cached_xcframework, output)
        shutil.copyfile(cached_swift, swift)
    else:
        bindings = stage / 'bindings'
        headers = stage / 'headers'
        headers.mkdir()
        framework_inputs = []
        for sdk in selected_slices:
            targets = SLICES[sdk]
            sysroot = subprocess.check_output(['xcrun', '--sdk', sdk, '--show-sdk-path'], text=True).strip()
            libraries = []
            for target in targets:
                env = dict(common, SDKROOT=sysroot)
                run('cargo', 'build', '--locked', '--release', '-p', 'park-ffi', '--target', target, env=env)
                rust_out = CARGO / target / 'release'
                libraries.append(rust_out / 'libpark_ffi.a')
                generated = stage / target
                run('cargo', 'run', '--locked', '-p', 'park-bindgen', '--', 'generate',
                    rust_out / 'libpark_ffi.dylib', '--language', 'swift', '--out-dir', generated,
                    '--no-format', env=common)
                if not bindings.exists():
                    shutil.copytree(generated, bindings)
                    shutil.copyfile(bindings / 'park_ffiFFI.h', headers / 'park_ffiFFI.h')
                    shutil.copyfile(bindings / 'park_ffiFFI.modulemap', headers / 'module.modulemap')
                else:
                    for path in bindings.iterdir():
                        if path.read_bytes() != (generated / path.name).read_bytes():
                            raise RuntimeError('不同目标的绑定元数据不一致')
            fat = stage / sdk / 'libpark_ffi.a'
            fat.parent.mkdir()
            run('xcrun', 'lipo', '-create', *libraries, '-output', fat)
            framework_inputs += ['-library', fat, '-headers', headers]
        shutil.copyfile(bindings / 'park_ffi.swift', swift)
        run('xcodebuild', '-create-xcframework', *framework_inputs, '-output', output)
        if cache_dir.exists():
            shutil.rmtree(cache_dir)
        cache_dir.mkdir(parents=True, exist_ok=True)
        shutil.copytree(output, cached_xcframework)
        shutil.copyfile(swift, cached_swift)
        fingerprint_file.write_text(fingerprint + '\n', encoding='utf8')

    resources = package / 'Generated/ParkSources'
    source_resources(resources)
    book_art = package / 'Generated/drawable-nodpi'
    book_resources(book_art)
    version_file = package / 'Generated/BuildVersion.xcconfig'
    version_file.write_text(apple_identity(), encoding='utf8', newline='\n')
    shutil.copytree(APPLE / 'App', package / 'App')
    shutil.copytree(APPLE / 'Park.xcodeproj', package / 'Park.xcodeproj', ignore=shutil.ignore_patterns('xcuserdata'))
    shutil.copyfile(APPLE / 'Park.xcconfig', package / 'Park.xcconfig')
    if not skip_debug_verify:
        # 最终应用目标实际链接相同的 Swift 包；任一平台失败时保留原产物。
        identity = dict(line.split(' = ', 1) for line in apple_identity().splitlines())
        for target_name, (sdk, product_directory) in VERIFY_TARGETS.items():
            if sdk not in selected_slices:
                continue
            derived = stage / ('derived-' + target_name.replace(' ', '-'))
            run('xcodebuild', '-project', package / 'Park.xcodeproj', '-scheme', 'HentaiPark',
                '-destination', 'generic/platform=' + target_name,
                '-configuration', 'Debug', '-derivedDataPath', derived,
                'CODE_SIGNING_ALLOWED=NO', 'CODE_SIGN_ENTITLEMENTS=', 'build', cwd=package)
            app = derived / 'Build/Products' / product_directory / 'HentaiPark.app'
            verify_app_bundle(app, target_name, sdk, resources, book_art, identity)
    (APPLE / 'Generated').mkdir(exist_ok=True)
    previous = []
    installed = []
    try:
        for candidate in (output, swift, version_file, resources, book_art):
            destination = APPLE / candidate.relative_to(package)
            if destination.exists():
                backup = stage / ('previous-' + candidate.name)
                destination.rename(backup)
                previous.append((backup, destination))
            candidate.rename(destination)
            installed.append((destination, candidate))
    except OSError:
        for destination, candidate in reversed(installed):
            destination.rename(candidate)
        for backup, destination in reversed(previous):
            backup.rename(destination)
        raise


def main():
    parser = argparse.ArgumentParser(description='构建 Apple 共享核心与 XCFramework，或校验已生成的 .app 产物')
    parser.add_argument('--slices', default=','.join(SLICES),
                        help='逗号分隔的切片列表（默认：iphoneos,iphonesimulator,macosx）')
    parser.add_argument('--skip-debug-verify', action='store_true',
                        help='跳过临时 Debug xcodebuild 校验（供紧随其后的 package_apple.sh 直接校验 Release 产物）')
    parser.add_argument('--verify-app', nargs=2, metavar=('PLATFORM', 'APP_PATH'),
                        help='校验已构建的 .app 资源清单、Info.plist 与二进制平台信息（PLATFORM 为 iOS 或 macOS）')
    args = parser.parse_args()

    if platform.system() != 'Darwin':
        raise SystemExit('Apple 目标需要安装 Xcode 的 macOS 主机')

    if args.verify_app:
        target_name, app_path = args.verify_app
        if target_name not in ('iOS', 'macOS'):
            raise SystemExit('校验平台仅支持 iOS 或 macOS')
        sdk, _ = VERIFY_TARGETS[target_name]
        identity = dict(line.split(' = ', 1) for line in apple_identity().splitlines())
        verify_app_bundle(Path(app_path), target_name, sdk,
                          APPLE / 'Generated/ParkSources', APPLE / 'Generated/drawable-nodpi', identity)
        return

    selected_slices = parse_slices(args.slices)
    (ROOT / 'build').mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT / 'build') as temp:
        build(Path(temp), selected_slices, skip_debug_verify=args.skip_debug_verify)


if __name__ == '__main__':
    main()
