"""Install role gates in both systemd managers and manage the existing units as a group."""

import argparse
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


def configure(user):
    roles = json.loads((BASE / "roles.json").read_text())
    native_trading = (STATE / "native-trading.json").exists()
    trading_gate = f"ConditionPathExists=|{RUN}/primary\nConditionPathExists=|{RUN}/trading-delegated\n"
    for manager, group in roles.items():
        root = Path("/etc/systemd") / manager
        if manager == "user" and not native_trading and (STATE / "stock-timers.json").is_file():
            timers = json.loads((STATE / "stock-timers.json").read_text())
            if not all(re.fullmatch(r"tradebot-[a-z0-9-]+\.timer", t) for t in timers):
                raise ValueError("Invalid stock timer")
            group["start"] += timers
        for name in group["start"] + group["guard"] + group["funded"]:
            if native_trading and name.startswith("tradebot-"):
                continue
            condition = (
                trading_gate
                if manager == "user" and name.startswith("tradebot-")
                else f"ConditionPathExists={RUN}/primary\n"
            )
            gate = "[Unit]\nPartOf=" + TARGET + "\n" + condition
            if name in group["funded"]:
                # These stock control targets have no workloads. Preflight reads their active state.
                marker = (
                    "broker-session"
                    if name in ("tradebot-gold-trading.target", "tradebot-mcl-trading.target")
                    else "funded"
                )
                gate += f"ConditionPathExists={RUN}/{marker}\n"
            if manager == "system" and name == "backend.service":
                gate += "After=postgresql@17-main.service\nRequires=postgresql@17-main.service\n[Service]\nEnvironmentFile=-/etc/backend-fleet/node.env\n"
            atomic(root / (name + ".d") / "92-backend-fleet.conf", gate.encode())
        if manager == "user" and not native_trading:
            # More specific units shadow the prefix drop-in of the same name.
            # Authentication and read-only preflight precede funding.
            for name in (
                "tradebot-ib-gateway",
                "tradebot-ib-gateway-login",
                "tradebot-ib-gateway-ensure",
                "tradebot-ib-preflight",
            ):
                gate = (
                    f"[Unit]\nPartOf={TARGET}\n" + trading_gate + f"ConditionPathExists={RUN}/broker-session\n"
                )
                atomic(root / (name + ".service.d") / "92-backend-fleet.conf", gate.encode())
        target = (
            "[Unit]\nDescription=Fleet primary workloads\nConditionPathExists=/run/backend-fleet/primary\nWants="
            + " ".join(group["start"])
            + "\n"
        )
        atomic(root / TARGET, target.encode())
        ctl(user, manager, "daemon-reload")
    firewall_gate = Path("/etc/systemd/system/tradebot-ib-loopback-firewall.service.d/92-backend-fleet.conf")
    if firewall_gate.is_file() and "PartOf=" + TARGET in firewall_gate.read_text():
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


def change(user, active):
    gate = RUN / "primary"
    RUN.mkdir(mode=0o755, parents=True, exist_ok=True)
    if active:
        if gate.exists():
            return
        atomic(gate, b"primary\n")
        for manager in ("system", "user"):
            ctl(user, manager, "start", "--no-block", TARGET)
    else:
        gate.unlink(missing_ok=True)
        (RUN / "ingress-ready").unlink(missing_ok=True)
        (RUN / "funded").unlink(missing_ok=True)
        (RUN / "broker-session").unlink(missing_ok=True)
        broker_owner(user)
        # Stopping the target propagates to its PartOf members, including timer-activated services.
        for manager in ("user", "system"):
            ctl(user, manager, "stop", "--no-block", TARGET)


def broker_owner(user):
    """Expose an owner only while the designated runtime has a fresh native broker receipt."""
    marker = RUN / "broker-owner"
    commissioned = not Path("/etc/backend-fleet-broker-fenced").exists() and (
        (STATE / "native-trading.json").is_file()
        or (RUN / "funded").is_file()
        and any((RUN / n).is_file() for n in ("primary", "trading-delegated"))
    )
    if commissioned:
        receipt = Path("/run/user") / str(pwd.getpwnam(user).pw_uid) / "tradebot-ib-preflight.json"
        try:
            facts = json.loads(receipt.read_bytes())["facts"]
            supervisor = receipt.with_name("tradebot-ib-gateway-ensure-state.json")
            connection = json.loads(supervisor.read_bytes())
            if (
                0 <= time.time() - receipt.stat().st_mtime < 360
                and 0 <= time.time() - supervisor.stat().st_mtime < 180
                and connection.get("broker_connected")
                and connection.get("api_authenticated")
                and facts["gateway"]["expected_account_returned"]
                and facts["broker"]["positions_fresh"]
                and facts["broker"]["open_orders_fresh"]
            ):
                atomic(marker, (RUN / "node-id").read_bytes())
                return
        except (OSError, ValueError, KeyError):
            pass
    marker.unlink(missing_ok=True)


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
    names = set(groups["guard"] + groups["funded"] + groups["start"])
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


def preserve_native_trading(user):
    """Keep the separately commissioned broker owner on its audited stock unit definitions."""
    active = loaded(user, "user")
    triggers = [n for n in active if n.startswith("tradebot-") and n.endswith((".timer", ".path", ".target"))]
    if triggers:
        ctl(user, "user", "stop", *triggers)
    for root in [Path("/etc/systemd/system"), Path("/etc/systemd/user")]:
        for f in root.glob("tradebot-*.d/92-backend-fleet.conf"):
            content = f.read_text()
            if "PartOf=" + TARGET not in content or "ConditionPathExists=/run/backend-fleet/" not in content:
                raise ValueError("Unrecognized drop-in: " + str(f))
            f.unlink()
    atomic(
        STATE / "native-trading.json",
        json.dumps({"service_account": user, "authority": "existing commissioned broker owner"}).encode(),
        0o600,
    )
    configure(user)
    print("Native Tradebot definitions restored. No execution unit was started.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "action",
        choices=["configure", "stop", "quiesce", "inventory", "preserve-native-trading", "broker-owner"],
    )
    parser.add_argument("--user")
    parser.add_argument("--checkpoint", type=Path)
    args = parser.parse_args()
    username = args.user or json.loads((STATE / "config.json").read_text())["user"]
    if args.action == "broker-owner":
        broker_owner(username)
    elif args.action == "preserve-native-trading":
        preserve_native_trading(username)
    elif args.action == "configure":
        configure(username)
    elif args.action == "quiesce":
        quiesce(username, args.checkpoint)
    elif args.action == "inventory":
        print(json.dumps({m: loaded(username, m) for m in ["system", "user"]}, indent=2))
    else:
        change(username, False)
