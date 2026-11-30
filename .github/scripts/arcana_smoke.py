#!/usr/bin/env python3
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

WEBHOOK_URL = "https://sdfgsdfg.net/webhook/github/arcana-smoke"
RECEIPT_URL = "https://ops.sdfgsdfg.net/api/ops/artifacts/arcana-ingest.json"
RESULT_PATH = Path("arcana-smoke.json")
POLL_INTERVAL = 3
POLL_TIMEOUT = 10_200
HTTP_TIMEOUT = 120
SECRET_HEADER = "X-Arcana-Smoke-Secret"
BASE_HEADERS = {
    "Accept": "*/*",
    "User-Agent": "backend-full-suite/arcana-smoke",
}


def main() -> int:
    request_id = uuid.uuid4().hex
    trigger_arcana_smoke(request_id)
    return poll_arcana_smoke(request_id)


def trigger_arcana_smoke(request_id: str) -> None:
    secret = os.environ.get("ARCANA_SMOKE_WEBHOOK_SECRET", "").strip()
    if not secret:
        raise SystemExit("ARCANA_SMOKE_WEBHOOK_SECRET is required")
    payload = {"request_id": request_id}
    if url := workflow_url():
        payload["workflow_url"] = url
    body = json.dumps(payload).encode()
    headers = {
        **BASE_HEADERS,
        "Content-Type": "application/json",
        "X-GitHub-Event": "arcana-smoke",
        SECRET_HEADER: secret,
    }
    req = urllib.request.Request(WEBHOOK_URL, data=body, headers=headers, method="POST")
    print(f"[arcana-smoke] triggering {WEBHOOK_URL}", flush=True)
    try:
        with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as response:
            trigger_payload = json.loads(response.read().decode())
            print(json.dumps(trigger_payload, indent=2), flush=True)
            if not trigger_payload.get("ok"):
                raise SystemExit(json.dumps(trigger_payload, indent=2))
    except urllib.error.HTTPError as error:
        preview = error.read().decode("utf-8", errors="replace")[:1_200]
        if error.code in {520, 524}:
            print(f"[arcana-smoke] trigger returned HTTP {error.code}; polling request receipt.", flush=True)
            return
        raise SystemExit(f"arcana-smoke webhook failed with HTTP {error.code}: {preview}")
    except urllib.error.URLError as error:
        if isinstance(error.reason, TimeoutError):
            print("[arcana-smoke] trigger timed out; polling request receipt.", flush=True)
            return
        raise
    except TimeoutError:
        print("[arcana-smoke] trigger timed out; polling request receipt.", flush=True)


def poll_arcana_smoke(request_id: str) -> int:
    deadline = time.time() + POLL_TIMEOUT
    while time.time() < deadline:
        req = urllib.request.Request(f"{RECEIPT_URL}?request_id={request_id}", headers=BASE_HEADERS)
        try:
            with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as response:
                receipt = json.loads(response.read().decode())
        except urllib.error.HTTPError as error:
            if error.code != 404:
                print(f"[arcana-smoke] receipt HTTP {error.code}", flush=True)
            time.sleep(POLL_INTERVAL)
            continue
        except Exception as error:
            print(f"[arcana-smoke] receipt poll failed: {error}", flush=True)
            time.sleep(POLL_INTERVAL)
            continue
        if receipt.get("request_id") == request_id and receipt.get("status") in {"OK", "FAIL"}:
            write_result(receipt)
            print(json.dumps(receipt, indent=2), flush=True)
            return 0 if receipt["status"] == "OK" else 1
        time.sleep(POLL_INTERVAL)
    payload = {
        "ok": False,
        "raw_error": "Arcana smoke did not publish its terminal receipt before timeout",
        "request_id": request_id,
        "timestamp_ms": int(time.time() * 1000),
    }
    write_result(payload)
    raise SystemExit(json.dumps(payload, indent=2))


def write_result(payload: dict) -> None:
    RESULT_PATH.write_text(json.dumps(payload, indent=2), encoding="utf-8")


def workflow_url() -> str | None:
    repo = os.environ.get("GITHUB_REPOSITORY")
    run_id = os.environ.get("GITHUB_RUN_ID")
    if not repo or not run_id:
        return None
    server = os.environ.get("GITHUB_SERVER_URL") or "https://github.com"
    return f"{server}/{repo}/actions/runs/{run_id}"


if __name__ == "__main__":
    sys.exit(main())
