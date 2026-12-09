"""Install the roster on a proxied hostname. Run on the operator's machine."""

import argparse
import json
import os
from pathlib import Path
import secrets
import urllib.error
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--zone", required=True, help="zone ID of the existing proxied host")
    parser.add_argument("--host", required=True)
    parser.add_argument("--name", default="backend-fleet-registry")
    parser.add_argument("--admin-file", type=Path, required=True)
    args = parser.parse_args()
    token = os.environ["CLOUDFLARE_API_TOKEN"]

    def api(path, method="GET", data=None, content_type="application/json", allow_missing=False):
        body = json.dumps(data).encode() if data is not None and not isinstance(data, bytes) else data
        req = urllib.request.Request(
            "https://api.cloudflare.com/client/v4/" + path,
            body,
            method=method,
            headers={"Authorization": "Bearer " + token, "Content-Type": content_type},
        )
        try:
            with urllib.request.urlopen(req, timeout=45) as response:
                return json.load(response)["result"]
        except urllib.error.HTTPError as error:
            if allow_missing and error.code == 404:
                return None
            errors = json.load(error).get("errors", [])
            reason = "; ".join(f"{e.get('code')}: {e.get('message', '')}" for e in errors)
            raise SystemExit(
                f"Cloudflare {method} {path.split('/')[-1]} returned HTTP {error.code}: {reason}"
            ) from None

    account = api("zones/" + args.zone)["account"]["id"]
    path = f"accounts/{account}/workers/scripts/{args.name}"
    scripts = api(f"accounts/{account}/workers/scripts")
    old = next((s for s in scripts if s["id"] == args.name), None)
    if old and "backend-fleet" not in (old.get("tags") or []):
        raise SystemExit("A worker with this name already exists outside this installation")
    args.admin_file.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if not args.admin_file.exists():
        if old:
            raise SystemExit("Use the existing private fleet operator credential file")
        with os.fdopen(os.open(args.admin_file, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as f:
            f.write(secrets.token_hex(32))
    admin = args.admin_file.read_text().strip()
    bindings = [
        {"type": "durable_object_namespace", "name": "FLEET", "class_name": "Fleet"},
        {"type": "secret_text", "name": "FLEET_ADMIN", "text": admin},
    ]
    metadata = {
        "main_module": "worker.mjs",
        "compatibility_date": "2026-01-01",
        "bindings": bindings,
        "tags": ["backend-fleet"],
    }
    if old is None:
        metadata["migrations"] = {"new_tag": "v1", "new_sqlite_classes": ["Fleet"]}
    boundary = uuid.uuid4().hex
    body = bytearray()
    for name, kind, data in [
        ("metadata", "application/json", json.dumps(metadata).encode()),
        ("worker.mjs", "application/javascript+module", Path(__file__).with_name("worker.mjs").read_bytes()),
    ]:
        body.extend(f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"'.encode())
        if name != "metadata":
            body.extend(f'; filename="{name}"'.encode())
        body.extend(f"\r\nContent-Type: {kind}\r\n\r\n".encode() + data + b"\r\n")
    body.extend(f"--{boundary}--\r\n".encode())
    endpoint = f"zones/{args.zone}/workers/routes"
    pattern = args.host + "/__fleet/*"
    routes = api(endpoint)
    found = next((r for r in routes if r["pattern"] == pattern), None)
    if found and found.get("script") != args.name:
        raise SystemExit("Fleet route is assigned to a different Worker")
    api(path, "PUT", bytes(body), "multipart/form-data; boundary=" + boundary)
    if not found:
        api(endpoint, "POST", {"pattern": pattern, "script": args.name})
    print("Fleet registry deployed at https://" + args.host + "/__fleet/")


if __name__ == "__main__":
    main()
