"""Create a dedicated primary-only Tunnel using the operator's existing cloudflared login."""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess

from services import atomic


def prepare(out, name, pilot, hosts):
    import re

    if any(not re.fullmatch(r"[a-z0-9.-]+", host) for host in [pilot, *hosts]):
        raise ValueError("Invalid public hostname")
    out.mkdir(mode=0o700, parents=True, exist_ok=True)

    def tunnels():
        return json.loads(subprocess.check_output(["cloudflared", "tunnel", "list", "--output", "json"]))

    matches = [t for t in tunnels() if t["name"] == name]
    if not matches:
        subprocess.run(["cloudflared", "tunnel", "create", name], check=True)
        matches = [t for t in tunnels() if t["name"] == name]
    if len(matches) != 1:
        raise ValueError("Tunnel name is ambiguous")
    tid = matches[0]["id"]
    credential = Path.home() / ".cloudflared" / (tid + ".json")
    if not credential.is_file():
        raise SystemExit("Existing tunnel credential is unavailable on this operator")
    shutil.copyfile(credential, out / "credential.json")
    (out / "credential.json").chmod(0o600)
    program = shutil.which("cloudflared")
    shutil.copy2(program, out / "cloudflared")
    entries = [
        {"hostname": pilot, "path": "^/api/health$", "service": "http://127.0.0.1:3300"},
        {
            "hostname": pilot,
            "service": "http://127.0.0.1:80",
            "originRequest": {"httpHostHeader": "ops.sdfgsdfg.net"},
        },
    ]
    entries += [{"hostname": host, "service": "http://127.0.0.1:80"} for host in hosts]
    entries.append({"service": "http_status:404"})
    config = {
        "tunnel": tid,
        "credentials-file": "/etc/backend-fleet/tunnel-credential.json",
        "ingress": entries,
        "metrics": "127.0.0.1:49577",
        "no-autoupdate": True,
    }
    (out / "config.yml").write_text(json.dumps(config, indent=2))
    # This creates the pilot CNAME only. Production records are switched separately with a rollback receipt.
    subprocess.run(["cloudflared", "tunnel", "route", "dns", tid, pilot], check=True)
    print("Pilot tunnel configured:", name, pilot, flush=True)


def install(directory):
    etc = Path("/etc/backend-fleet")
    etc.mkdir(mode=0o700, exist_ok=True)
    binary = Path("/usr/local/lib/backend-fleet/cloudflared")
    shutil.copy2(directory / "cloudflared", binary)
    binary.chmod(0o755)
    for src, dst in [("config.yml", "tunnel.yml"), ("credential.json", "tunnel-credential.json")]:
        atomic(etc / dst, (directory / src).read_bytes(), 0o600)
    subprocess.run(
        [str(binary), "tunnel", "--config", str(etc / "tunnel.yml"), "ingress", "validate"], check=True
    )
    unit = """[Unit]
Description=Public ingress for the current fleet primary
PartOf=backend-fleet-primary.target
After=network-online.target
ConditionPathExists=/run/backend-fleet/primary
ConditionPathExists=/run/backend-fleet/ingress-ready

[Service]
ExecStart=/usr/local/lib/backend-fleet/cloudflared tunnel --config /etc/backend-fleet/tunnel.yml run
Restart=on-failure
RestartSec=2
"""
    atomic(Path("/etc/systemd/system/backend-fleet-ingress.service"), unit.encode())
    subprocess.run(["systemctl", "daemon-reload"], check=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="action", required=True)
    first = sub.add_parser("prepare")
    first.add_argument("directory", type=Path)
    first.add_argument("--name", required=True)
    first.add_argument("--pilot", required=True)
    first.add_argument("--hosts", nargs="+", required=True)
    second = sub.add_parser("install")
    second.add_argument("directory", type=Path)
    args = p.parse_args()
    os.umask(0o077)
    if args.action == "prepare":
        prepare(args.directory, args.name, args.pilot, args.hosts)
    else:
        install(args.directory)
