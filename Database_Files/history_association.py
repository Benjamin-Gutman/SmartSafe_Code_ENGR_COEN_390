"""Resolve audit actors using event IDs; legacy snapshots are review candidates only."""

from collections import defaultdict
from datetime import datetime, timezone


def _positive(value):
    return value if type(value) is int and value > 0 else None


def _signature(event):
    try:
        stamp = event["timestamp"]
        if isinstance(stamp, str):
            stamp = datetime.fromisoformat(stamp.replace("Z", "+00:00"))
        if not isinstance(stamp, datetime):
            return None
        if stamp.tzinfo is None:
            stamp = stamp.replace(tzinfo=timezone.utc)
        if (_positive(event["item_id"]) is None or type(event["quantity"]) is not int
                or event["quantity"] < 0 or event["action"] not in ("add", "remove", "delete")
                or not isinstance(event["item_barcode"], str)
                or not isinstance(event["item_name"], str)):
            return None
        return (event["item_id"], event["item_barcode"], event["item_name"],
                event["quantity"], event["action"], stamp.astimezone(timezone.utc))
    except (KeyError, TypeError, ValueError, OverflowError):
        return None


def association_candidates(events, accesses):
    """Return evidence for each event. Only explicit, consistent IDs are resolvable.

    The old createAccess() could attach an earlier change after a rename or a
    no-op. A matching legacy snapshot alone therefore cannot establish its actor.
    """
    rows = {row["history_id"]: row for row in events if _positive(row.get("history_id"))}
    signatures = defaultdict(list)
    for history_id, row in rows.items():
        signature = _signature(row)
        if signature is not None:
            signatures[signature].append(history_id)
    explicit, legacy = defaultdict(list), defaultdict(list)
    for access in accesses:
        actor = _positive(access.get("user_id"))
        changes = access.get("changes_made")
        if not isinstance(changes, list):
            continue
        for change in changes:
            if not isinstance(change, dict):
                continue
            signature = _signature(change)
            if signature is None:
                continue
            name = change.get("username")
            name = name.strip() if isinstance(name, str) and name.strip() else None
            child_actor = change.get("user_id")
            evidence_actor = actor
            if child_actor is not None and _positive(child_actor) != actor:
                evidence_actor = None
            history_id = change.get("history_id")
            if history_id is not None:
                if _positive(history_id) in rows and _signature(rows[history_id]) == signature:
                    explicit[history_id].append((evidence_actor, name))
            else:
                for matched_id in signatures.get(signature, ()):
                    legacy[matched_id].append((evidence_actor, name))

    result = {}
    for history_id in rows:
        evidence = explicit.get(history_id, [])
        source = "explicit_event_id"
        if not evidence:
            evidence = legacy.get(history_id, [])
            source = "legacy_snapshot_review" if evidence else "no_link"
        actors = {actor for actor, _ in evidence}
        actor = next(iter(actors)) if len(actors) == 1 else None
        names = {name for candidate, name in evidence if candidate == actor and name}
        result[history_id] = {
            "source": source,
            "user_id": actor,
            "username": next(iter(names)) if len(names) == 1 else None,
            "can_resolve": source == "explicit_event_id" and actor is not None,
            "conflict": bool(evidence) and (len(actors) != 1 or actor is None),
        }
    return result
