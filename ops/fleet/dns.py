"""One-time migration of the incumbent's proxied web records to the fleet tunnel."""

import argparse
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import urllib.parse
import urllib.request

from services import STATE, atomic

GUARD = Path("/etc/backend-fleet-tunnel-records")
RECEIPT = STATE / "dns-before-tunnel.json"


def guarded(path, needle, variable):
    source = path.read_text()
    if str(GUARD) in source:
        return
    line = next((line for line in source.splitlines() if line.strip() == needle), None)
    if not line:
        raise ValueError(f"Unrecognized DNS owner in {path}")
    marker = f'    if [[ -r {GUARD} ]] && grep -Fxq -- "${variable}" {GUARD}; then continue; fi'
    candidate = source.replace(line + "\n", line + "\n" + marker + "\n", 1)
    subprocess.run(["bash", "-n"], input=candidate.encode(), check=True)
    st = path.stat()
    atomic(STATE / (path.name + ".before-fleet"), source.encode(), 0o600)
    atomic(path, candidate.encode(), st.st_mode & 0o777)
    os.chown(path, st.st_uid, st.st_gid)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("action", choices=["inspect", "switch", "rollback"])
    p.add_argument("--legacy", type=Path, required=True)
    p.add_argument("--credential", type=Path, required=True, help="Credential JSON for this tunnel")
    args = p.parse_args()
    source = args.legacy.read_text()
    token = shlex.split(re.search(r"(?m)^API_TOKEN=(.+)$", source)[1], comments=True)[0]
    tunnel = json.loads(args.credential.read_text())["TunnelID"] + ".cfargotunnel.com"

    def api(path, payload=None):
        req = urllib.request.Request(
            "https://api.cloudflare.com/client/v4/" + path,
            None if payload is None else json.dumps(payload).encode(),
            method="GET" if payload is None else "PUT",
            headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
        )
        with urllib.request.urlopen(req, timeout=15) as response:
            result = json.load(response)
            if not result["success"]:
                raise RuntimeError("DNS request failed")
            return result["result"]

    def record(zone, name):
        rows = api(f"zones/{zone}/dns_records?" + urllib.parse.urlencode({"name": name}))
        selected = [r for r in rows if r["name"] == name and r["type"] in ("A", "AAAA", "CNAME")]
        if len(selected) != 1 or not selected[0]["proxied"]:
            raise ValueError("Ambiguous web record: " + name)
        return selected[0]

    def value(r):
        return {k: r[k] for k in ("name", "type", "content", "ttl", "proxied", "comment", "tags") if k in r}

    entries = re.findall(r'"([a-f0-9]{32})\|([\w.-]+)\|true"', source)
    if not entries:
        raise SystemExit("No proxied legacy records found")
    current = [{"zone": z, "id": r["id"], "record": value(r)} for z, n in entries for r in [record(z, n)]]
    for row in current:
        print(
            row["record"]["name"],
            row["record"]["type"],
            "tunnel" if row["record"]["content"] == tunnel else "origin",
        )
    if args.action == "inspect":
        return
    if args.action == "switch":
        if not RECEIPT.exists():
            if any(r["record"]["type"] != "A" for r in current):
                raise SystemExit("Existing web DNS is not the reviewed A-record setup")
            atomic(RECEIPT, json.dumps(current).encode(), 0o600)
        guarded(args.legacy, "IFS='|' read -r ZONE_ID RECORD_NAME PROXIED <<< \"$entry\"", "RECORD_NAME")
        collector = Path("/usr/local/bin/node_reachability.sh")
        if collector.exists():
            guarded(collector, 'for record in "${DDNS_RECORDS[@]}"; do', "record")
        atomic(GUARD, ("\n".join(n for _, n in entries) + "\n").encode())
        # A pre-existing process may have loaded the old shell script already.
        subprocess.run(["systemctl", "stop", "cloudflare-ddns.service"], check=True)
    if not RECEIPT.exists():
        raise SystemExit("No fleet DNS migration receipt")
    old = json.loads(RECEIPT.read_text())
    if {(v["zone"], v["id"]) for v in old} != {(v["zone"], v["id"]) for v in current}:
        raise RuntimeError("DNS membership changed since the recorded migration")
    for before in old:
        prior = before["record"]
        desired = prior if args.action == "rollback" else {**prior, "type": "CNAME", "content": tunnel}
        live = record(before["zone"], prior["name"])
        if (live["type"], live["content"]) not in [(prior["type"], prior["content"]), ("CNAME", tunnel)]:
            raise RuntimeError("External DNS change found for " + prior["name"])
        if (live["type"], live["content"]) != (desired["type"], desired["content"]):
            api(f"zones/{before['zone']}/dns_records/{before['id']}", desired)
        final = record(before["zone"], prior["name"])
        if (final["type"], final["content"], final["proxied"]) != (desired["type"], desired["content"], True):
            raise RuntimeError("DNS verification failed for " + prior["name"])
    if args.action == "rollback":
        GUARD.unlink(missing_ok=True)
    subprocess.run(["systemctl", "start", "--no-block", "cloudflare-ddns.service"], check=True)
    print("Verified", len(old), "web records. Device-only records remain with the physical host.")


if __name__ == "__main__":
    main()
