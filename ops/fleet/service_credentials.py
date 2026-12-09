"""Re-encrypt exactly the application credentials declared by the backend unit on the destination host."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from role import STATE, atomic


def declared():
    lines = subprocess.check_output(["systemctl", "cat", "backend.service"], text=True).splitlines()
    result = {}
    for line in lines:
        if not line.startswith("LoadCredentialEncrypted="):
            continue
        name, sep, source = line.split("=", 1)[1].partition(":")
        if (
            not sep
            or not re.fullmatch("[a-zA-Z0-9_.-]+", name)
            or Path(source).parent != Path("/etc/credstore.encrypted")
        ):
            raise ValueError("Unsupported encrypted backend credential source")
        result[name] = Path(source)
    return result


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("action", choices=["list", "send", "receive", "check", "installed"])
    p.add_argument("--name")
    p.add_argument("--fingerprint")
    args = p.parse_args()
    os.umask(0o077)
    creds = declared()
    record = STATE / "application-credentials.json"
    installed = json.loads(record.read_bytes()) if record.exists() else {}
    if args.action == "list":
        print(
            json.dumps(
                {
                    n: {"path": str(f), "source_sha256": hashlib.sha256(f.read_bytes()).hexdigest()}
                    for n, f in creds.items()
                }
            )
        )
    elif args.action == "installed":
        valid = {}
        for name, entry in installed.items():
            path = creds.get(name)
            if path and path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == entry["local"]:
                if (
                    subprocess.run(
                        ["systemd-creds", "decrypt", "--name=" + name, str(path), "-"],
                        stdout=subprocess.DEVNULL,
                    ).returncode
                    == 0
                ):
                    valid[name] = entry["source"]
        print(json.dumps(valid))
    elif args.action == "check":
        for n, f in creds.items():
            subprocess.run(
                ["systemd-creds", "decrypt", "--name=" + n, str(f), "-"], stdout=subprocess.DEVNULL, check=True
            )
    elif args.action == "send":
        path = creds[args.name]
        ciphertext = path.read_bytes()
        if hashlib.sha256(ciphertext).hexdigest() != args.fingerprint:
            raise ValueError("Source credential rotated. Retry.")
        plain = subprocess.run(
            ["systemd-creds", "decrypt", "--name=" + args.name, "-", "-"],
            input=ciphertext,
            stdout=subprocess.PIPE,
            check=True,
        ).stdout
        if not 0 < len(plain) <= 1024 * 1024:
            raise ValueError("Empty or oversized service credential")
        sys.stdout.buffer.write(len(plain).to_bytes(4, "big") + plain)
    else:
        path = creds[args.name]
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        if not args.fingerprint or not re.fullmatch("[0-9a-f]{64}", args.fingerprint):
            raise ValueError("Missing source fingerprint")
        size = int.from_bytes(sys.stdin.buffer.read(4), "big")
        if not 0 < size <= 1024 * 1024:
            raise ValueError("Invalid credential frame")
        plain = sys.stdin.buffer.read(size + 1)
        if len(plain) != size:
            raise ValueError("Incomplete credential transfer")
        key = (
            "host+tpm2"
            if subprocess.run(["systemd-creds", "has-tpm2"], capture_output=True).returncode == 0
            else "host"
        )
        with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
            out = Path(tmp) / "sealed"
            subprocess.run(
                ["systemd-creds", "encrypt", "--with-key=" + key, "--name=" + args.name, "-", str(out)],
                input=plain,
                check=True,
            )
            subprocess.run(
                ["systemd-creds", "decrypt", "--name=" + args.name, str(out), "-"],
                stdout=subprocess.DEVNULL,
                check=True,
            )
            os.chmod(out, 0o600)
            os.replace(out, path)
            installed[args.name] = {
                "source": args.fingerprint,
                "local": hashlib.sha256(path.read_bytes()).hexdigest(),
            }
            atomic(record, json.dumps(installed, sort_keys=True).encode(), 0o600)
