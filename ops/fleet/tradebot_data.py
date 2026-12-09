"""Seed current champion selections and market stores under the existing execution hold."""

import argparse
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import time
import fcntl


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def selected(root):
    active = root / "db/calibration/active_strategy_integrity.json"
    receipt = json.loads(active.read_text())
    bindings = [receipt["capital_plan"], *receipt["champions"].values()]
    for binding in bindings:
        path = root / binding["path"]
        if not path.is_relative_to(root / "db/calibration") or sha(path) != binding["sha256"]:
            raise ValueError("Commissioned selection mismatch: " + str(path))
    return receipt, bindings


def stopped():
    result = subprocess.check_output(
        [
            "systemctl",
            "--user",
            "list-units",
            "--state=active,activating,deactivating",
            "--no-legend",
            "--plain",
            "--no-pager",
            "tradebot-*.service",
        ],
        text=True,
    )
    writers = [
        line.split()[0]
        for line in result.splitlines()
        if line.strip() and line.split()[0] not in {"tradebot-ib-gateway.service", "tradebot-ib-gateway-login.service"}
    ]
    if writers:
        raise SystemExit("Active Tradebot state writers: " + ", ".join(writers))


def capture(root, out):
    stopped()
    if (out / "market.json").exists():
        raise SystemExit("Use a new checkpoint directory")
    receipt, bindings = selected(root)
    manifest = json.loads(
        (root / "backtests/core/evidence/documented-return-inputs/manifest.json").read_text()
    )
    files = {root / p for p in manifest["files"] if (root / p).is_file()}
    # Current engine authority is small immutable JSON, distinct from multi-GB research/decision journals.
    files.update((root / "db/calibration").rglob("*.json"))
    files.update(
        f for f in (root / "db/calibration/active_strategy_integrities/objects").glob("*") if f.is_file()
    )
    for name in [
        "tqqq_continuous_impulse_income",
        "tqqq_hf_edgx",
        "mcl",
        "gold",
        "strategy_returns",
        "return_inputs",
    ]:
        files.update(f for f in (root / "db" / name).rglob("*") if f.is_file())
    for name in ["state.json", "latest.json", "mcl_entry_features.pickle", "history"]:
        f = root / "db/news" / name
        if f.is_file():
            files.add(f)
        elif f.is_dir():
            files.update(v for v in f.rglob("*") if v.is_file())
    # Preserve the rows/files referenced by the materialized chart owner, not transient locks or WAL sidecars.
    records = {}
    for src in sorted(files):
        if src.is_symlink() or src.name.endswith(("-wal", "-shm", ".lock", ".tmp")):
            continue
        rel = str(src.relative_to(root))
        dst = out / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        with src.open("rb") as stream:
            header = stream.read(16)
        if header == b"SQLite format 3\0":
            with sqlite3.connect(f"file:{src}?mode=ro", uri=True) as reader, sqlite3.connect(dst) as writer:
                reader.backup(writer)
                if writer.execute("PRAGMA quick_check").fetchone() != ("ok",):
                    raise ValueError(rel + " integrity check failed")
        else:
            before = src.stat()
            shutil.copyfile(src, dst)
            after = src.stat()
            if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
                raise RuntimeError("Source changed: " + rel)
        records[rel] = sha(dst)
    control = {
        "captured_at": time.time(),
        "receipt": receipt["receipt_id"],
        "selections": {k: v["selection_id"] for k, v in receipt["champions"].items()},
        "files": records,
    }
    (out / "market.json").write_text(json.dumps(control, sort_keys=True))
    print(
        "Sealed",
        len(records),
        "market/authority files for",
        len(control["selections"]),
        "deployed champions",
        flush=True,
    )


def objects(root, out):
    receipt, _ = selected(root)
    out.mkdir(parents=True, exist_ok=True, mode=0o700)
    records = {}
    for entry in receipt["coverage"]["files"].values():
        if not entry.get("snapshot"):
            continue
        digest = entry["sha256"]
        rel = "db/calibration/active_strategy_integrities/objects/" + digest
        src = root / rel
        dest = out / rel
        if sha(src) != digest:
            raise ValueError("Source integrity object is invalid: " + digest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        if not dest.exists():
            shutil.copyfile(src, dest)
        records[rel] = digest
    (out / "market.json").write_text(
        json.dumps({"receipt": receipt["receipt_id"], "files": records}, sort_keys=True)
    )
    print("Verified", len(records), "immutable approved source objects", flush=True)


def journal_checkpoint(root, out, warm, runtime_only=False):
    if not warm:
        stopped()
    state = Path.home() / ".local/state/tradebot"
    if (out / "journals.json").exists():
        raise SystemExit("Use a new journal checkpoint directory")
    files = set()
    if not runtime_only:
        files.update(("repo", f) for f in (root / "db/calibration").glob("*.jsonl") if f.is_file())
        for name in (
            "broker-executions",
            "schedules",
            "es-0dte-credit-v2",
            "tqqq-continuous-income-observer-recommissions-v2",
            "tqqq-continuous-income-minute-recoveries-v2",
        ):
            files.update(("state", f) for f in (state / name).rglob("*") if f.is_file() and not f.is_symlink())
        files.update(("state", f) for f in (state / "live").glob("*.json") if f.is_file())
    # Inputs referenced by the stock MCL, Gold, ES and Continuous services.
    for pattern in (
        "tqqq_continuous_income_minutes*.jsonl",
        "tqqq_continuous_income_observer.pickle",
        "research/mcl_*",
        "research/gold_onset.jsonl",
        "research/gold-source-cache",
        "research/tqqq_hf_seconds_twin*",
        "es-0dte-hybrid-forward-v1",
    ):
        for path in state.glob(pattern):
            files.update(
                ("state", f)
                for f in ([path] if path.is_file() else path.rglob("*"))
                if f.is_file() and not f.is_symlink()
            )
    news = Path.home() / ".codex"
    files.update(("news", f) for f in (news / "trade-events.jsonl", news / "trade-research.md") if f.is_file())
    roots = {"repo": root, "state": state, "news": news}
    records = {}
    for owner, src in sorted(files):
        if src.name.endswith(("-wal", "-shm", ".lock")):
            continue
        rel = owner + "/" + str(src.relative_to(roots[owner]))
        dst = out / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        with src.open("rb") as reader:
            before = os.fstat(reader.fileno())
            header = reader.read(16)
            reader.seek(0)
            if header == b"SQLite format 3\0":
                with sqlite3.connect(f"file:{src}?mode=ro", uri=True) as r, sqlite3.connect(dst) as w:
                    r.backup(w, pages=512)
                    if w.execute("PRAGMA quick_check").fetchone() != ("ok",):
                        raise ValueError("Invalid journal " + rel)
            else:
                remaining = before.st_size
                with dst.open("wb") as w:
                    while remaining:
                        chunk = reader.read(min(remaining, 4 * 1024 * 1024))
                        if not chunk:
                            raise ValueError("Journal truncated while staging: " + rel)
                        w.write(chunk)
                        remaining -= len(chunk)
            if not warm and src.stat().st_mtime_ns != before.st_mtime_ns:
                raise ValueError("Writer changed quiesced journal: " + rel)
        records[rel] = sha(dst)
    (out / "journals.json").write_text(
        json.dumps({"warm": warm, "captured_at": time.time(), "files": records}, sort_keys=True)
    )
    print("Sealed", len(records), "canonical journal/state files, warm copy:", warm, flush=True)


def apply_journals(root, src):
    stopped()
    state = Path.home() / ".local/state/tradebot"
    meta = json.loads((src / "journals.json").read_text())
    plan = []
    for key, digest in meta["files"].items():
        owner, rel = key.split("/", 1)
        if owner == "news" and rel not in ("trade-events.jsonl", "trade-research.md"):
            raise ValueError("Unexpected News input")
        roots = {"repo": root, "state": state, "news": Path.home() / ".codex"}
        if owner not in roots or Path(rel).is_absolute() or ".." in Path(rel).parts:
            raise ValueError("Invalid journal path")
        f = src / key
        dest = roots[owner] / rel
        if sha(f) != digest:
            raise ValueError("Invalid journal digest: " + key)
        if dest.is_file() and sha(dest) == digest:
            continue
        plan.append((f, dest, digest))
    for f, dest, digest in plan:
        install_state(f, dest, digest)
    print("Verified", len(meta["files"]), "canonical journal/state files; warm:", meta["warm"], flush=True)


def apply(root, source, bindings_only=False):
    stopped()
    manifest = json.loads((source / "market.json").read_text())
    files = {
        rel: digest
        for rel, digest in manifest["files"].items()
        if not bindings_only or rel.startswith("db/calibration/")
    }
    plan = []
    for rel, expected in files.items():
        dst = root / rel
        src = source / rel
        if Path(rel).is_absolute() or ".." in Path(rel).parts or not rel.startswith("db/"):
            raise ValueError("Invalid market path")
        if sha(src) != expected:
            raise ValueError("Market checkpoint mismatch: " + rel)
        if dst.exists() and sha(dst) == expected:
            continue
        plan.append((src, dst, expected))
    for src, dst, expected in plan:
        install_state(src, dst, expected)
    receipt, _ = selected(root)
    if receipt["receipt_id"] != manifest["receipt"]:
        raise ValueError("Installed selection identity differs")
    for rel, expected in files.items():
        if sha(root / rel) != expected:
            raise ValueError("Installed market input differs: " + rel)
    print(
        "Verified",
        len(files),
        "installed files and",
        len(receipt["champions"]),
        "source selection bindings",
        flush=True,
    )


def install_state(src, dest, expected):
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and dest.suffix == ".jsonl" and src.stat().st_size > dest.stat().st_size:
        length = dest.stat().st_size
        with src.open("rb") as source, dest.open("r+b") as target:
            prefix = hashlib.sha256()
            while source.tell() < length:
                prefix.update(source.read(min(4 * 1024 * 1024, length - source.tell())))
            if prefix.hexdigest() == hashlib.file_digest(target, "sha256").hexdigest():
                target.seek(0, 2)
                try:
                    shutil.copyfileobj(source, target, 4 * 1024 * 1024)
                    target.flush()
                    os.fsync(target.fileno())
                    if sha(dest) != expected:
                        raise ValueError("Journal append verification failed")
                except BaseException:
                    target.truncate(length)
                    raise
                return
    with src.open("rb") as source:
        sqlite = source.read(16) == b"SQLite format 3\0"
    if sqlite and dest.exists():
        # Carry any previously committed WAL pages into the old database before replacement.
        with closing(sqlite3.connect(dest, timeout=2)) as db:
            if db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()[0]:
                raise ValueError("SQLite destination still has an active reader or writer: " + str(dest))
        if any(Path(str(dest) + s).exists() for s in ("-wal", "-shm")):
            raise ValueError("SQLite destination is in use: " + str(dest))
    import tempfile

    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as handle:
        temp = Path(handle.name)
    try:
        shutil.copyfile(src, temp)
        if sha(temp) != expected:
            raise ValueError("Installed state checksum mismatch: " + str(dest))
        os.replace(temp, dest)
    finally:
        temp.unlink(missing_ok=True)


def seed(root, directory):
    """Enroll once. Preserve the host's commissioned authority and subsequent live history."""
    from role import atomic

    state = Path.home() / ".local/share/backend-fleet"
    with (state / "tradebot-state.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        file = state / "tradebot-seed.json"
        installed = json.loads(file.read_bytes()) if file.is_file() else {}
        kind = "market" if (directory / "market.json").is_file() else "journals"
        manifest = directory / (kind + ".json")
        key = kind + "/" + directory.name
        digest = sha(manifest)
        if key in installed:
            if digest != installed[key]:
                raise ValueError("A sealed seed generation changed")
            selected(root)
            return
        if any((Path("/run/backend-fleet") / name).exists() for name in ("funded", "broker-session")):
            raise ValueError("A new market or journal seed cannot replace a commissioned broker session")
        if Path("/run/backend-fleet/primary").exists():
            raise SystemExit("Seed operational state only on a standby")
        if kind == "market":
            current = root / "db/calibration/active_strategy_integrity.json"
            if (
                current.exists()
                and selected(root)[0]["receipt_id"] != json.loads(manifest.read_bytes())["receipt"]
            ):
                raise SystemExit("An existing commissioned portfolio requires a supervised handover")
            apply(root, directory)
        else:
            selected(root)
            apply_journals(root, directory)
        installed[key] = digest
        atomic(file, json.dumps(installed, sort_keys=True).encode(), 0o600)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument(
        "action",
        choices=[
            "capture",
            "apply",
            "seed",
            "bindings",
            "objects",
            "warm-journals",
            "warm-runtime",
            "final-journals",
            "apply-journals",
        ],
    )
    p.add_argument("directory", type=Path)
    p.add_argument("--repo", type=Path, default=Path.home() / "Desktop/py/tradebot")
    args = p.parse_args()
    os.umask(0o077)
    if args.action in ("warm-journals", "warm-runtime", "final-journals"):
        journal_checkpoint(
            args.repo.resolve(),
            args.directory.resolve(),
            args.action != "final-journals",
            args.action == "warm-runtime",
        )
    elif args.action == "seed":
        seed(args.repo.resolve(), args.directory.resolve())
    elif args.action == "apply-journals":
        apply_journals(args.repo.resolve(), args.directory.resolve())
    elif args.action == "objects":
        objects(args.repo.resolve(), args.directory.resolve())
    elif args.action == "capture":
        capture(args.repo.resolve(), args.directory.resolve())
    else:
        apply(args.repo.resolve(), args.directory.resolve(), args.action == "bindings")
