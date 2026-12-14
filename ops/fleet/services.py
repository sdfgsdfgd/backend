"""Install role gates in both systemd managers and manage the existing units as a group."""

import argparse
from contextlib import nullcontext
import fcntl
import grp
import json
import os
from pathlib import Path
import pwd
import re
import subprocess
import time

BASE = Path(__file__).resolve().parent
RUN = Path("/run/backend-fleet")
STATE = Path("/var/lib/backend-fleet")
TARGET = "backend-fleet-primary.target"
RESUME = RUN / "broker-resume"


def atomic(path, data, mode=0o644):
    import tempfile

    if path.is_file() and path.stat().st_mode & 0o777 == mode and path.read_bytes() == data:
        return False
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        tmp = Path(stream.name)
        try:
            os.fchmod(stream.fileno(), mode)
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
            os.replace(tmp, path)
        finally:
            tmp.unlink(missing_ok=True)
    return True


def ctl(user, manager, *args, check=True):
    prefix = (
        []
        if manager == "system"
        else [
            "runuser",
            "-u",
            user,
            "--",
            "env",
            "XDG_RUNTIME_DIR=/run/user/" + str(pwd.getpwnam(user).pw_uid),
        ]
    )
    return subprocess.run(
        [*prefix, "systemctl", *(["--user"] if manager == "user" else []), *args], check=check
    )


def baseline():
    """Enable the native monitoring units on every provisioned node."""
    units = json.loads((BASE / "roles.json").read_text())["system"]["baseline"]
    triggered = [n.removesuffix(".timer") + ".service" for n in units if n.endswith(".timer")]
    gate = f"[Unit]\nConditionPathExists={STATE}/release.json\n".encode()
    changed = False
    for name in units + triggered:
        path = Path("/etc/systemd/system") / (name + ".d") / "92-backend-fleet.conf"
        changed |= atomic(path, gate)
    if changed:
        subprocess.run(["systemctl", "daemon-reload"], check=True)
    if (STATE / "release.json").is_file():
        subprocess.run(["systemctl", "enable", "--now", "--no-block", *units], check=True)


def configure(user):
    roles = json.loads((BASE / "roles.json").read_text())
    native_trading = (STATE / "native-trading.json").exists()
    provisioned = (STATE / "release.json").is_file()
    trading_gate = f"ConditionPathExists=|{RUN}/primary\nConditionPathExists=|{RUN}/trading-delegated\n"
    for manager, group in roles.items():
        root = Path("/etc/systemd") / manager
        primary = list(group["start"])
        session = set(group.get("session", []))
        if manager == "user" and not native_trading and (STATE / "stock-timers.json").is_file():
            timers = json.loads((STATE / "stock-timers.json").read_text())
            if not all(re.fullmatch(r"tradebot-[a-z0-9-]+\.timer", t) for t in timers):
                raise ValueError("Invalid stock timer")
            primary += timers
            session.update(timers)
        for name in dict.fromkeys(primary + group["guard"] + group["funded"] + list(group.get("session", []))):
            # Stock gates are provisioned once. Tradebot owns commissioned unit definitions.
            if name.startswith("tradebot-") and (native_trading or provisioned):
                continue
            condition = (
                trading_gate
                if manager == "user" and name.startswith("tradebot-")
                else f"ConditionPathExists={RUN}/primary\n"
            )
            gate = "[Unit]\nPartOf=" + TARGET + "\n" + condition
            if name in session:
                gate += f"ConditionPathExists={RUN}/broker-session\n"
            elif name in group["funded"]:
                gate += f"ConditionPathExists={RUN}/funded\n"
            if manager == "system" and name == "backend.service":
                gate += "After=postgresql@17-main.service\nRequires=postgresql@17-main.service\n[Service]\nEnvironmentFile=-/etc/backend-fleet/node.env\n"
            atomic(root / (name + ".d") / "92-backend-fleet.conf", gate.encode())
        target = (
            "[Unit]\nDescription=Fleet primary workloads\nConditionPathExists=/run/backend-fleet/primary\nWants="
            + " ".join(primary)
            + "\n"
        )
        atomic(root / TARGET, target.encode())
        ctl(user, manager, "daemon-reload")
    baseline()
    firewall_gate = Path("/etc/systemd/system/tradebot-ib-loopback-firewall.service.d/92-backend-fleet.conf")
    if not provisioned and firewall_gate.is_file() and "PartOf=" + TARGET in firewall_gate.read_text():
        firewall_gate.unlink()
        ctl(user, "system", "daemon-reload")
    groups = subprocess.check_output(
        ["systemctl", "show", "backend.service", "-p", "SupplementaryGroups", "--value"], text=True
    ).split()
    for group in groups:
        try:
            grp.getgrnam(group)
        except KeyError:
            if not re.fullmatch(r"[a-z_][a-z0-9_-]*", group):
                raise ValueError("Invalid service group")
            subprocess.run(["groupadd", "--system", group], check=True)
    # Existing native displays are retained on adoption. Fresh nodes get an isolated display.
    override = (
        Path(pwd.getpwnam(user).pw_dir)
        / ".config/systemd/user/server_py.service.d/95-backend-fleet-release.conf"
    )
    if override.exists():
        current = override.read_text()
        if "/usr/local/lib/backend-fleet/browser-session" not in current:
            updated = current.replace(
                '-nolisten tcp" ', '-nolisten tcp" /usr/local/lib/backend-fleet/browser-session '
            )
            atomic(override, updated.encode())
            os.chown(override, pwd.getpwnam(user).pw_uid, pwd.getpwnam(user).pw_gid)
            ctl(user, "user", "daemon-reload")


def change(user, active, *, interrupted=False):
    gate = RUN / "primary"
    RUN.mkdir(mode=0o755, parents=True, exist_ok=True)
    if active:
        if not gate.exists():
            atomic(gate, b"primary\n")
            try:
                for manager in ("system", "user"):
                    ctl(user, manager, "start", "--no-block", TARGET)
            except subprocess.SubprocessError:
                change(user, False)
                raise
        # A confirmed renewal is also the retry clock. Broker checks run off the
        # heartbeat thread, serialized by systemd and owned by Tradebot.
        if (RESUME.is_file() and not (RUN / "funded").exists()
                and not Path("/etc/backend-fleet-broker-fenced").exists()):
            ctl(user, "system", "start", "--no-block", "backend-fleet-broker-resume.service", check=False)
    else:
        with ((STATE / "election.lock").open("a") if interrupted else nullcontext()) as lock:
            if lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
            try:
                if not interrupted or (RUN / "funded").is_file():
                    RESUME.unlink(missing_ok=True)
                if (interrupted and gate.exists() and (RUN / "funded").is_file()
                        and (RUN / "broker-session").is_file()
                        and not Path("/etc/backend-fleet-broker-fenced").exists()
                        and (RUN / "broker-owner").read_bytes() == (RUN / "node-id").read_bytes()):
                    # Revoke the grant, retaining its provenance only. No unit accepts this as authority.
                    os.replace(RUN / "funded", RESUME)
                    os.utime(RESUME)
            except OSError as exc:
                print(f"Fleet broker recovery receipt unavailable: errno={exc.errno}", flush=True)
            for marker in ("primary", "ingress-ready", "funded", "broker-session", "broker-owner"):
                (RUN / marker).unlink(missing_ok=True)
        # Stopping the target propagates to its PartOf members, including timer-activated services.
        for manager in ("user", "system"):
            ctl(user, manager, "stop", "--no-block", TARGET)


def loaded(user, manager):
    """Capture actual process/trigger state, including units started outside a target."""
    prefix = (
        []
        if manager == "system"
        else [
            "runuser",
            "-u",
            user,
            "--",
            "env",
            "XDG_RUNTIME_DIR=/run/user/" + str(pwd.getpwnam(user).pw_uid),
        ]
    )
    command = [
        *prefix,
        "systemctl",
        *(["--user"] if manager == "user" else []),
        "list-units",
        "--state=active,activating",
        "--plain",
        "--no-legend",
        "--no-pager",
    ]
    units = {
        line.split()[0] for line in subprocess.check_output(command, text=True).splitlines() if line.strip()
    }
    groups = json.loads((BASE / "roles.json").read_text())[manager]
    names = {name for kind, units in groups.items() if kind != "baseline" for name in units}
    return sorted(
        n
        for n in units
        if n in names or (n.startswith("tradebot-") and n.endswith((".service", ".path", ".timer", ".target")))
    )


def quiesce(user, checkpoint=None):
    old = {m: loaded(user, m) for m in ("system", "user")}
    path = STATE / ("handover-" + str(time.time_ns()) + ".json")
    atomic(path, json.dumps(old, indent=2).encode(), 0o600)
    # A held gateway permits read-only broker reconciliation. No second gateway is started.
    retained = {
        "tradebot-ib-gateway.service",
        "tradebot-ib-gateway-ensure.service",
        "tradebot-ib-loopback-firewall.service",
    }
    if (STATE / "native-trading.json").exists():
        retained.update(n for units in old.values() for n in units if n.startswith("tradebot-"))
    # Freeze before stopping timers so pending activations cannot start a funded service.
    RESUME.unlink(missing_ok=True)
    config = STATE / "config.json"
    if not config.is_file() or not json.loads(config.read_bytes()).get("managed"):
        configure(user)
    (RUN / "funded").unlink(missing_ok=True)
    (RUN / "primary").unlink(missing_ok=True)
    (RUN / "ingress-ready").unlink(missing_ok=True)
    database = {"postgresql.service", "postgresql@17-main.service"}
    for manager in ("user", "system"):
        units = [n for n in old[manager] if n not in retained]
        if manager == "system" and checkpoint:
            units = [n for n in units if n not in database]
        if units:
            ctl(user, manager, "stop", *units)
    if checkpoint:
        from release import capture_data, checksum

        if checkpoint.exists():
            raise ValueError("A new checkpoint directory is required")
        checkpoint.mkdir(parents=True, mode=0o700)
        try:
            capture_data(checkpoint)
            meta = {
                "captured_at": time.time(),
                "files": {n: checksum(checkpoint / n) for n in ["database.dump", "grafana.db"]},
            }
            atomic(checkpoint / "release.json", json.dumps(meta).encode(), 0o600)
            account = pwd.getpwnam(user)
            for f in [*checkpoint.iterdir(), checkpoint]:
                os.chown(f, account.pw_uid, account.pw_gid)
        finally:
            active = set(old["system"]) & database
            if active:
                ctl(user, "system", "stop", *active)
    unexpected = {m: sorted(set(loaded(user, m)) - retained) for m in ("system", "user")}
    if any(unexpected.values()):
        raise SystemExit("Workloads still active: " + str(unexpected))
    print("Service handover receipt:", path, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "action",
        choices=["configure", "stop", "quiesce", "inventory"],
    )
    parser.add_argument("--user")
    parser.add_argument("--checkpoint", type=Path)
    args = parser.parse_args()
    username = args.user or json.loads((STATE / "config.json").read_text())["user"]
    if args.action == "configure":
        configure(username)
    elif args.action == "quiesce":
        quiesce(username, args.checkpoint)
    elif args.action == "inventory":
        print(json.dumps({m: loaded(username, m) for m in ["system", "user"]}, indent=2))
    else:
        change(username, False)
