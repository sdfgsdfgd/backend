"""Provision the explicitly chosen broker host. Never part of a software release or roster."""

import argparse
import configparser
import getpass
import hmac
import json
import os
from pathlib import Path
import pwd
import re
import secrets
import stat
import subprocess
import sys
import tempfile
import time
from zoneinfo import ZoneInfo


STORE = Path("/etc/backend-fleet/broker-credentials")
NAMES = ("ibkr-username", "ibkr-password")
DISPLAY_ENV = "backend-fleet-broker-display.env"


def configure(user):
    """Let the stock login helper consume a private systemd credential directory on older user managers."""
    from role import atomic

    account = pwd.getpwnam(user)
    home = Path(account.pw_dir)
    script = "/usr/local/lib/backend-fleet/broker_credentials.py"
    atomic(Path(script), Path(__file__).read_bytes(), 0o644)
    unit = f"""[Unit]
Description=Deliver this broker host's TPM credentials to the stock Gateway login helper
ConditionPathExists=/run/backend-fleet/broker-session

[Service]
Type=oneshot
User={user}
WorkingDirectory={home}/Desktop/py/tradebot
Environment=XDG_RUNTIME_DIR=/run/user/{account.pw_uid}
LoadCredentialEncrypted=ibkr-username:{STORE}/current/ibkr-username.cred
LoadCredentialEncrypted=ibkr-password:{STORE}/current/ibkr-password.cred
ExecStart=/usr/bin/python3 {script} login
TimeoutStartSec=20min
"""
    atomic(Path("/etc/systemd/system/backend-fleet-gateway-login.service"), unit.encode())
    gateway = Path("/etc/systemd/user/tradebot-ib-gateway.service.d/96-fleet-display.conf")
    gateway.parent.mkdir(exist_ok=True)
    gateway.parent.chmod(0o755)
    atomic(gateway, f"""[Service]
Type=notify
NotifyAccess=all
TimeoutStartSec=60s
Environment=TMPDIR=%t
ExecStart=
ExecStart=/usr/bin/xvfb-run -a -s "-screen 0 1600x1000x24 -nolisten tcp" /usr/bin/python3 {script} session
ExecStartPost=/usr/bin/systemctl --user --no-block try-restart tradebot-ib-gateway-ensure.service
""".encode())
    ensure = Path("/etc/systemd/user/tradebot-ib-gateway-ensure.service.d/96-fleet-display.conf")
    ensure.parent.mkdir(exist_ok=True)
    ensure.parent.chmod(0o755)
    atomic(ensure, f"""[Unit]
After=tradebot-ib-gateway.service
[Service]
ExecStart=
ExecStart=/usr/bin/python3 {script} ensure
""".encode())
    override = Path("/etc/systemd/user/tradebot-ib-gateway-login.service.d/96-node-credentials.conf")
    override.parent.mkdir(exist_ok=True)
    # User managers enumerate this directory. It contains only public unit definitions.
    override.parent.chmod(0o755)
    rule = """polkit.addRule(function(action, subject) {
    if (action.id == "org.freedesktop.systemd1.manage-units" && subject.user == %s &&
        action.lookup("unit") == "backend-fleet-gateway-login.service" && action.lookup("verb") == "start") {
        return polkit.Result.YES;
    }
});
""" % json.dumps(user)
    atomic(Path("/etc/polkit-1/rules.d/49-backend-fleet-gateway-login.rules"), rule.encode())
    atomic(
        override,
        b"[Service]\nExecStart=\nExecStart=/usr/bin/systemctl --system --no-ask-password start backend-fleet-gateway-login.service\n",
    )
    subprocess.run(["systemctl", "daemon-reload"], check=True)
    subprocess.run(
        [
            "runuser",
            "-u",
            user,
            "--",
            "env",
            f"XDG_RUNTIME_DIR=/run/user/{account.pw_uid}",
            "systemctl",
            "--user",
            "daemon-reload",
        ],
        check=True,
    )


def display_environment(env, runtime):
    display, auth = env["DISPLAY"], Path(env["XAUTHORITY"])
    if not re.fullmatch(r":[0-9]+", display) or not re.fullmatch(r"xvfb-run\.[A-Za-z0-9]+/Xauthority", str(auth.relative_to(runtime))):
        raise ValueError("Expected the local Gateway display created by xvfb-run")
    for path in (auth.parent, auth):
        info = path.lstat()
        if info.st_uid != os.getuid() or info.st_mode & 0o077 or stat.S_ISLNK(info.st_mode):
            raise ValueError("Gateway display authorization must be private to the service user")
    if not auth.is_file():
        raise ValueError("Missing Gateway Xauthority")
    return {"DISPLAY": display, "XAUTHORITY": str(auth)}


def session():
    from role import atomic

    runtime = Path(os.environ["XDG_RUNTIME_DIR"])
    values = display_environment(os.environ, runtime)
    invocation = os.environ["INVOCATION_ID"]
    if not re.fullmatch(r"[a-f0-9]{32}", invocation):
        raise ValueError("Missing systemd Gateway invocation")
    values["FLEET_GATEWAY_INVOCATION"] = invocation
    atomic(runtime / DISPLAY_ENV, "".join(f"{k}={v}\n" for k, v in values.items()).encode(), 0o600)
    settings = configparser.ConfigParser(interpolation=None, strict=False)
    settings.read(Path.home() / "Jts/jts.ini")
    zone = ZoneInfo(settings["Logon"]["TimeZone"])
    env = {**os.environ, "TZ": zone.key}
    env.pop("WAYLAND_DISPLAY", None)
    launcher = "/usr/local/lib/backend-fleet/browser-session"
    # The stock post-start check reads the native launcher's receipt for this exact invocation.
    subprocess.Popen([sys.executable, __file__, "ready"])
    os.execve(launcher, [launcher, str(Path.home() / ".local/bin/tradebot-ib-gateway-launch")], env)


def ready():
    receipt = Path(os.environ["XDG_RUNTIME_DIR"]) / "tradebot-ib-gateway-launch-policy.json"
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        try:
            if json.loads(receipt.read_bytes()).get("invocation_id") == os.environ["INVOCATION_ID"]:
                subprocess.run(["systemd-notify", "--ready"], check=True)
                return
        except FileNotFoundError:
            pass
        time.sleep(0.1)
    raise SystemExit("The stock Gateway launcher did not publish its startup receipt")


def run_helper(action):
    if action == "login" and not os.getenv("CREDENTIALS_DIRECTORY"):
        raise SystemExit("Private service credential directory is required")
    env = os.environ.copy()
    runtime = Path(env["XDG_RUNTIME_DIR"])
    env.setdefault("DBUS_SESSION_BUS_ADDRESS", f"unix:path={runtime}/bus")
    invocation = subprocess.check_output(["systemctl", "--user", "show", "tradebot-ib-gateway.service",
                                          "-p", "InvocationID", "--value"], text=True, env=env).strip()
    values = dict(line.split("=", 1) for line in (runtime / DISPLAY_ENV).read_text().splitlines())
    if not invocation or values["FLEET_GATEWAY_INVOCATION"] != invocation:
        raise ValueError("Gateway display belongs to a different invocation")
    env.update(display_environment(values, runtime))
    env.pop("WAYLAND_DISPLAY", None)
    env["TRADEBOT_IB_LOGIN_RECEIPT"] = env["XDG_RUNTIME_DIR"] + "/tradebot-ib-gateway-login.json"
    helper = str(Path.home() / ".local/bin" / ("tradebot-ib-gateway-" + action))
    os.execve(helper, [helper, *(["--serve"] if action == "ensure" else [])], env)


def stored(name, path, expected=None):
    result = subprocess.run(
        ["systemd-creds", "decrypt", "--name=" + name, str(path), "-"],
        stdout=subprocess.PIPE if expected is not None else subprocess.DEVNULL,
        check=True,
    )
    if expected is not None and not hmac.compare_digest(result.stdout, expected):
        raise RuntimeError("Credential did not round-trip on this host")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("action", choices=["prompt", "check", "configure", "login", "ensure", "session", "ready"])
    p.add_argument("--user", default=os.environ.get("SUDO_USER") or "x")
    args = p.parse_args()
    if args.action in ("login", "ensure"):
        return run_helper(args.action)
    if args.action == "session":
        return session()
    if args.action == "ready":
        return ready()
    if os.geteuid() != 0:
        raise SystemExit("Run on the designated broker host with sudo")
    os.umask(0o077)
    if args.action == "configure":
        return configure(args.user)
    if args.action == "check":
        for name in NAMES:
            stored(name, STORE / "current" / (name + ".cred"))
        print("Both node-bound broker credentials decrypt successfully on this host.")
        return
    if not sys.stdin.isatty():
        raise SystemExit("Use an interactive terminal. Credentials are never accepted as arguments.")
    STORE.mkdir(mode=0o700, parents=True, exist_ok=True)
    tpm = (
        subprocess.run(
            ["systemd-creds", "has-tpm2"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
        ).returncode
        == 0
    )
    key = "host+tpm2" if tpm else "host"
    print("Broker sign-in setup on this node. Both entries are hidden. Storage protection:", key, flush=True)
    with tempfile.TemporaryDirectory(dir=STORE) as scratch:
        directory = Path(scratch) / "pair"
        directory.mkdir(mode=0o700)
        for name, label in zip(NAMES, ("IBKR username", "IBKR password")):
            value = getpass.getpass(label + " (hidden): ").encode()
            if not value:
                raise SystemExit("Empty input. Existing credentials were not changed.")
            path = directory / (name + ".cred")
            subprocess.run(
                ["systemd-creds", "encrypt", "--with-key=" + key, "--name=" + name, "-", str(path)],
                input=value,
                check=True,
            )
            path.chmod(0o600)
            stored(name, path, value)
            del value
        generation = STORE / ("pair-" + secrets.token_hex(8))
        directory.rename(generation)
        link = Path(scratch) / "current"
        link.symlink_to(generation.name)
        os.replace(link, STORE / "current")
    print("Saved and verified on this machine. You may close this window.", flush=True)


if __name__ == "__main__":
    main()
