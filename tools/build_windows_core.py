"""为目标 Windows 架构构建一组匹配的 DLL 与 C# 绑定。"""
import os
from pathlib import Path
import shutil
import subprocess
import sys

from rust_ffi_fingerprint import windows_fingerprint

ROOT = Path(__file__).resolve().parents[1]
GENERATOR = "https://github.com/NordSecurity/uniffi-bindgen-cs"
REVISION = "fc32e9bbf91ee66b0b92241f575cbce1bf5e3151"
TARGETS = {"x64": "x86_64-pc-windows-msvc", "arm64": "aarch64-pc-windows-msvc"}


def main(arch="x64"):
    target = TARGETS[arch]
    tools_dir = ROOT / "build/tools"
    generator = tools_dir / "bin/uniffi-bindgen-cs.exe"
    output = ROOT / ("build/windows-core-arm64" if arch == "arm64" else "build/windows-core")
    output.mkdir(parents=True, exist_ok=True)
    fingerprint = windows_fingerprint(arch)
    fingerprint_file = output / ".fingerprint"
    if (
        fingerprint_file.is_file()
        and (output / "park_ffi.dll").is_file()
        and (output / "park_ffi.cs").is_file()
        and fingerprint_file.read_text(encoding="utf8").strip() == fingerprint
    ):
        print(f"复用匹配的 Windows ({arch}) 核心产物（指纹命中：{fingerprint[:12]}）", flush=True)
        return
    if fingerprint_file.exists():
        fingerprint_file.unlink()

    env = dict(os.environ, CARGO_TARGET_DIR=str(ROOT / "build/rust"))
    if not generator.is_file() or "0.12.0+v0.32.0" not in subprocess.check_output([generator, "--version"], text=True):
        tools_target = ROOT / "build/tools-target"
        try:
            install_env = dict(os.environ, CARGO_TARGET_DIR=str(tools_target))
            subprocess.run(["cargo", "install", "uniffi-bindgen-cs", "--locked", "--git", GENERATOR,
                            "--rev", REVISION, "--root", tools_dir], cwd=ROOT, env=install_env, check=True)
        finally:
            shutil.rmtree(tools_target, ignore_errors=True)
    subprocess.run(["rustup", "target", "add", target], cwd=ROOT, check=True)
    subprocess.run(["cargo", "rustc", "--locked", "-p", "park-ffi", "--target", target, "--release",
                    "--lib", "--crate-type", "cdylib"], cwd=ROOT, env=env, check=True)
    lib = ROOT / "build/rust" / target / "release/park_ffi.dll"
    subprocess.run([generator, "--library", lib, "--config", ROOT/"native/park-ffi/uniffi.toml",
                    "--no-format", "--out-dir", output], cwd=ROOT, check=True)
    shutil.copy2(lib, output / lib.name)
    fingerprint_file.write_text(fingerprint + "\n", encoding="utf8")


if __name__ == "__main__":
    main(*sys.argv[1:])
