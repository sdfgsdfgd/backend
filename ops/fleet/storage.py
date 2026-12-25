"""Fleet replica retention. Install with 'enroll storage <rollout.json release_sha256>'.

Reapply on seed changes. Only replicas with a staged release opt in. No broker connection.
"""

from collections import Counter
from datetime import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from uuid import UUID

HOME = Path.home()
FLEET = HOME / ".local/share/backend-fleet"
BOT = HOME / ".local/state/tradebot"
WATCH = BOT / "observations"
RUN = Path("/run/backend-fleet")
UNIT = "backend-fleet-storage"
HOUR = 3600


def read(path):
    return json.loads(path.read_bytes()) if path.is_file() else {}


def install(user, pin):
    import pwd
    from services import STATE, atomic

    home = Path(pwd.getpwnam(user).pw_dir)
    root = home / ".local/share/backend-fleet/releases"
    if not re.fullmatch("[0-9a-f]{64}", pin) or not any(
        hashlib.sha256(p.read_bytes()).hexdigest() == pin for p in root.glob("*/release.json")
    ):
        raise ValueError("Rollout release absent on this replica")
    for key in ("release", "staged"):
        if not read(STATE / f"{key}.json").get("source"):
            raise ValueError("Storage policy requires a staged fleet replica")

    system = Path("/etc/systemd/system")
    script = Path("/usr/local/lib/backend-fleet/storage.py")
    atomic(script, Path(__file__).read_bytes())
    atomic(system / f"{UNIT}.service", f"""[Unit]
Description=Expire closed Gateway diagnostics and redundant fleet staging
ConditionPathExists={STATE}/release.json

[Service]
Type=oneshot
User={user}
LoadCredential=release:{STATE}/release.json
LoadCredential=staged:{STATE}/staged.json
ExecStart=/usr/bin/python3 -IB {script} apply {pin}
Nice=19
IOSchedulingClass=idle
TimeoutStartSec=12min
UMask=0077
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=strict
ReadWritePaths=-{home}/Jts -{home}/.local/state/tradebot/incidents -{home}/.local/state/tradebot/observations {home}/.local/share/backend-fleet
""".encode())
    atomic(system / f"{UNIT}.timer", b"""[Unit]
Description=Check fleet storage every fifteen minutes

[Timer]
OnCalendar=*:0/15
Persistent=true
AccuracySec=15s

[Install]
WantedBy=timers.target
""")
    scan = atomic(system / "node-dir-usage.timer.d/95-storage.conf", b"""[Unit]
Description=Collect directory sizes every six hours

[Timer]
OnBootSec=
OnUnitActiveSec=
OnCalendar=*-*-* 00,06,12,18:00:00
Persistent=true
""")
    journal = atomic(Path("/etc/systemd/journald.conf.d/99-storage.conf"), b"[Journal]\nSystemMaxUse=1G\n")
    # Split only syslog out of the distribution stanza. Leave auth, mail and kernel history alone.
    rsyslog = Path("/etc/logrotate.d/rsyslog")
    if rsyslog.is_file():
        original = rsyslog.read_bytes()
        rule = b"/var/log/syslog\n"
        if original.startswith(rule) and not original.startswith(rule + b"{"):
            if not original.startswith(rule + b"/var/log/") or b"/usr/lib/rsyslog/rsyslog-rotate" not in original:
                raise ValueError("Unrecognized syslog rotation")
            atomic(rsyslog, rule + b"""{
    daily
    rotate 7
    missingok
    notifempty
    compress
    postrotate
        /usr/lib/rsyslog/rsyslog-rotate
    endscript
}
""" + original[len(rule):])
    subprocess.run(["systemctl", "daemon-reload"], check=True)
    if journal:
        subprocess.run(["systemctl", "restart", "systemd-journald"], check=True)
        subprocess.run(["journalctl", "--rotate", "--vacuum-size=1G", "--quiet"], check=True)
    if scan:
        subprocess.run(["systemctl", "restart", "node-dir-usage.timer"], check=True)
    subprocess.run(["systemctl", "enable", "--now", UNIT + ".timer"], check=True)


class Retention:
    def __init__(self, apply):
        self.apply = apply
        self.now = time.time()
        self.cutoff = self.now - 12 * HOUR
        self.removed = Counter()
        self.scan_open()

    def scan_open(self):
        self.busy = set()
        for proc in Path("/proc").glob("[0-9]*"):
            try:
                if proc.stat().st_uid != os.getuid():
                    continue
                for fd in (proc / "cwd", *(proc / "fd").iterdir()):
                    try:
                        name = os.readlink(fd)
                        if name.startswith(str(HOME) + "/"):
                            p = Path(name)
                            self.busy.add(p)
                            self.busy.update(p.parents)
                    except FileNotFoundError:
                        pass
            except (FileNotFoundError, ProcessLookupError):
                pass
            except PermissionError:
                if "tradebot-ib-gateway" in (proc / "cgroup").read_text():
                    raise

    def remove(self, path, kind):
        if path in self.busy or path.resolve() != path:
            return
        if kind in ("workspaces", "journals", "market", "releases", "prefetch") and path.is_dir():
            if (path / ".git").exists() or path.is_mount():
                return
            if self.apply:
                shutil.rmtree(path)
            print(kind, path.relative_to(HOME))
        elif path.is_file():
            s = path.stat()
            if s.st_uid != os.getuid() or s.st_nlink != 1 or s.st_mtime > self.cutoff:
                return
            if self.apply:
                path.unlink()
            self.removed[kind + "_bytes"] += s.st_blocks * 512
        else:
            return
        self.removed[kind] += 1

    def diagnostics(self):
        state = read(Path(f"/run/user/{os.getuid()}/tradebot-ib-gateway-ensure-state.json"))
        self.busy.update(map(Path, (state.get("native_log_sources") or {}).get("paths", [])))
        for d in (BOT / "incidents").glob("*"):
            if d.is_symlink() or not d.is_dir():
                continue
            if d.name.startswith("gateway-drop-"):
                incident = read(d / "incident.json")
                rows = incident.get("native_logs", []) + incident.get("latest_native_logs", [])
                for event in incident.get("native_log_captures", []):
                    rows += event["results"]
                recovered = incident.get("recovered_at_utc")
                if (incident.get("schema") != "tradebot.gateway-incident.v1" or not recovered
                        or datetime.fromisoformat(recovered).timestamp() > self.cutoff
                        or any(r.get("status") == "export_pending" for r in rows)):
                    self.busy.update(Path(r["source"]) for r in rows if r.get("source"))
                    continue
            for p in d.glob("native-*.ibgzenc"):
                if d.name.startswith("gateway-drop-") or p.with_suffix(".json").is_file():
                    self.remove(p, "incident")
        # Filenames record the start. A session may write to one file for more than 20 hours.
        if state or not (RUN / "broker-session").exists():
            for p in (HOME / "Jts").glob("*/*.ibgzenc"):
                if re.fullmatch(r"(api\.\d+|ibgateway)\.\d{8}\.\d{6}\.ibgzenc", p.name):
                    self.remove(p, "gateway")

    def workspaces(self):
        # Only disposable handoff targets. Never follow their links into the working repository.
        targets = []
        for base in (WATCH, FLEET / "stage"):
            for root, dirs, files in os.walk(base):
                folder = Path(root)
                for name in files:
                    if name.startswith("native-") and name.endswith(".ibgzenc"):
                        self.remove(folder / name, "investigation")
                if "target" not in dirs:
                    continue
                dirs.remove("target")
                target = folder / "target"
                if (not (target / "tradebot").is_dir() or target in self.busy or target.resolve() != target
                        or target.is_mount() or (target / ".git").exists()):
                    continue
                plan = read(folder / "prepared.json") or read(folder / "preview.json")
                adopted = read(folder / "adopted.json") or read(folder / "local-adopted.json")
                deployed = read(folder / "deployed.json") or read(folder / "completed.json")
                if plan.get("adoption_id"):
                    done = (adopted.get("status") == "ACTIVATED" and adopted.get("adoption_id") == plan["adoption_id"]
                            and adopted.get("receipt_id") and adopted["receipt_id"] == deployed.get("receipt"))
                else:
                    current = read(folder / "native-preparation.json")
                    done = (current.get("status") == "CURRENT" and current.get("receipt_id")
                            and current["receipt_id"] == deployed.get("current_source_receipt")
                            and read(folder / "integrity-after.json").get("failures") == [])
                    if not done:
                        continue
                if folder.stat().st_mtime < self.now - (900 if done else 7 * 24 * HOUR):
                    targets.append(target)
        if not targets:
            return
        # Unlinking a hard link changes ctime. Batch the aliases between ledger reads.
        live = HOME / "Desktop/py/tradebot/db/calibration"
        for ledger in live.glob("*.jsonl"):
            links = [d / "db/calibration" / ledger.name for d in targets]
            aliases = [p for p in links if p.is_file() and p.resolve() == p and p.samefile(ledger)]
            if self.apply and aliases:
                if ledger in self.busy:
                    return
                with ledger.open("rb") as stream:
                    try:
                        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    except BlockingIOError:
                        return
                    for alias in aliases:
                        alias.unlink()
        for target in targets:
            self.remove(target, "workspaces")

    @staticmethod
    def commissioned_at_ns():
        """Only retire a migration after the receiving node has been funded."""
        if (all((RUN / name).is_file() for name in ("primary", "broker-session", "broker-owner", "funded"))
                and (RUN / "broker-owner").read_bytes() == (RUN / "node-id").read_bytes()):
            return (RUN / "funded").stat().st_mtime_ns
        return 0

    def archives(self, pin):
        # Keep installed, staged and rollout releases. The donor holds historical versions.
        creds = Path(os.environ["CREDENTIALS_DIRECTORY"])
        receipts = [read(creds / name) for name in ("release", "staged")]
        keep = {Path(r["source"]).resolve() for r in receipts}
        releases = sorted((FLEET / "releases").glob("*/release.json"), key=lambda f: f.stat().st_mtime_ns)
        seed = next(f for f in releases if hashlib.sha256(f.read_bytes()).hexdigest() == pin)
        old = releases[:releases.index(seed)]
        candidates = [f for f in old if f.parent not in keep]
        journals = FLEET / "journals"
        market = FLEET / "market"
        pairs = [(f, market / f.parent.name / "market.json") for f in journals.glob("handover-*/journals.json")
                 if read(f).get("warm") is False and (market / f.parent.name / "market.json").is_file()]
        commissioned = self.commissioned_at_ns()
        if pairs and commissioned:
            latest = max(pairs, key=lambda pair: read(pair[0])["captured_at"])
            if any(f.stat().st_ctime_ns >= commissioned for f in latest):
                return
            # Retire the complete pair together, including older warm inputs, after peer verification.
            for newest in latest:
                candidates.extend(f for f in newest.parent.parent.glob(f"*/{newest.name}")
                                  if f.stat().st_ctime_ns < commissioned
                                  and read(f)["captured_at"] <= read(newest)["captured_at"])
            prefetch = market / ("prefetch-" + latest[0].parent.name)
            if prefetch.is_dir():
                files = read(latest[1])["files"]
                for p in prefetch.rglob("*"):
                    if p.is_file():
                        dest = latest[1].parent / p.relative_to(prefetch)
                        expected = files[str(p.relative_to(prefetch))]
                        for copy in (p, dest):
                            with copy.open("rb") as stream:
                                if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
                                    raise ValueError("Incomplete market transfer")
                self.remove(prefetch, "prefetch")
        if not candidates:
            return
        # A replica can retire only sealed generations whose exact files still exist on the donor.
        node = (RUN / "node-id").read_text().strip()
        peer, = [UUID(n["id"]) for n in read(RUN / "nodes.json")["nodes"] if n["id"] != node]
        ssh = ["ssh", "-T", "-F", str(HOME / ".ssh/backend-fleet/config"), "-oBatchMode=yes",
               "-oConnectTimeout=8", "-oStrictHostKeyChecking=yes", f"fleet-{peer}",
               f'test "$(cat /run/backend-fleet/node-id)" = {peer} && cd ~/.local/share/backend-fleet'
               ' && exec ionice -c3 nice -n19 sha256sum -c --status -']
        checks = {}
        for manifest in candidates:
            folder = manifest.parent
            sealed = manifest.read_bytes()
            entries = {folder / k: v for k, v in json.loads(sealed)["files"].items()}
            if not entries:
                raise ValueError(f"Empty archive {folder}")
            entries[manifest] = hashlib.sha256(sealed).hexdigest()
            if folder.parent in (journals, market) and any(p.lstat().st_ctime_ns >= commissioned for p in entries):
                return
            if set(entries) != {p for p in folder.rglob("*") if not p.is_dir()} or any(
                p.resolve() != p or not p.is_file() or not re.fullmatch("[0-9a-f]{64}", h)
                or any(c in str(p) for c in "\n\r\\")
                for p, h in entries.items()
            ):
                raise ValueError(f"Unsealed archive {folder}")
            checks.update(entries)
        body = "".join(f"{digest}  {p.relative_to(FLEET)}\n" for p, digest in checks.items()).encode()
        if self.apply:
            print("Verifying", len(checks), "archive files against both nodes", flush=True)
            subprocess.run(ssh, input=body, check=True, timeout=480)
            subprocess.run(["sha256sum", "-c", "--status", "-"], cwd=FLEET, input=body, check=True)
            self.scan_open()
            if any(p.lstat().st_ctime > self.now for p in checks) or any(
                d.stat().st_ctime > self.now for f in candidates for d in (f.parent, *f.parent.rglob("*/"))
            ):
                raise ValueError("Archive changed during verification")
        if self.commissioned_at_ns() != commissioned or any(f.parent in self.busy for f in candidates):
            return
        for manifest in candidates:
            self.remove(manifest.parent, manifest.parent.parent.name)


if __name__ == "__main__":
    if sys.argv[1] == "install":
        install(*sys.argv[2:])
    else:
        mode, pin = sys.argv[1:]
        if mode not in ("preview", "apply") or os.getuid() == 0:
            raise SystemExit("Run preview or apply as the fleet account")
        with (FLEET / "storage.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            policy = Retention(mode == "apply")
            try:
                policy.diagnostics()
                authority = Path(f"/run/user/{os.getuid()}/tradebot-live-account.authority.lock")
                if authority.exists():
                    with authority.open("rb") as handoff:
                        try:
                            fcntl.flock(handoff, fcntl.LOCK_SH | fcntl.LOCK_NB)
                        except BlockingIOError:
                            pass
                        else:
                            policy.workspaces()
                else:
                    policy.workspaces()
                policy.archives(pin)
            finally:
                print(mode, json.dumps(policy.removed, sort_keys=True))
