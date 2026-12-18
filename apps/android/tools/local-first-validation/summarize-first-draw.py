#!/usr/bin/env python3
"""Summarize explicitly correlated Compose draw events from a saved logcat."""

import argparse
import json
import math
import statistics
from collections import Counter, defaultdict
from pathlib import Path

KINDS = ("memory", "local", "remote")
TYPES = {"timeline.opened", "timeline.local_read", "timeline.first_draw", "timeline.remote_synced"}


def _group_by_identity(lines, errors):
    groups = defaultdict(lambda: defaultdict(list))
    for line in lines:
        try:
            record = json.loads(line)
        except (ValueError, TypeError):
            continue
        if not isinstance(record, dict) or record.get("type") not in TYPES:
            continue
        boot = record.get("bootId")
        conversation = record.get("conversationId")
        epoch = record.get("epoch")
        if not isinstance(boot, str) or not boot or not isinstance(conversation, str) or not conversation \
                or type(epoch) is not int or epoch <= 0:
            errors["missing_identity"] += 1
            continue
        groups[(boot, conversation, epoch)][record["type"]].append(record)

    return groups


def _valid_timing(opened, draw):
    elapsed = draw.get("elapsedNs")
    clicked, logged = opened.get("clickedAtNs"), draw.get("monotonicNs")
    if any(type(value) is not int for value in (elapsed, clicked, logged)):
        return False
    return draw.get("source") in KINDS and elapsed >= 0 and 0 <= logged - clicked - elapsed <= 500_000_000


def _remote_history_verified(synced, conversation, history_ids):
    if len(synced) != 1 or synced[0].get("success") is not True:
        return False
    count = synced[0].get("messageCount")
    return type(count) is int and count >= 1 and history_ids is not None and conversation in history_ids


def _rejection(records, history_ids):
    opened = records["timeline.opened"]
    draws = records["timeline.first_draw"]
    if not draws:
        return "no_draw"
    if len(opened) != 1 or len(draws) != 1:
        return "ambiguous_open_or_draw"
    opened, draw = opened[0], draws[0]
    if not _valid_timing(opened, draw):
        return "invalid_timing_or_source"
    source = draw["source"]
    if source == "memory":
        return None if opened.get("source") == "memory" else "memory_source_mismatch"
    if opened.get("source") != "pending":
        return "pending_source_mismatch"
    reads = records["timeline.local_read"]
    if len(reads) != 1 or reads[0].get("found") is not (source == "local"):
        return f"{source}_provenance_uncertain"
    if source == "remote" and not _remote_history_verified(records["timeline.remote_synced"], draw["conversationId"], history_ids):
        return "remote_history_unverified"
    return None


def summarize(lines, minimum=20, history_ids=None):
    errors = Counter()
    values = {kind: [] for kind in KINDS}
    for records in _group_by_identity(lines, errors).values():
        rejection = _rejection(records, history_ids)
        if rejection:
            errors[rejection] += 1
            continue
        draw = records["timeline.first_draw"][0]
        values[draw["source"]].append(draw["elapsedNs"] / 1_000_000)

    result = {}
    for kind, samples in values.items():
        ordered = sorted(samples)
        result[kind] = {
            "count": len(samples),
            "samplesMs": samples,
            "sufficient": len(samples) >= minimum,
            "medianMs": statistics.median(ordered) if ordered else None,
            "p95Ms": ordered[math.ceil(0.95 * len(ordered)) - 1] if ordered else None,
            "lowSampleWarning": len(samples) < minimum,
        }
    return {"minimumPerSource": minimum, "method": "Compose draw completion, nearest-rank P95",
            "sources": result, "rejected": dict(errors)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("log", type=Path, help="Saved logcat -v raw output")
    parser.add_argument("--history-journal", type=Path, help="Synthetic Adapter history-read journal")
    parser.add_argument("--minimum", type=int, default=20)
    args = parser.parse_args()
    if args.minimum < 1:
        parser.error("minimum must be positive")
    history_ids = None
    if args.history_journal:
        with args.history_journal.open(encoding="utf-8") as history:
            history_ids = {row.get("conversationId") for line in history
                           if (row := json.loads(line)).get("event") == "history.read" and row.get("count", 0) > 0}
    with args.log.open(encoding="utf-8") as stream:
        print(json.dumps(summarize(stream, args.minimum, history_ids), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
