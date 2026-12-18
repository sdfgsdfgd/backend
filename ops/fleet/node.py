"""The host-side fleet watcher. Only this service opens the volatile systemd role gate."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import errno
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
import select
import shutil
import signal
import socket
import struct
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import uuid

from services import BASE, BROKER, RESUME, RUN, STATE, atomic, change, configure, ctl

CONFIG = STATE / "config.json"
IDENTITY = STATE / "identity.json"
BEAT_CONNECT_SEC = 7.5
BEAT_READ_SEC = 10.0
NOTIFY_SOCKET = os.getenv("NOTIFY_SOCKET")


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


def api(config, action, payload, token, family=socket.AF_INET, *, lease_deadline=0.0):
    url = urllib.parse.urlsplit(config["registry"])
    if url.scheme != "https" or url.username or url.password:
        raise ValueError("Fleet registry requires HTTPS")
    beat = action == "beat"
    conn = http.client.HTTPSConnection(url.hostname, url.port or 443, timeout=BEAT_CONNECT_SEC if beat else 2.5)
    start = time.monotonic()
    stage = "dns"
    timings = {}
    stats = None
    ray = None

    def expired(*_):
        if lease_deadline and time.monotonic() >= lease_deadline:
            raise RuntimeError("ownership deadline")
        raise RuntimeError("heartbeat phase deadline")

    def budget(seconds):
        # Bound the whole phase, including repeated reads. A slow reply must
        # never buy another second of ownership or starve systemd's watchdog.
        notify("WATCHDOG=1")
        if lease_deadline:
            seconds = min(seconds, lease_deadline - time.monotonic())
        if seconds <= 0:
            expired()
        signal.setitimer(signal.ITIMER_REAL, seconds)

    def connect(address, timeout, source_address=None):
        nonlocal stage, stats
        ips = socket.getaddrinfo(*address, family=family, type=socket.SOCK_STREAM)
        timings["dns"] = round((time.monotonic() - start) * 1000)
        stage = "tcp"
        sock = socket.create_connection(ips[0][4][:2], timeout, source_address)
        timings["tcp"] = round((time.monotonic() - start) * 1000)
        stage = "tls"
        if beat:
            # TLS and the HTTP reader can close the original descriptor on error.
            try:
                stats = sock.dup()
            except OSError:
                pass
        return sock

    conn._create_connection = connect
    if beat:
        previous = signal.signal(signal.SIGALRM, expired)
    try:
        if beat:
            budget(BEAT_CONNECT_SEC)
            conn.connect()
            timings["tls"] = round((time.monotonic() - start) * 1000)
            stage = "send"
            budget(BEAT_READ_SEC)
            conn.sock.settimeout(BEAT_READ_SEC)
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
        stage = "headers"
        if beat:
            timings["sent"] = round((time.monotonic() - start) * 1000)
            budget(BEAT_READ_SEC + 2)
        response = conn.getresponse()
        timings["headers"] = round((time.monotonic() - start) * 1000)
        ray = response.getheader("CF-Ray")
        stage = "body"
        data = json.loads(response.read(512 * 1024))
        stage = "http"
        if response.status != 200:
            raise RuntimeError(
                f"{action} returned HTTP {response.status}: {data.get('error', 'request failed')}"
            )
        stage = "complete"
        return data
    finally:
        try:
            if beat:
                signal.setitimer(signal.ITIMER_REAL, 0)
                signal.signal(signal.SIGALRM, previous)
                notify("WATCHDOG=1")
                ms = round((time.monotonic() - start) * 1000)
                if stage != "complete" or ms >= 2500:
                    error = sys.exc_info()[1] if stage != "complete" else None
                    code = getattr(error, "errno", None)
                    tcp = {}
                    if stats is not None:
                        try:
                            # Linux tcp_info at offsets 24, 68 and 100. No addresses or payloads.
                            info = stats.getsockopt(socket.IPPROTO_TCP, socket.TCP_INFO, 104)
                            tcp = dict(zip(("unacked", "rtt_us", "total_retrans"),
                                           struct.unpack_from("=24xI40xI28xI", info)))
                        except (AttributeError, OSError, struct.error):
                            pass
                    print("Fleet request:", json.dumps(dict(
                        stage=stage, elapsed_ms=ms, at_ms=timings, family=family.name, ray=ray, tcp=tcp,
                        error=type(error).__name__ if error else None, errno=errno.errorcode.get(code, code),
                    )), flush=True)
        finally:
            if stats is not None:
                stats.close()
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


def enrollment_settings(connection=""):
    config = load(CONFIG) if CONFIG.exists() else {}
    address = config.get("ssh_host")
    if not address and shutil.which("tailscale"):
        try:
            mesh = subprocess.run(["tailscale", "ip", "-4"], capture_output=True, text=True, timeout=3)
            if mesh.returncode == 0:
                address = str(ipaddress.IPv4Address(mesh.stdout.strip()))
        except (ValueError, subprocess.TimeoutExpired):
            pass
    # A private address reached from the operator's LAN may be unreachable from other nodes.
    if not address:
        fields = connection.split()
        if len(fields) == 4 and fields[3] == "22":
            ip = ipaddress.ip_address(fields[2])
            if ip.version == 4 and ip.is_global:
                address = str(ip)
    env = Path("/etc/backend-fleet/node.env")
    peer = re.search(r'^OPS_PEER_SNAPSHOT_URL="([^"\r\n]+)"$', env.read_text(), re.M) if env.is_file() else None
    return dict(name=config.get("name") or socket.gethostname().split(".")[0], ssh_host=address,
                registry=config.get("registry", "https://sdfgsdfg.net/__fleet"),
                legacy_url=config.get("legacy", "https://sdfgsdfg.net/test"), socks_port=config.get("socks_port", 0),
                ops_peer=peer.group(1) if peer else None)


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
    if not re.fullmatch(r"[\w .-]{1,63}", config["name"]):
        raise ValueError("Invalid display name")
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}", config["ssh_host"]):
        raise ValueError("Invalid advertised SSH host")
    if not args.observe:
        configure(args.user)
    config["managed"] = config.get("managed", False) or not args.observe
    write_json(CONFIG, config)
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
    dest = NOTIFY_SOCKET
    if dest:
        with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as s:
            s.sendto(message.encode(), dest.replace("@", "\0", 1) if dest.startswith("@") else dest)


def peer_status(user, peer):
    # The pinned SSH host key identifies the machine even when its applications are stopped.
    try:
        as_user(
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
                "true",
            ],
            capture_output=True,
            text=True,
            timeout=12,
        )
        return {"reachable": True, "offline": False}
    except subprocess.TimeoutExpired:
        return {"reachable": False, "offline": True}
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or "").lower()
        offline = any(reason in detail for reason in (
            "timed out", "no route to host", "network is unreachable", "host is down",
            "socksv5 error: network unreachable", "socksv5 error: host unreachable",
        ))
        return {"reachable": False, "offline": offline}
    except (ValueError, OSError):
        return {"reachable": False, "offline": False}


def reload_controller():
    """Transfer supervision inside this unit after a fresh, unchanged role observation."""
    if os.getppid() != 1 or not NOTIFY_SOCKET:
        raise RuntimeError("Only systemd may reload the fleet controller")
    old = int(os.environ["MAINPID"])
    previous = os.pidfd_open(old)

    def main_pid():
        return int(subprocess.check_output(
            ["systemctl", "show", "-p", "MainPID", "--value", "fleet-node.service"], timeout=1
        ))

    with (STATE / "election.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        config = load(CONFIG)
        snapshot = load(RUN / "nodes.json")
        age = time.time() - snapshot["observed_at_ms"] / 1000
        remaining = snapshot["primary_until_ms"] / 1000 - time.time()
        owners = [n["id"] for n in snapshot["nodes"] if n["primary"] and n["online"]]
        active = (RUN / "primary").exists()
        if (not config["managed"] or not config["elect"] or not (STATE / "release.json").is_file()
                or len(owners) != 1 or (owners[0] == load(IDENTITY)["id"]) != active
                or not 0 <= age <= 5 or not 60 <= remaining <= 90 or main_pid() != old):
            raise RuntimeError("Reload requires a fresh, consistent fleet lease")
        # Give the successor only part of the existing lease for its first renewal.
        deadline = time.monotonic() + 30 if active else 0.0
        # Reparent the waiting controller to PID 1 before transferring supervision.
        reader, writer = os.pipe()
        relay = os.fork()
        if not relay:
            child = os.fork()
            if child:
                os.write(writer, str(child).encode())
                os._exit(0)
            os.close(reader)
            os.close(writer)
        else:
            os.close(writer)
            os.waitpid(relay, 0)
            child = int(os.read(reader, 32))
            os.close(reader)
            notify(f"MAINPID={child}")
            end = time.monotonic() + 2
            while time.monotonic() < end:
                if main_pid() == child:
                    signal.pidfd_send_signal(previous, signal.SIGTERM)
                    return
                time.sleep(0.05)
            raise RuntimeError("Systemd did not take ownership of the successor")
    # The old controller stays in charge until systemd confirms the switch.
    if not select.select([previous], [], [], 5)[0] or main_pid() != os.getpid():
        raise RuntimeError("Controller handoff incomplete")
    os.close(previous)
    return run(deadline=deadline)


def run(*, deadline=0.0):
    identity_ = load(IDENTITY)
    RUN.mkdir(mode=0o755, exist_ok=True)
    atomic(RUN / "node-id", (identity_["id"] + "\n").encode())
    peers_hash = None
    last_owner = None
    term = 0
    interval = 5.0  # A registry from before cadence negotiation still has a 15-second timeout.
    checker = ThreadPoolExecutor(max_workers=1)
    peer_job = None
    verified_peers = {}
    retry_ssh_at = 0.0
    known_managed = bool(deadline)
    misses = 0
    ipv6_next = False
    retry_ipv6_at = 0.0
    print(f"Fleet heartbeat setup={BEAT_CONNECT_SEC:g}s read={BEAT_READ_SEC:g}s bounded by lease", flush=True)
    notify("READY=1")
    while True:
        t = time.monotonic()
        config = load(CONFIG)
        notify("WATCHDOG=1")
        if deadline and t >= deadline:
            print("Fleet role withdrawn: no confirmed renewal before the local lease cutoff", flush=True)
            change(config["user"], False, interrupted=config.get("elect", False))
            deadline = 0
        ready = (
            config.get("elect", False)
            and config["managed"]
            and (STATE / "release.json").is_file()
        )
        wake = t + interval
        if ready and not known_managed:
            # This probe is only for adoption of a legacy server before the first fleet election.
            reachable = bool(config.get("legacy")) and probe(config["legacy"], b"[ OK ]")
            misses = 0 if reachable else misses + 1
        try:
            body = {"id": identity_["id"], "ready": bool(ready), "claim": not known_managed and misses >= 2}
            if last_owner == identity_["id"] and config["managed"] and not config.get("elect") and not (RUN / "primary").exists():
                states = subprocess.check_output(
                    ["systemctl", "show", "-p", "ActiveState", "--value", "backend.service", "backend-fleet-ingress.service"],
                    text=True,
                ).split()
                body["withdrawn"] = len(states) == 2 and all(s in ("inactive", "failed") for s in states)
                body["checked_term"] = term
            sent = time.monotonic()
            use_ipv6 = ipv6_next and t >= retry_ipv6_at
            try:
                result = api(config, "beat", body, identity_["token"], socket.AF_INET6 if use_ipv6 else socket.AF_INET,
                             lease_deadline=deadline)
            except (OSError, RuntimeError, http.client.HTTPException):
                if not use_ipv6:
                    raise
                retry_ipv6_at = t + 3600
                result = api(config, "beat", body, identity_["token"], lease_deadline=deadline)
                print("Fleet heartbeat confirmed over IPv4 after IPv6 failed", flush=True)
            ipv6_next = not use_ipv6
            interval = result.get("heartbeat_ms", 5000) / 1000
            wake = t + interval
            known_managed = result["term"] > 0
            last_owner = result.get("last_owner")
            online = {n["id"] for n in result["snapshot"]["nodes"] if n["online"]}
            peer_data = json.dumps(result["peers"], sort_keys=True)
            digest = hashlib.sha256(peer_data.encode()).digest()
            if digest != peers_hash:
                as_user(
                    config["user"],
                    ["python3", str(BASE / "node.py"), "keys", str(config["socks_port"])],
                    input=peer_data.encode(),
                )
                peers_hash = digest
                verified_peers.clear()
                retry_ssh_at = t + interval
            if peer_job and peer_job.done():
                generation, answers = peer_job.result()
                if generation == peers_hash:
                    verified_peers.update(answers)
                    write_json(RUN / "ssh.json", {"checked_at": time.time(), "peers": verified_peers}, 0o644)
                peer_job = None
            # Verify enrollment and changed keys. Established peers use only the registry heartbeat.
            paired = BROKER.is_file()
            pending = [p["id"] for p in result["peers"] if not paired and p["id"] in online
                       and not verified_peers.get(p["id"], {}).get("reachable")]
            if pending and peer_job is None and t >= retry_ssh_at:
                def check(ids=pending, user=config["user"], generation=peers_hash):
                    return generation, {p: peer_status(user, p) for p in ids}
                peer_job = checker.submit(check)
                retry_ssh_at = t + 60

            if ready and known_managed and not result["owner"]:
                claim = not last_owner or last_owner == identity_["id"]
                if not claim and last_owner not in online:
                    # A commissioned pair expires access to the broker API in the kernel.
                    # The registry rechecks the previous term and last accepted beat atomically.
                    if paired:
                        claim = last_owner == load(BROKER)["peer"]
                    else:
                        notify("WATCHDOG=1")
                        claim = peer_status(config["user"], last_owner)["offline"]
                if claim:
                    body.update(claim=True, checked_owner=last_owner, checked_term=result["term"])
                    sent = time.monotonic()
                    result = api(config, "beat", body, identity_["token"], lease_deadline=deadline)
                    last_owner = result.get("last_owner")
                    wake = sent + interval
            write_json(RUN / "nodes.json", {**result["snapshot"], "term": result["term"]}, 0o644)
            owner = result["owner"]
            term = result["term"]
            if ready and owner and owner != identity_["id"]:
                # After a late renewal, reuse the scheduled beat at the remaining timeout.
                wake = min(wake, sent + result["remaining_ms"] / 1000 + 0.05)
            if owner == identity_["id"] and ready:
                # Anchor the local watchdog before the request. Leave headroom for demotion.
                if deadline and time.monotonic() >= deadline:
                    raise RuntimeError("renewal arrived after the local lease cutoff")
                deadline = sent + result["remaining_ms"] / 1000 - 3
                if time.monotonic() >= deadline:
                    change(config["user"], False, interrupted=True)
                    deadline = 0
                else:
                    with (STATE / "election.lock").open("a") as lock:
                        fcntl.flock(lock, fcntl.LOCK_EX)
                        if not load(CONFIG)["elect"]:
                            deadline = 0
                            continue
                        change(config["user"], True, deadline=deadline)
                    if (not (RUN / "ingress-ready").exists() and Path("/etc/backend-fleet/tunnel.yml").is_file()
                            and probe("http://127.0.0.1/_fleet/ready", b"ready")
                            and probe("http://127.0.0.1:3300/api/health", b'"ok"')):
                        atomic(RUN / "ingress-ready", b"ready\n")
                        try:
                            subprocess.run(["systemctl", "start", "--no-block", "backend-fleet-ingress.service"], check=True)
                        except subprocess.SubprocessError:
                            (RUN / "ingress-ready").unlink(missing_ok=True)
                            raise
            elif deadline or (config["managed"] and (RUN / "primary").exists()):
                change(config["user"], False, interrupted=ready)
                deadline = 0
            elif paired and ready and owner and owner == load(BROKER)["peer"]:
                # Only the standby pulls. systemd coalesces overlapping requests and
                # the transfer never runs on the heartbeat thread.
                ctl(config["user"], "system", "start", "--no-block", "backend-fleet-broker-sync.service", check=False)
        except (OSError, ValueError, RuntimeError, http.client.HTTPException, subprocess.SubprocessError) as error:
            print("Fleet heartbeat:", error, flush=True)
            # A link can recover between the last scheduled beat and withdrawal.
            # Leave two seconds for a reply, still bounded by the original lease.
            retry_at = time.monotonic() + 2
            if retry_at + 2 <= deadline <= wake:
                wake = retry_at
                print("Fleet renewal retry in 2s before the existing cutoff", flush=True)
        if deadline and time.monotonic() >= deadline:
            print("Fleet role withdrawn: no confirmed renewal before the local lease cutoff", flush=True)
            change(config["user"], False, interrupted=config.get("elect", False))
            deadline = 0
        # The process watchdog is local to systemd. Only the registry beat contacts the fleet.
        until = min(wake, deadline) if deadline else wake
        while (remaining := until - time.monotonic()) > 0:
            notify("WATCHDOG=1")
            time.sleep(min(5, remaining))


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("settings").add_argument("connection", nargs="?", default="")
    p = sub.add_parser("prepare")
    p.add_argument("--user", required=True)
    p.add_argument("--name")
    p.add_argument("--ssh-host")
    p.add_argument("--registry")
    p.add_argument("--legacy-url")
    p.add_argument("--socks-port", type=int)
    p.add_argument("--observe", action="store_true")
    p.add_argument("--ops-peer")
    sub.add_parser("identity")
    sub.add_parser("join")
    sub.add_parser("run")
    sub.add_parser("reload")
    sub.add_parser("shutdown")
    sub.add_parser("status")
    sub.add_parser("keys").add_argument("socks_port", type=int)
    p = sub.add_parser("activate")
    p.add_argument("state", choices=["eligible", "standby"])
    p.add_argument("--if-idle", action="store_true", help="Hold an idle node before changing its release")
    args = parser.parse_args()
    if args.action == "settings":
        print(json.dumps(enrollment_settings(args.connection)))
        return
    if args.action == "prepare":
        for key, value in enrollment_settings().items():
            if getattr(args, key) is None:
                setattr(args, key, value)
        if not args.ssh_host:
            parser.error("Supply --ssh-host with the address reachable by fleet peers")
        return setup(args)
    if args.action == "keys":
        return reconcile_keys(json.load(sys.stdin), args.socks_port)
    cfg = load(CONFIG)
    # Only the controller should notify systemd. Do not pass its socket to helpers.
    os.environ.pop("NOTIFY_SOCKET", None)
    if args.action == "run":
        return run()
    if args.action == "reload":
        return reload_controller()
    if args.action == "shutdown":
        failed = os.getenv("SERVICE_RESULT") in {"timeout", "watchdog", "exit-code", "signal", "core-dump", "oom-kill"}
        if cfg["managed"] and ((RUN / "primary").exists() or RESUME.exists()):
            change(cfg["user"], False, interrupted=failed and cfg.get("elect", False))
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
        with (STATE / "election.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            if args.if_idle and (any((RUN / flag).exists() for flag in ("primary", "funded", "broker-session", "broker-owner"))
                                 or subprocess.run(["systemctl", "is-active", "--quiet", "backend.service"]).returncode == 0):
                raise SystemExit("The node is serving. Switch ownership before staging a release.")
            cfg = load(CONFIG)
            cfg["elect"] = args.state == "eligible"
            if not cfg["elect"]:
                RESUME.unlink(missing_ok=True)
            write_json(CONFIG, cfg)


if __name__ == "__main__":
    main()
