"""Supervised funded handoff. Web elections never grant broker authority."""

import argparse
import json
import os
from pathlib import Path
import pwd
import re
import subprocess
import time
from uuid import UUID

from role import RUN, atomic, broker_owner, ctl, loaded


def fence(user, previous):
    previous = str(UUID(previous))
    node = (RUN / "node-id").read_text().strip()
    members = json.loads((RUN / "nodes.json").read_bytes())["nodes"]
    if previous == node or previous not in {row["id"] for row in members}:
        raise ValueError("The previous broker must be an enrolled peer")
    command = """set -eu
test -s /etc/backend-fleet-broker-fenced
test -z "$(ss -Hlnt 'sport = :4001')"
test -z "$(systemctl --user list-units --state=active,activating --no-legend --plain 'tradebot-*')"
cat /run/backend-fleet/broker-fenced
echo
cat /proc/sys/kernel/random/boot_id"""
    account = pwd.getpwnam(user)
    home = Path(account.pw_dir)
    result = subprocess.check_output(
        [
            "runuser",
            "-u",
            user,
            "--",
            "ssh",
            "-T",
            "-F",
            str(home / ".ssh/backend-fleet/config"),
            "-o",
            "ConnectTimeout=6",
            "-o",
            "BatchMode=yes",
            "fleet-" + previous,
            command,
        ],
        text=True,
        timeout=20,
    ).splitlines()
    proof = json.loads(result[0])
    if proof["id"] != previous or proof["boot"] != result[-1]:
        raise ValueError("Invalid incumbent broker fence")
    return proof


def start_session(user, previous):
    proof = fence(user, previous)
    account = pwd.getpwnam(user)
    home = Path(account.pw_dir)
    if (RUN / "funded").exists() or Path("/etc/backend-fleet-broker-fenced").exists():
        raise ValueError("The broker candidate is funded or locally fenced")
    local = home / ".local/share/backend-fleet/previous-broker-fence.json"
    if (RUN / "broker-session").is_file():
        if json.loads((RUN / "broker-session").read_bytes()) != proof:
            raise ValueError("A separate supervised session is active")
    else:
        if subprocess.check_output(["ss", "-Hlnt", "sport = :4001"]).strip():
            raise ValueError("An unmanaged local Gateway is already listening")
        contents = json.dumps(proof, sort_keys=True).encode()
        atomic(local, contents, 0o600)
        os.chown(local, account.pw_uid, account.pw_gid)
        for name in ("trading-delegated", "broker-session"):
            atomic(RUN / name, contents)
        (RUN / "broker-fenced").unlink(missing_ok=True)
    ctl(user, "user", "start", "--no-block", "tradebot-ib-gateway.service")
    print("Incumbent positively fenced. Candidate Gateway requested with order workers gated.", flush=True)


def hold(user):
    """Stop the commissioned order workloads and keep the local broker available for reconciliation."""
    incumbent = json.loads((RUN / "broker-session").read_bytes())
    if fence(user, incumbent["id"]) != incumbent:
        raise ValueError("Incumbent broker fence changed")
    retained = {"tradebot-ib-gateway.service", "tradebot-ib-gateway-ensure.service",
                "tradebot-ib-gateway-login.service", "tradebot-ib-preflight.service"}
    (RUN / "funded").unlink(missing_ok=True)
    (RUN / "broker-owner").unlink(missing_ok=True)
    for suffixes in ((".timer", ".target", ".path"), (".service",)):
        units = [u for u in loaded(user, "user") if u.startswith("tradebot-") and u not in retained
                 and u.endswith(suffixes)]
        if units:
            ctl(user, "user", "stop", *units)
    if any(u.startswith("tradebot-") and u not in retained for u in loaded(user, "user")):
        raise ValueError("Trading workloads still active")
    print("Order workloads stopped. Gateway-only reconciliation is available.")


def commission(user, profile):
    receipt = json.loads((RUN / "broker-session").read_bytes())
    if fence(user, receipt["id"]) != receipt:
        raise ValueError("The incumbent fence changed")
    account = pwd.getpwnam(user)
    home = Path(account.pw_dir)
    project = home / "Desktop/py/tradebot"
    python = str(home / ".local/share/tradebot/venv/bin/python")
    owner = [
        "runuser",
        "-u",
        user,
        "--",
        "env",
        "XDG_RUNTIME_DIR=/run/user/" + str(account.pw_uid),
        "PYTHONPATH=" + str(project),
        "TRADEBOT_CALIBRATION_RUNTIME_DIR=" + str(home / ".local/state/tradebot/research/ledger-runtime"),
        python,
    ]
    subprocess.run(
        [*owner, str(Path(__file__).with_name("gateway_profile.py")), "compare-effective", str(profile)],
        check=True,
        cwd=project,
    )
    code = """from pathlib import Path
from tradebot.live.common.active_strategy_integrity import active_strategy_integrity_failures
if active_strategy_integrity_failures(Path.cwd()):raise SystemExit("The commissioned strategy integrity check failed")
"""
    subprocess.run([*owner, "-c", code], check=True, cwd=project)
    if not (RUN / "funded").exists():
        subprocess.run([*owner, str(Path(__file__).with_name("broker_warm.py"))], check=True, cwd=project)
    p = Path("/run/user") / str(account.pw_uid) / "tradebot-ib-preflight.json"

    def preflight():
        start = time.time()
        ctl(user, "user", "start", "tradebot-ib-preflight.service")
        if p.stat().st_mtime < start - 2:
            raise ValueError("Native broker preflight is stale")
        result = json.loads(p.read_bytes())
        v = result["verdict"]
        facts = result["facts"]
        if not (
            v["reduction_ready"]
            and facts["gateway"]["expected_account_returned"]
            and facts["broker"]["positions_fresh"]
            and facts["broker"]["open_orders_fresh"]
            and not facts["broker"]["open_orders"]
        ):
            raise ValueError("Native broker reconciliation failed")
        return result

    first = preflight()
    if any(not str(k).startswith("runtime_member_not_armed:") for k in first["verdict"]["entry_reasons"]):
        raise ValueError("Native entry authority: " + str(first["verdict"]["entry_reasons"]))
    timers = first["facts"]["runtime"]["expected_members"]
    if not timers or not all(
        re.fullmatch(r"tradebot-[a-z0-9-]+\.timer", n) and n in receipt["enabled"] for n in timers
    ):
        raise ValueError("Unrecognized commissioned membership")
    controls = [n for n in receipt["enabled"] if n.endswith("-trading.target")]
    for name in controls:
        props = subprocess.check_output(
            [
                "runuser",
                "-u",
                user,
                "--",
                "env",
                "XDG_RUNTIME_DIR=/run/user/" + str(account.pw_uid),
                "systemctl",
                "--user",
                "show",
                name,
                "-p",
                "Requires",
                "-p",
                "Wants",
                "-p",
                "BindsTo",
                "--value",
            ],
            text=True,
        )
        if props.strip():
            raise ValueError("Preflight control target has workload dependencies: " + name)
    ctl(user, "user", "start", *controls, *timers)
    final = preflight()
    if not final["verdict"]["entry_ready"]:
        raise ValueError("Native entry preflight failed")
    supervisor_path = p.with_name("tradebot-ib-gateway-ensure-state.json")
    supervisor = json.loads(supervisor_path.read_bytes())
    if not (
        0 <= time.time() - supervisor_path.stat().st_mtime < 180
        and supervisor["api_authenticated"]
        and supervisor["broker_connected"]
    ):
        raise ValueError("Broker supervisor has not confirmed upstream connectivity")
    activate = [
        n
        for n in receipt["active"]
        if n
        not in (
            "tradebot-ib-gateway-login.service",
            "tradebot-ib-preflight.service",
            "tradebot-ib-sentinel.service",
        )
    ]
    if not all(re.fullmatch(r"tradebot-[a-z0-9-]+\.(timer|service|path|target)", n) for n in activate):
        raise ValueError("Invalid incumbent unit inventory")
    atomic(RUN / "funded", json.dumps({"preflight": final["receipt_id"], "previous": receipt["id"]}).encode())
    broker_owner(user)
    try:
        ctl(user, "user", "start", "--no-block", *activate)
    except BaseException:
        (RUN / "funded").unlink(missing_ok=True)
        broker_owner(user)
        ctl(
            user,
            "user",
            "stop",
            *[
                n
                for n in activate
                if n not in ("tradebot-ib-gateway.service", "tradebot-ib-gateway-ensure.service")
            ],
            check=False,
        )
        raise
    print("Funded Tradebot enabled after native broker, settings and integrity checks.", flush=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    s = p.add_subparsers(dest="action", required=True)
    s.add_parser("open").add_argument("previous")
    s.add_parser("hold")
    s.add_parser("commission").add_argument("profile", type=Path)
    args = p.parse_args()
    user = os.getenv("SUDO_USER") or "x"
    if args.action == "open":
        start_session(user, args.previous)
    elif args.action == "hold":
        hold(user)
    else:
        commission(user, args.profile)
