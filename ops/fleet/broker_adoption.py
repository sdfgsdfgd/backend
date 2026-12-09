"""Adopt a reviewed software update on a paused, already commissioned broker host."""

import argparse
import asyncio
from dataclasses import replace
import hashlib
import json
import os
from pathlib import Path
import subprocess
from uuid import UUID

from tradebot.client import IBKRClient
from tradebot.config import auxiliary_client_config, load_config
from role import atomic
from tradebot.live.common.account_lock import default_account_lock_path, live_account_lock
from tradebot.live.common.active_strategy_integrity import ACTIVE_STRATEGY_INTEGRITY_POINTER, active_strategy_integrity_failures
from tradebot.live.common.active_strategy_integrity_activation import (
    _prepare_activation, _require_broker_scope_state, activate_quiesced, adoption_request, quiesced_strategy_scope,
)
from tradebot.live.common.capital_stability import PORTFOLIO_CAPITAL_STABILITY_PATH
from tradebot.live.common.ledger import _ledger_signature
from tradebot.live.common.order_evidence import broker_account_snapshot
from tradebot.live.tqqq.ownership import _MEMBERS, TQQQ_GROUP_ADOPTION_PATH, _load_context, _load_receipt, _logical_states, _reconcile


async def adopt(adoption_id, witness):
    root = Path.cwd()
    runtime = Path("/run/backend-fleet")
    incumbent = json.loads((runtime / "broker-session").read_bytes())
    peer = "fleet-" + str(UUID(incumbent["id"]))
    fence = subprocess.check_output([
        "ssh", "-T", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5", peer,
        "test -s /etc/backend-fleet-broker-fenced && test -z \"$(ss -Hlnt 'sport = :4001')\" && "
        "test -z \"$(systemctl --user list-units --state=active,activating --no-legend --plain 'tradebot-*')\" "
        "&& cat /run/backend-fleet/broker-fenced && echo && cat /proc/sys/kernel/random/boot_id",
    ], text=True, timeout=20).splitlines()
    if json.loads(fence[0]) != incumbent or fence[-1] != incumbent["boot"]:
        raise ValueError("The previous node's execution fence changed")
    if (runtime / "funded").exists():
        raise ValueError("Pause the broker's order workers before source maintenance")
    node = (runtime / "node-id").read_text().strip()
    capital = root / "db/calibration/live_capital_plan.json"
    pointer = root / ACTIVE_STRATEGY_INTEGRITY_POINTER
    client = IBKRClient(replace(auxiliary_client_config(load_config(), 6589), readonly=True, account_bootstrap=False))
    if adoption_id == "capture":
        with live_account_lock(default_account_lock_path()):
            if active_strategy_integrity_failures(root, source_only=True):
                raise ValueError("The installed source must match its commissioned receipt before capture")
            context = _load_context(root, capital)
            group = _load_receipt(root, context)
            logical = _logical_states(root, context)
            await client.connect()
            try:
                broker = await broker_account_snapshot(client, base_currency=context["plan"]["account"]["base_currency"])
            finally:
                await client.disconnect()
            ownership = _reconcile(logical, broker, context)
            if broker["open_orders"] or ownership["state"] not in {"HF_OWNED", "GTH_OWNED", "FLAT"}:
                raise ValueError("The incumbent positions and orders require reconciliation")
            evidence = dict(node=node, session=incumbent, broker=broker, logical=logical,
                            capital_sha256=hashlib.sha256(capital.read_bytes()).hexdigest(),
                            receipt_sha256=hashlib.sha256(pointer.read_bytes()).hexdigest(), group_receipt=group["receipt_id"])
            atomic(witness, json.dumps(evidence).encode(), 0o600)
        print("Captured commissioned positions, ownership and source receipt under the account lock.", flush=True)
        return
    evidence = json.loads(witness.read_bytes())
    if evidence["node"] != node or evidence.get("session", incumbent) != incumbent:
        raise ValueError("Witness belongs to a different broker session")
    prepared = _prepare_activation(root, capital, collect_ledgers=False)
    if "result" in prepared:
        raise ValueError("No source update is pending")
    request = adoption_request(prepared)
    if (request["adoption_id"] != adoption_id or not prepared["source_only"] or prepared["attachment_successions"]
            or prepared["retirement"]["sleeves"] or prepared["capital"]["sha256"] != evidence["capital_sha256"]
            or hashlib.sha256(pointer.read_bytes()).hexdigest() != evidence["receipt_sha256"]
            or json.loads((root / TQQQ_GROUP_ADOPTION_PATH).read_bytes())["receipt_id"] != evidence["group_receipt"]):
        raise ValueError("The reviewed source, predecessor, selections or capital plan changed")
    scope = set(request["scope"])
    supported = scope & {"gold-1oz-stage76-margin", "mcl-two-speed-auction-margin"}
    paths = (pointer, root / PORTFOLIO_CAPITAL_STABILITY_PATH, root / TQQQ_GROUP_ADOPTION_PATH)
    await client.connect()
    try:
        with quiesced_strategy_scope(prepared["bindings"], scope, account_lock_path=default_account_lock_path(),
                                     source_paths=request["source_paths"], root=root, rollback_paths=paths):
            for member, spec in _MEMBERS.items():
                if list(_ledger_signature((root / spec["ledger_path"]).stat())) != evidence["logical"][member]["ledger_signature"]:
                    raise ValueError("The incumbent ownership journal changed for " + member)
            fresh = await broker_account_snapshot(client, base_currency=prepared["plan"]["account"]["base_currency"])
            def positions(broker):
                return sorted((int(p["con_id"]), float(p["quantity"]), float(p.get("average_cost") or 0)) for p in broker["positions"])
            if (fresh["account_id"] != evidence["broker"]["account_id"] or fresh["open_orders"]
                    or positions(fresh) != positions(evidence["broker"])):
                raise ValueError("Broker position or order scope changed since quiescence")
            flat, group, _, _ = _require_broker_scope_state(prepared, fresh, tqqq_logical=evidence["logical"],
                                                             hot_adoptable_sleeves=supported)
            recoverable = flat & {"mcl-two-speed-auction-margin", "tqqq-continuous-income-cash"}
            if group and group["state"] in {"HF_OWNED", "GTH_OWNED"}:
                recoverable.update(spec["sleeve_id"] for spec in _MEMBERS.values())
            result = await activate_quiesced(root, capital, client, expected_scope=scope, adoption_id=adoption_id,
                                             tqqq_logical=evidence["logical"], hot_adoptable_sleeves=supported,
                                             recoverable_monitor_interruption=recoverable)
    finally:
        await client.disconnect()
    print("Native adoption", result["status"], "orders submitted", result["submitted_orders"], flush=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("adoption_id", help="capture before switching source, or the exact reviewed adoption ID after switching")
    p.add_argument("witness", type=Path)
    args = p.parse_args()
    os.umask(0o077)
    asyncio.run(adopt(args.adoption_id, args.witness))
