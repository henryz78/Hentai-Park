#!/usr/bin/env python3
"""Run periodically from the trusted Compose project directory on the Docker host."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

IMAGES = {"drdon1234/hentai-park:latest", "ghcr.io/twobirdsfly/hentai-park:latest"}


def docker(*args):
    return subprocess.run(["docker", *args], check=True, stdout=subprocess.PIPE, text=True).stdout.strip()


def version(value):
    if not re.fullmatch(r"(?:0|[1-9]\d{0,7})(?:\.(?:0|[1-9]\d{0,7})){2}", value):
        raise ValueError("Expected a stable Web version")
    return tuple(map(int, value.split(".")))


def update(directory):
    container = docker("compose", "ps", "-q", "web")
    if not container:
        return
    state = json.loads(docker("inspect", container))[0]
    image = state["Config"]["Image"]
    if image not in IMAGES or "WEB_UPDATE_AGENT=1" not in state["Config"]["Env"]:
        raise ValueError("Requires official latest image and WEB_UPDATE_AGENT=1")
    compose = json.loads(docker("compose", "config", "--format", "json"))
    if compose["services"]["web"]["image"] != image:
        raise ValueError("Compose image changed")
    current = version(state["Config"]["Labels"]["org.opencontainers.image.version"])
    markers = docker("exec", container, "node", "-e",
                     "console.log(JSON.stringify(require('fs').readdirSync('/tmp').slice(0,4096)))")
    requests = [m.removeprefix("hp-update-") for m in json.loads(markers)
                if re.fullmatch(r"hp-update-\d{1,8}\.\d{1,8}\.\d{1,8}", m)]
    if not requests:
        return
    docker("compose", "pull", "web")
    target = json.loads(docker("image", "inspect", image))[0]
    release = target["Config"]["Labels"]["org.opencontainers.image.version"]
    if version(release) <= current or release not in requests:
        raise ValueError("Requested version does not match a newer official image")
    mounts = {item["Destination"]: item for item in state["Mounts"]}
    if set(mounts) != {"/data", "/var/lib/park-keys"} or any(m["Type"] != "volume" for m in mounts.values()):
        raise ValueError("Only the standard data and key volumes are supported")
    if docker("compose", "ps", "-q", "web") != container:
        raise ValueError("Container changed")
    snapshot = Path(tempfile.mkdtemp(dir=directory, prefix="before-" + release + "-"))
    # Consume only this request. After a backup failure a new confirmation is required.
    docker("exec", container, "node", "-e", "require('fs').unlinkSync(process.argv[1])",
           "/tmp/hp-update-" + release)
    docker("compose", "stop", "web")
    try:
        for path, name in [("/data", "data"), ("/var/lib/park-keys", "keys")]:
            docker("cp", container + ":" + path, str(snapshot / name))
        (snapshot / "compose.json").write_text(json.dumps(compose))
        (snapshot / "previous-image").write_text(state["Image"] + "\n")
        if docker("image", "inspect", "--format", "{{.Id}}", image) != target["Id"]:
            raise ValueError("Image changed")
    except Exception:
        docker("start", container)
        raise
    # Newer schemas may not be readable by the old binary. Never roll back just the image.
    try:
        docker("compose", "up", "-d", "--no-deps", "--pull", "never", "--wait", "--wait-timeout", "180", "web")
    except Exception:
        print("Check service health. Keep the full snapshot for recovery:", snapshot)
        raise
    print("Updated to", release, "Snapshot:", snapshot)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("backup_directory", type=Path)
    folder = parser.parse_args().backup_directory.resolve(strict=True)
    os.umask(0o077)
    if folder.stat().st_uid != os.geteuid() or folder.stat().st_mode & 0o077:
        raise ValueError("Use a private backup directory owned by the current user (0700)")
    with (folder / ".update.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        update(folder)
