"""The host-side fleet watcher. Only this service opens the volatile systemd role gate."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import fcntl
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import pwd
import re
import secrets
import socket
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import uuid

from role import BASE, RUN, STATE, atomic, broker_owner, change, configure

CONFIG = STATE / "config.json"
IDENTITY = STATE / "identity.json"


def as_user(user, args, **kwargs):
    return subprocess.run(["runuser", "-u", user, "--", *args], check=True, **kwargs)


def load(path):
    return json.loads(path.read_text())


def write_json(path, data, mode=0o600):
    atomic(path, (json.dumps(data, sort_keys=True) + "\n").encode(), mode)


def public_key(path):
    return " ".join(Path(path).read_text().strip().split()[:2])


def user_dir(user):
    return Path(pwd.getpwnam(user).pw_dir) / ".ssh/backend-fleet"


def api(config, action, payload, token):
    url = urllib.parse.urlsplit(config["registry"])
    if url.scheme != "https" or url.username or url.password:
        raise ValueError("Fleet registry requires HTTPS")
    conn = http.client.HTTPSConnection(url.hostname, url.port or 443, timeout=2.5)

    def ipv4(address, timeout, source_address=None):
        ips = socket.getaddrinfo(*address, family=socket.AF_INET, type=socket.SOCK_STREAM)
        return socket.create_connection(ips[0][4], timeout, source_address)

    conn._create_connection = ipv4
    try:
        conn.request(
            "POST",
            url.path.rstrip("/") + "/" + action,
            json.dumps(payload).encode(),
            {
                "Authorization": "Bearer " + token,
                "Content-Type": "application/json",
                "Cache-Control": "no-store",
                "User-Agent": "backend-fleet/1.0",
            },
        )
        response = conn.getresponse()
        data = json.loads(response.read(512 * 1024))
        if response.status != 200:
            raise RuntimeError(
                f"{action} returned HTTP {response.status}: {data.get('error', 'request failed')}"
            )
        return data
    finally:
        conn.close()


def identity(config):
    local = load(IDENTITY)
    return {
        "id": local["id"],
        "name": config["name"],
        "ssh_user": config["user"],
        "ssh_host": config["ssh_host"],
        "login_key": public_key(user_dir(config["user"]) / "id_ed25519.pub"),
        "host_key": public_key("/etc/ssh/ssh_host_ed25519_key.pub"),
    }


def setup(args):
    account = pwd.getpwnam(args.user)
    root = user_dir(account.pw_name)
    as_user(args.user, ["mkdir", "-p", "-m", "700", str(root)])
    if not (root / "id_ed25519").exists():
        as_user(
            args.user,
            [
                "ssh-keygen",
                "-q",
                "-t",
                "ed25519",
                "-N",
                "",
                "-C",
                "backend-fleet",
                "-f",
                str(root / "id_ed25519"),
            ],
        )
    if not IDENTITY.exists():
        write_json(IDENTITY, {"id": str(uuid.uuid4()), "token": secrets.token_hex(32)})
    config = load(CONFIG) if CONFIG.exists() else {"elect": False}
    if config and "user" in config and config["user"] != args.user:
        raise SystemExit("An enrolled node cannot change its service account")
    config.update(
        user=args.user,
        name=args.name,
        ssh_host=args.ssh_host,
        registry=args.registry,
        legacy=args.legacy_url,
        socks_port=args.socks_port,
    )
    if not args.observe:
        configure(args.user)
    config["managed"] = config.get("managed", False) or not args.observe
    write_json(CONFIG, config)
    if not re.fullmatch(r"[\w .-]{1,63}", config["name"]):
        raise ValueError("Invalid display name")
    env = f'FLEET_NODE_NAME="{config["name"]}"\nFLEET_NODE_ID={load(IDENTITY)["id"]}\n'
    if args.ops_peer:
        url = urllib.parse.urlsplit(args.ops_peer)
        if url.scheme not in ("http", "https") or any(c in args.ops_peer for c in '"\n\r'):
            raise ValueError("Invalid Ops peer URL")
        env += 'OPS_PEER_SNAPSHOT_URL="' + args.ops_peer + '"\n'
    atomic(Path("/etc/backend-fleet/node.env"), env.encode(), 0o600)
    print(json.dumps(identity(config)))


def reconcile_keys(peers, socks_port):
    # This function runs as the login user. Public entries arrive through the authenticated roster.
    ssh = Path.home() / ".ssh"
    directory = ssh / "backend-fleet"
    keys, known, hosts = [], [], []
    for p in sorted(peers, key=lambda item: item["id"]):
        node_id = str(uuid.UUID(p["id"]))
        for field in ("login_key", "host_key"):
            if not re.fullmatch(r"ssh-ed25519 [A-Za-z0-9+/]{68}", p[field]):
                raise ValueError("invalid peer key")
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}", p["ssh_host"]) or not re.fullmatch(
            r"[a-z_][a-z0-9_-]*", p["ssh_user"]
        ):
            raise ValueError("invalid peer SSH endpoint")
        alias = "fleet-" + node_id
        known.append(alias + " " + p["host_key"])
        keys.append(p["login_key"] + " " + alias)
        hosts += [
            "Host " + alias,
            "  HostName " + p["ssh_host"],
            "  User " + p["ssh_user"],
            "  HostKeyAlias " + alias,
            "  IdentityFile ~/.ssh/backend-fleet/id_ed25519",
            "  IdentitiesOnly yes",
            "  StrictHostKeyChecking yes",
            "  UserKnownHostsFile ~/.ssh/backend-fleet/known_hosts",
            "  BatchMode yes",
        ]
        try:
            overlay = ipaddress.ip_address(p["ssh_host"]) in ipaddress.ip_network("100.64.0.0/10")
        except ValueError:
            overlay = False
        if socks_port and overlay:
            hosts.append(f"  ProxyCommand /usr/bin/nc -X 5 -x 127.0.0.1:{int(socks_port)} %h %p")
        hosts.append("")
    for name, lines in (("known_hosts", known), ("config", hosts)):
        atomic(directory / name, ("\n".join(lines) + "\n").encode(), 0o600)
    begin, end = "# BEGIN backend-fleet peers", "# END backend-fleet peers"
    path = ssh / "authorized_keys"
    with (directory / "keys.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        text = path.read_text() if path.exists() else ""
        if text.count(begin) != text.count(end) or text.count(begin) > 1:
            raise ValueError("invalid managed SSH block")
        managed = "\n".join([begin, *keys, end]) + "\n"
        if begin in text:
            a, rest = text.split(begin, 1)
            _, b = rest.split(end, 1)
            text = a + managed.rstrip("\n") + b
        else:
            text = text.rstrip("\n") + "\n" + managed
        atomic(path, text.encode(), 0o600)
    path = ssh / "config"
    text = path.read_text() if path.exists() else ""
    include = "Include ~/.ssh/backend-fleet/config"
    if include not in text.splitlines():
        atomic(path, (include + "\n" + text).encode(), 0o600)


def probe(url, expected, timeout=2):
    try:
        req = urllib.request.Request(
            url, headers={"Cache-Control": "no-cache", "User-Agent": "backend-fleet/1"}
        )
        with urllib.request.urlopen(req, timeout=timeout) as response:
            return response.status == 200 and expected in response.read(8192)
    except (OSError, ValueError):
        return False


def notify(message):
    dest = os.getenv("NOTIFY_SOCKET")
    if dest:
        with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as s:
            s.sendto(message.encode(), dest.replace("@", "\0", 1) if dest.startswith("@") else dest)


def peer_status(user, peer):
    command = "cat /run/backend-fleet/node-id && if [ -f /run/backend-fleet/primary ] || systemctl --quiet is-active backend.service; then echo serving; else echo standby; fi"
    try:
        result = as_user(
            user,
            [
                "ssh",
                "-n",
                "-F",
                str(user_dir(user) / "config"),
                "-o",
                "ConnectTimeout=6",
                "-o",
                "ConnectionAttempts=1",
                "fleet-" + str(uuid.UUID(peer)),
                command,
            ],
            capture_output=True,
            text=True,
            timeout=12,
        )
        lines = result.stdout.splitlines()
        return {"reachable": bool(lines and lines[0] == peer), "serving": lines[1:] == ["serving"]}
    except (ValueError, OSError, subprocess.SubprocessError):
        return {"reachable": False, "serving": False}


def run():
    identity_ = load(IDENTITY)
    RUN.mkdir(mode=0o755, exist_ok=True)
    atomic(RUN / "node-id", (identity_["id"] + "\n").encode())
    peers_hash = None
    deadline = cooldown = started = 0.0
    last_owner = None
    owner = None
    checked_at = 0.0
    checker = ThreadPoolExecutor(max_workers=2)
    peer_job = None
    direct_job = None
    known_managed = False
    misses = 0
    notify("READY=1")
    while True:
        t = time.monotonic()
        config = load(CONFIG)
        notify("WATCHDOG=1")
        broker_owner(config["user"])
        if deadline and t >= deadline:
            change(config["user"], False)
            deadline = 0
        ready = (
            config.get("elect", False)
            and config["managed"]
            and (STATE / "release.json").is_file()
            and t >= cooldown
        )
        if not deadline and ready:
            # Once a managed primary is seen, ownership is determined by the registry.
            # A live legacy backend defers the initial claim until the operator's cutover.
            if not known_managed:
                reachable = bool(config.get("legacy")) and probe(config["legacy"], b"[ OK ]")
                misses = 0 if reachable else misses + 1
            elif not owner:
                # The witness has already missed three renewals. Check the former machine directly before claiming.
                if not last_owner or last_owner == identity_["id"]:
                    misses = 3
                elif direct_job is None:
                    direct_job = checker.submit(peer_status, config["user"], last_owner)
                    misses = 0
                elif direct_job.done():
                    misses = 0 if direct_job.result()["serving"] else 3
                    direct_job = None
            else:
                misses = 0
                direct_job = None
        try:
            result = api(
                config,
                "beat",
                {"id": identity_["id"], "ready": bool(ready), "claim": misses >= 3},
                identity_["token"],
            )
            write_json(RUN / "nodes.json", result["snapshot"], 0o644)
            known_managed = result["term"] > 0
            last_owner = result.get("last_owner")
            peer_data = json.dumps(result["peers"], sort_keys=True)
            digest = hashlib.sha256(peer_data.encode()).digest()
            if digest != peers_hash:
                as_user(
                    config["user"],
                    ["python3", str(BASE / "node.py"), "keys", str(config["socks_port"])],
                    input=peer_data.encode(),
                )
                peers_hash = digest
                checked_at = 0
            if peer_job and peer_job.done():
                write_json(RUN / "ssh.json", {"checked_at": time.time(), "peers": peer_job.result()}, 0o644)
                peer_job = None
            if peer_job is None and (not checked_at or t - checked_at > 60):
                peers = [p["id"] for p in result["peers"]]

                def check(ids=peers, user=config["user"]):
                    return {p: peer_status(user, p) for p in ids}

                peer_job = checker.submit(check)
                checked_at = t
            owner = result["owner"]
            if owner == identity_["id"] and ready:
                # Anchor the local watchdog before the request. Leave headroom for demotion.
                deadline = t + result["remaining_ms"] / 1000 - 3
                if time.monotonic() >= deadline:
                    change(config["user"], False)
                    deadline = 0
                else:
                    if not (RUN / "primary").exists():
                        started = t
                    change(config["user"], True)
                    if probe("http://127.0.0.1/_fleet/ready", b"ready") and probe(
                        "http://127.0.0.1:3300/api/health", b'"ok"'
                    ):
                        if (
                            Path("/etc/backend-fleet/tunnel.yml").is_file()
                            and not (RUN / "ingress-ready").exists()
                        ):
                            atomic(RUN / "ingress-ready", b"ready\n")
                            subprocess.run(
                                ["systemctl", "start", "--no-block", "backend-fleet-ingress.service"],
                                check=True,
                            )
                    elif t - started > 180:
                        change(config["user"], False)
                        deadline = 0
                        cooldown = t + 60
            elif deadline or (config["managed"] and (RUN / "primary").exists()):
                change(config["user"], False)
                deadline = 0
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
            print("Fleet heartbeat:", error, flush=True)
        if deadline and time.monotonic() >= deadline:
            change(config["user"], False)
            deadline = 0
        wake = t + 5 if not deadline else min(t + 5, deadline)
        time.sleep(max(0, wake - time.monotonic()))


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="action", required=True)
    p = sub.add_parser("prepare")
    p.add_argument("--user", required=True)
    p.add_argument("--name", required=True)
    p.add_argument("--ssh-host", required=True)
    p.add_argument("--registry", default="https://sdfgsdfg.net/__fleet")
    p.add_argument("--legacy-url", default="https://sdfgsdfg.net/test")
    p.add_argument("--socks-port", type=int, default=0)
    p.add_argument("--observe", action="store_true")
    p.add_argument("--ops-peer")
    sub.add_parser("identity")
    sub.add_parser("join")
    sub.add_parser("run")
    sub.add_parser("shutdown")
    sub.add_parser("status")
    sub.add_parser("keys").add_argument("socks_port", type=int)
    sub.add_parser("activate").add_argument("state", choices=["eligible", "standby"])
    args = parser.parse_args()
    if args.action == "prepare":
        return setup(args)
    if args.action == "keys":
        return reconcile_keys(json.load(sys.stdin), args.socks_port)
    cfg = load(CONFIG)
    if args.action == "run":
        return run()
    if args.action == "shutdown":
        if cfg["managed"] and (RUN / "primary").exists():
            change(cfg["user"], False)
        return
    if args.action == "identity":
        print(json.dumps(identity(cfg)))
        return
    if args.action == "status":
        print(
            json.dumps(
                {
                    "identity": identity(cfg),
                    "primary": (RUN / "primary").exists(),
                    "fleet": load(RUN / "nodes.json") if (RUN / "nodes.json").exists() else None,
                }
            )
        )
        return
    if args.action == "join":
        ident = load(IDENTITY)
        ticket = sys.stdin.readline().strip()
        body = {"id": ident["id"], "token": ident["token"]}
        try:
            api(cfg, "join", body, ticket or ident["token"])
        except RuntimeError:
            if not ticket:
                raise
            api(cfg, "join", body, ident["token"])
        subprocess.run(["systemctl", "enable", "--now", "fleet-node.service"], check=True)
    elif args.action == "activate":
        if args.state == "eligible" and (not cfg["managed"] or not (STATE / "release.json").exists()):
            raise SystemExit("Install and verify the node release before enabling election")
        cfg["elect"] = args.state == "eligible"
        write_json(CONFIG, cfg)


if __name__ == "__main__":
    main()
