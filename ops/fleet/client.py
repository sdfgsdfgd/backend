"""Operator routes. Enrollment supplies SSH aliases, the fleet supplies ownership."""

import json
import os
from pathlib import Path
import re
import shlex
import sys
import urllib.request
from uuid import UUID

PROFILE = Path.home() / ".config/backend-fleet/client.json"


def main(action, *command):
    profile = json.loads(PROFILE.read_text())
    routes = {str(UUID(key)): node["ssh"] for key, node in profile["nodes"].items()}
    for node, host in list(routes.items()):
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.@:-]*", host):
            print(f"Invalid SSH alias for {node}", file=sys.stderr)
            del routes[node]

    # Replication is independent of the lease. One offline destination must not hide its peers.
    if action == "peers":
        for node, host in routes.items():
            print(node, host)
        return

    if action != "primary":
        raise SystemExit("Usage: client.py peers | primary [command ...]")
    url = profile["registry"].rstrip("/") + "/primary"
    if not url.startswith("https://"):
        raise SystemExit("Fleet registry requires HTTPS")
    request = urllib.request.Request(url, headers={"Cache-Control": "no-store", "User-Agent": "backend-fleet/1.0"})
    with urllib.request.urlopen(request, timeout=4) as response:
        lease = json.load(response)
    node = lease.get("id")
    if node not in routes or lease["remaining_ms"] <= 0:
        raise SystemExit("No elected primary with an enrolled SSH route")
    if not command:
        print(routes[node])
        return
    # Recheck the target after connecting. A stale alias or a handover must fail closed.
    guard = f'[ "$(cat /run/backend-fleet/node-id)" = {node} ] && [ -f /run/backend-fleet/primary ]'
    os.execlp("ssh", "ssh", "-T", "-oBatchMode=yes", "-oConnectTimeout=6",
              "-oServerAliveInterval=5", "-oServerAliveCountMax=2", routes[node],
              f"{guard} && exec {shlex.join(command)}")


if __name__ == "__main__":
    main(*sys.argv[1:])
