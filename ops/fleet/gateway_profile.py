"""Move only the vendor's saved Gateway preferences between explicitly selected broker hosts."""

import argparse
import configparser
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import logging


def digest(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()


def settings_root(ini):
    cfg = configparser.ConfigParser(interpolation=None, strict=False)
    cfg.read(ini)
    users = [
        s[2:] for s in cfg.sections() if s.startswith("u:") and re.fullmatch("[a-zA-Z0-9_-]{16,96}", s[2:])
    ]
    if len(users) != 1:
        raise ValueError("Resolve the active Gateway settings profile on this host")
    return users[0]


def publish(src, dst):
    if dst.is_file() and digest(dst) == digest(src):
        return
    dst.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=dst.parent, delete=False) as f:
        tmp = Path(f.name)
    try:
        shutil.copyfile(src, tmp)
        if digest(tmp) != digest(src):
            raise ValueError("Gateway settings changed during transfer")
        os.replace(tmp, dst)
    finally:
        tmp.unlink(missing_ok=True)


def effective():
    """Read every configuration field exposed by the installed vendor SDK."""
    from google.protobuf.json_format import MessageToDict
    from ibapi.client import EClient
    from ibapi.wrapper import EWrapper
    from ibapi.protobuf.ConfigRequest_pb2 import ConfigRequest

    logging.getLogger("ibapi").setLevel(logging.CRITICAL)

    class Reader(EWrapper, EClient):
        def __init__(self):
            EWrapper.__init__(self)
            EClient.__init__(self, self)
            self.ready = threading.Event()
            self.done = threading.Event()
            self.config = None
            self.errors = []

        def nextValidId(self, value):
            self.ready.set()

        nextValidIdProtoBuf = nextValidId

        def configResponseProtoBuf(self, response):
            if response.reqId == 3944:
                self.config = MessageToDict(response, preserving_proto_field_name=True)
                self.done.set()

        def error(self, identity, observed, code, message, *args):
            if code not in (2104, 2106, 2107, 2158):
                self.errors.append(code)

        def errorProtoBuf(self, message):
            self.error(message.id, None, message.errorCode, "")

    client = Reader()
    client.connect("127.0.0.1", 4001, 6398)
    loop = threading.Thread(target=client.run, daemon=True)
    loop.start()
    try:
        if not client.ready.wait(8):
            raise ValueError("Gateway configuration handshake timed out")
        client.reqConfigProtoBuf(ConfigRequest(reqId=3944))
        if not client.done.wait(8) or client.config is None:
            raise ValueError(f"Gateway configuration unavailable: {client.errors}")
        client.config.pop("reqId", None)
        if set(client.config) != {"lockAndExit", "messages", "api", "orders"}:
            raise ValueError("Incomplete Gateway settings")
        return client.config
    finally:
        client.disconnect()
        loop.join(2)


def flatten(data, path=""):
    if isinstance(data, dict):
        return {k: v for name, val in data.items() for k, v in flatten(val, path + "/" + name).items()}
    if isinstance(data, list):
        return {k: v for i, val in enumerate(data) for k, v in flatten(val, path + "/" + str(i)).items()}
    return {path: data}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "action", choices=("capture", "install", "verify", "record-effective", "compare-effective")
    )
    parser.add_argument("bundle", type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    base = Path.home() / "Jts"
    bundle = args.bundle
    if args.action in ("record-effective", "compare-effective"):
        file = bundle / "expected-effective.json"
        actual = effective()
        if args.action == "record-effective":
            bundle.mkdir(mode=0o700, parents=True, exist_ok=True)
            from role import atomic

            atomic(file, json.dumps(actual, sort_keys=True).encode(), 0o600)
        else:
            expected = flatten(json.loads(file.read_bytes()))
            current = flatten(actual)
            mismatches = sorted(
                k for k in expected.keys() | current.keys() if expected.get(k) != current.get(k)
            )
            if mismatches:
                raise ValueError("Effective vendor settings differ: " + ", ".join(mismatches))
        print(len(flatten(actual)), "effective vendor settings verified in", len(actual), "sections.")
        return
    live_ini = base / "jts.ini"
    owner = settings_root(live_ini)
    files = {
        "jts.ini": live_ini,
        "ibg.xml": base / owner / "ibg.xml",
        "ibgateway.vmoptions": Path.home() / ".local/share/tradebot/ibgateway/ibgateway.vmoptions",
    }
    if args.action == "capture":
        bundle.mkdir(mode=0o700, parents=True, exist_ok=True)
        if not files["ibg.xml"].read_bytes().startswith(b"IBGZENC"):
            raise ValueError("Missing vendor-encrypted preferences")
        for name, path in files.items():
            publish(path, bundle / name)
        info = {"settings_profile": owner, "files": {name: digest(bundle / name) for name in files}}
        (bundle / "profile.json").write_text(json.dumps(info, sort_keys=True))
        print("Captured Gateway's saved preferences, startup configuration and JVM options.")
        return
    meta = json.loads((bundle / "profile.json").read_bytes())
    if (
        set(meta["files"]) != set(files)
        or meta["settings_profile"] != owner
        or settings_root(bundle / "jts.ini") != owner
    ):
        raise ValueError("Existing vendor account profile does not match")
    for name, h in meta["files"].items():
        if digest(bundle / name) != h:
            raise ValueError("Gateway settings bundle mismatch")
    if args.action == "install":
        if (
            subprocess.run(
                ["systemctl", "--user", "is-active", "--quiet", "tradebot-ib-gateway.service"]
            ).returncode
            == 0
            or subprocess.check_output(["ss", "-Hlnt", "sport = :4001"]).strip()
        ):
            raise SystemExit("Gateway must be offline to install its persisted preferences")
        for name, dst in files.items():
            if dst.exists() and digest(dst) != meta["files"][name]:
                publish(dst, bundle / ("before-" + digest(dst)[:12] + "-" + name))
            publish(bundle / name, dst)
    for name, dst in files.items():
        if digest(dst) != meta["files"][name]:
            raise ValueError("Installed file differs: " + name)
    print("All three vendor settings files match the incumbent byte for byte.")


if __name__ == "__main__":
    main()
