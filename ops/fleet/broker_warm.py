"""Prepare the commissioned HF calculation cache through this host's read-only Gateway."""

import asyncio
from dataclasses import replace
from datetime import datetime, timedelta, timezone
import hashlib
from pathlib import Path
import subprocess

from tradebot.client import IBKRClient
from tradebot.config import auxiliary_client_config, load_config
from tradebot.live.common.active_strategy_integrity import ACTIVE_STRATEGY_INTEGRITY_POINTER
from tradebot.live.common.integrity_manifest import integrity_read_scope
from tradebot.live.tqqq.hf.source import (
    TQQQ_HF_LIVE_CACHE_DIR, TQQQ_HF_WARMUP_DAYS, TqqqHfSourceState, tqqq_hf_contract, tqqq_hf_source_bars,
)
from tradebot.live.tqqq.ownership import _load_context


async def warm():
    runtime = Path("/run/backend-fleet")
    active = subprocess.check_output(["systemctl", "--user", "show", "tradebot-tqqq-hf.service",
                                      "--property=ActiveState", "--value"], text=True).strip()
    if (runtime / "funded").exists() or not (runtime / "broker-session").is_file() or active not in {"inactive", "failed"}:
        raise ValueError("Prepare the HF cache during gateway-only reconciliation")
    root = Path.cwd()
    receipt = root / ACTIVE_STRATEGY_INTEGRITY_POINTER
    identity = hashlib.sha256(receipt.read_bytes()).hexdigest()
    context = _load_context(root, root / "db/calibration/live_capital_plan.json")
    selection = context["members"]["hf"]["selection"]
    observed = datetime.now(timezone.utc)
    start = datetime.fromisoformat(selection.get("source_started_at_utc") or selection["selected_at_utc"])
    start -= timedelta(days=TQQQ_HF_WARMUP_DAYS)
    client = IBKRClient(replace(auxiliary_client_config(load_config(), 6597), readonly=True, account_bootstrap=False))
    await client.connect()
    try:
        rows = await tqqq_hf_source_bars(client, contract=tqqq_hf_contract(selection), observed_at=observed,
                                        replay_start=start, cache_dir=root / TQQQ_HF_LIVE_CACHE_DIR)
    finally:
        await client.disconnect()
    if not rows:
        raise ValueError("The local Gateway returned no canonical HF input")
    with integrity_read_scope():
        state = TqqqHfSourceState(root, selection, require_current_runtime=True)
        try:
            if state.identity[-1] != identity:
                raise ValueError("The calculation cache belongs to a different receipt")
            result = state.advance(rows, observed)
            if not result.get("source_usable") or hashlib.sha256(receipt.read_bytes()).hexdigest() != identity:
                raise ValueError("The selected source or receipt changed during preparation")
            state.checkpoint(force=True)
        finally:
            state.close()
    print("Native HF cache prepared", len(rows), "bars through", rows[-1].ts, flush=True)


if __name__ == "__main__":
    asyncio.run(warm())
