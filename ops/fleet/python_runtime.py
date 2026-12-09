"""Seal and restore the commissioned Tradebot interpreter's installed software at its native prefix."""

import ctypes
import fcntl
import hashlib
import importlib.metadata
import json
import os
from pathlib import Path
import pwd
import shutil
import stat
import subprocess
import tempfile
from urllib.parse import urlsplit

from role import RUN, STATE

PREFIX = Path(".local/share/tradebot/venv")
ARCHIVE = "tradebot-python.tar.gz"
INDEX = "tradebot-python.json"


def checksum(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def inventory(env):
    base = env.resolve()
    site, = env.glob("lib/python*/site-packages")
    paths = {env / "pyvenv.cfg", *env.glob("bin/python*"), *env.glob("lib64"),
             *site.glob("_virtualenv.py"), *site.glob("_virtualenv.pth")}
    for name in ("activate", "activate.bat", "activate.csh", "activate.fish", "activate.nu",
                 "activate.ps1", "activate_this.py", "deactivate.bat", "pydoc.bat"):
        if (env / "bin" / name).is_file():
            paths.add(env / "bin" / name)
    packages = {}
    for dist in importlib.metadata.distributions(path=[str(site)]):
        name = dist.metadata["Name"]
        if name in packages or not dist.files:
            raise ValueError("Ambiguous or unrecorded Python installation: " + name)
        packages[name] = dist.version
        for entry in dist.files:
            if entry.suffix != ".pyc" and "__pycache__" not in entry.parts:
                paths.add(Path(os.path.normpath(dist.locate_file(entry))))
    if any(p not in paths for pattern in ("*.pth", "sitecustomize.py", "usercustomize.py") for p in site.glob(pattern)):
        raise ValueError("Unrecorded Python startup hook")
    files = {}
    interpreter = (env / "bin/python").resolve(strict=True)
    for path in sorted(paths):
        rel = path.relative_to(env).as_posix()
        if not path.parent.resolve().is_relative_to(base):
            raise ValueError("Python package path leaves its installation: " + rel)
        if path.is_symlink():
            target = path.resolve(strict=True)
            if not target.is_relative_to(env) and not (rel.startswith("bin/python") and target == interpreter):
                raise ValueError("External link in Python software: " + rel)
            files[rel] = "link:" + os.readlink(path)
        else:
            if path.name == "direct_url.json":
                url = urlsplit(json.loads(path.read_bytes())["url"])
                if url.username or url.password or url.query or url.fragment:
                    raise ValueError("Credential-bearing Python package location")
            files[rel] = f"{stat.S_IMODE(path.stat().st_mode):04o}:" + checksum(path)
    return {"interpreter_sha256": checksum(interpreter), "packages": packages, "files": files}


def check_commissioning(home, image):
    receipt = home / "Desktop/py/tradebot/db/calibration/active_strategy_integrity.json"
    if not receipt.is_file():
        return
    trusted = json.loads(receipt.read_bytes())["coverage"]["python"]
    if image["interpreter_sha256"] != trusted["sha256"]:
        raise ValueError("Tradebot interpreter differs from its commissioning receipt")
    versions = {name.lower().replace("_", "-"): v for name, v in image["packages"].items()}
    for name, package in trusted["packages"].items():
        if versions.get(name.lower().replace("_", "-")) != package["version"]:
            raise ValueError("Tradebot distribution differs from its receipt: " + name)
        for path, digest in package["files"].items():
            value = image["files"].get(Path(path).relative_to(home / PREFIX).as_posix(), "")
            if value.partition(":")[2] != digest:
                raise ValueError("Tradebot software differs from its receipt: " + path)


def capture(out, home):
    env = home / PREFIX
    receipt = home / "Desktop/py/tradebot/db/calibration/active_strategy_integrity.json"
    if not receipt.exists():
        # An enrolled standby can reseed the software it previously verified.
        stage = STATE / "staged.json"
        if not stage.is_file():
            return
        previous = json.loads(stage.read_bytes())
        source = Path(previous["source"])
        if checksum(source / "release.json") != previous["release_sha256"]:
            raise ValueError("Staged release changed")
        files = json.loads((source / "release.json").read_bytes())["files"]
        if INDEX not in files:
            return
        if inventory(env) != json.loads((source / INDEX).read_bytes()):
            raise ValueError("Standby Tradebot environment differs from its staged release")
        for name in (INDEX, ARCHIVE):
            if checksum(source / name) != files[name]:
                raise ValueError("Staged Python software changed: " + name)
            shutil.copyfile(source / name, out / name)
        return
    image = inventory(env)
    check_commissioning(home, image)
    subprocess.run(["tar", "-C", str(env), "--hard-dereference", "--no-recursion", "-czf", str(out / ARCHIVE),
                    "--null", "-T", "-"], input=b"\0".join(os.fsencode(n) for n in image["files"]) + b"\0", check=True)
    (out / INDEX).write_text(json.dumps(image, sort_keys=True) + "\n")


def install(src, user, manifest):
    home = Path(pwd.getpwnam(user).pw_dir)
    env = home / PREFIX
    for name in (INDEX, ARCHIVE):
        if checksum(src / name) != manifest["files"][name]:
            raise ValueError("Python software digest mismatch: " + name)
    image = json.loads((src / INDEX).read_bytes())
    check_commissioning(home, image)
    with (STATE / "python-install.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if ((STATE / "native-trading.json").exists()
                or any((RUN / flag).exists() for flag in ("primary", "funded", "broker-session", "broker-owner"))):
            raise SystemExit("Switch the serving or commissioned node before installing Tradebot software")
        if env.is_dir():
            try:
                if inventory(env) == image:
                    return
            except (OSError, ValueError):
                pass  # A partial installation is replaced only after its successor verifies.
        subprocess.run(["runuser", "-u", user, "--", "mkdir", "-p", str(env.parent)], check=True)
        with tempfile.TemporaryDirectory(prefix=".fleet-python-", dir=env.parent) as temp:
            scratch = Path(temp)
            shutil.chown(scratch, user=user)
            candidate = scratch / "venv"
            candidate.mkdir()
            shutil.chown(candidate, user=user)
            subprocess.run(["runuser", "-u", user, "--", "tar", "--no-same-owner", "--same-permissions",
                            "-C", str(candidate), "-xzf", str(src / ARCHIVE)], check=True)
            if inventory(candidate) != image:
                raise ValueError("Staged Tradebot environment does not reproduce the sealed software")
            if env.exists() or env.is_symlink():
                # Linux renameat2 with RENAME_EXCHANGE keeps the native prefix valid throughout a retry.
                libc = ctypes.CDLL(None, use_errno=True)
                if libc.renameat2(-100, os.fsencode(candidate), -100, os.fsencode(env), 2):
                    raise OSError(ctypes.get_errno(), "Could not switch the Tradebot environment")
                if not (STATE / "staged.json").is_file():
                    saved = Path(tempfile.mkdtemp(prefix="venv-before-enrollment-", dir=env.parent))
                    candidate.rename(saved / "venv")
                    shutil.chown(saved, user=user)
                    print("Preserved the pre-existing Python installation at", saved / "venv", flush=True)
            else:
                candidate.rename(env)
