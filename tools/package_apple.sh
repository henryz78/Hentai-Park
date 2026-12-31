#!/usr/bin/env bash
set -euo pipefail
target="${1:-all}"
case "$target" in
  all|ios|macos) ;;
  *) echo "用法: bash tools/package_apple.sh [all|ios|macos]" >&2; exit 1 ;;
esac

root="$PWD"
out="$root/test"
project="$root/clients/apple/Park.xcodeproj"
version=$(node tools/platform_build.mjs metadata)
name=$(sed -n 's/^version=//p' <<< "$version")
number=$(sed -n 's/^build_number=//p' <<< "$version")
prefix="HentaiPark-$name-$number"
derived="$out/apple-derived"
mkdir -p "$out/distribution" "$out/apple-payload/Payload"
packaged=()

build_app() {
  local platform=$1
  shift
  xcodebuild -project "$project" -scheme HentaiPark -configuration Release \
    -destination "generic/platform=$platform" -derivedDataPath "$derived" "$@" build
}

if [[ "$target" == all || "$target" == ios ]]; then
  build_app iOS CODE_SIGNING_ALLOWED=NO
  ios="$derived/Build/Products/Release-iphoneos/HentaiPark.app"
  lipo "$ios/HentaiPark" -verify_arch arm64
  python3 tools/build_apple_core.py --verify-app iOS "$ios"
  test "$(/usr/libexec/PlistBuddy -c 'Print UIDeviceFamily:0' "$ios/Info.plist")" -eq 1
  test "$(/usr/libexec/PlistBuddy -c 'Print UIDeviceFamily:1' "$ios/Info.plist")" -eq 2
  rm -rf "$out/apple-payload/Payload/HentaiPark.app"
  ditto "$ios" "$out/apple-payload/Payload/HentaiPark.app"
  ipa="$prefix-ios-arm64-unsigned.ipa"
  rm -f "$out/distribution/$ipa"
  ditto -c -k --keepParent "$out/apple-payload/Payload" "$out/distribution/$ipa"
  packaged+=("$ipa")
fi

if [[ "$target" == all || "$target" == macos ]]; then
  build_app macOS ARCHS='arm64 x86_64' ONLY_ACTIVE_ARCH=NO CODE_SIGN_IDENTITY=- CODE_SIGN_STYLE=Manual DEVELOPMENT_TEAM=
  mac="$derived/Build/Products/Release/HentaiPark.app"
  # Xcode 27 的 lipo 每次只接受一个待验证的架构。
  for arch in arm64 x86_64; do
    lipo "$mac/Contents/MacOS/HentaiPark" -verify_arch "$arch"
  done
  codesign --verify --deep --strict "$mac"
  python3 tools/build_apple_core.py --verify-app macOS "$mac"
  zip_name="$prefix-macos-universal-adhoc.zip"
  rm -f "$out/distribution/$zip_name"
  ditto -c -k --keepParent "$mac" "$out/distribution/$zip_name"
  packaged+=("$zip_name")
  # No installer scripts. Only replace HentaiPark.app in /Applications.
  pkg_name="$prefix-macos-universal-unsigned.pkg"
  pkg="$out/distribution/$pkg_name"
  rm -f "$pkg"
  pkgbuild --component "$mac" --install-location /Applications \
    --identifier com.hentaipark.hentaiPark.pkg --version "$number" "$pkg"
  pkgutil --payload-files "$pkg" > "$out/apple-payload/package-files.txt"
  grep -Eq '^(\./)?HentaiPark\.app/Contents/MacOS/HentaiPark$' "$out/apple-payload/package-files.txt"
  packaged+=("$pkg_name")
fi

(
  cd "$out/distribution"
  for package in "${packaged[@]}"; do
    shasum -a 256 "$package" > "$package.sha256"
  done
)
