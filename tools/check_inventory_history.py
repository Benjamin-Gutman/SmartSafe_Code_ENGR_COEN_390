#!/usr/bin/env python3
"""Read-only check of the running server, actors, and historical associations."""

import argparse
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "Database_Files"))
from history_association import association_candidates


def summarize(users_reply, history_reply, access_reply, limit=20):
    users, events, accesses = users_reply.get("users"), history_reply.get("history"), access_reply.get("access_history")
    if not all(isinstance(value, list) for value in (users, events, accesses)):
        raise ValueError("Server did not return the expected users/history/access_history arrays")
    if not all(isinstance(row, dict) for rows in (users, events, accesses) for row in rows):
        raise ValueError("Server returned an invalid record")
    names = {row.get("user_id"): row.get("username") for row in users
             if type(row.get("user_id")) is int and row["user_id"] > 0
             and isinstance(row.get("username"), str) and row["username"].strip()}
    candidates = association_candidates(events, accesses)
    legacy = [{"history_id": history_id, "candidate_user_id": row["user_id"],
               "candidate_username": row["username"] or names.get(row["user_id"]),
               "status": "unverified_legacy_snapshot"}
              for history_id, row in candidates.items()
              if row["source"] == "legacy_snapshot_review" and not row["conflict"]]
    identified = sum(type(row.get("user_id")) is int and row["user_id"] > 0 for row in events)
    return {
        "actor_tracking_version": history_reply.get("actor_tracking_version"),
        "server_has_fix": history_reply.get("actor_tracking_version") == 2,
        "inventory_event_count": len(events),
        "events_with_user_id": identified,
        "events_without_user_id": len(events) - identified,
        "events_with_saved_username": sum(bool(row.get("username")) for row in events),
        "keypad_account_name": names.get(1),
        "explicit_event_links": sum(row["can_resolve"] for row in candidates.values()),
        "conflicting_associations": sum(row["conflict"] for row in candidates.values()),
        "legacy_candidates_for_review": legacy[:limit],
        "legacy_candidate_count": len(legacy),
        "note": "Read-only. Legacy snapshot candidates are not proof of who made the change. "
                "No records or user names have been changed.",
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="ws://localhost:8765")
    args = parser.parse_args()
    try:
        from websockets.sync.client import connect
        from websockets.exceptions import WebSocketException
    except ImportError as error:
        print("History check dependency missing: " + str(error), file=sys.stderr)
        return 1
    try:
        with connect(args.url, open_timeout=10, close_timeout=3) as socket:
            replies = []
            for command in ("listUsers", "history", "getAccessList"):
                socket.send(command)
                reply = json.loads(socket.recv(timeout=15))
                if not isinstance(reply, dict) or reply.get("status") != "ok" or reply.get("command") != command:
                    raise ValueError("Server rejected " + command)
                replies.append(reply)
        report = summarize(*replies)
        print(json.dumps(report, indent=2, ensure_ascii=False))
        if not report["server_has_fix"]:
            print("The running server does not report the fix. Update/restart the database server and hardware program.", file=sys.stderr)
            return 2
        return 0
    except (OSError, ValueError, TimeoutError, WebSocketException) as error:
        print("History check failed: " + str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
