"""Identity/link regression cases using exact event IDs and old server snapshots."""

import copy
from datetime import datetime, timezone
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
from history_association import association_candidates
from check_inventory_history import summarize
from show_safe_runtime import describe


class AssociationTests(unittest.TestCase):
    def setUp(self):
        self.event = dict(history_id=42, item_id=5, item_barcode="CODE", item_name="Test",
                          quantity=3, action="remove", timestamp="2026-12-01T02:00:00.123456Z")

    def link(self, actor=7, **updates):
        return dict(user_id=actor, changes_made=[dict(self.event, **updates)])

    def analyze(self, accesses):
        return association_candidates([self.event], accesses)[42]

    def test_exact_event_id_and_snapshot_resolve_the_actor(self):
        row = self.analyze([self.link(username="Alice", user_id=7)])
        self.assertTrue(row["can_resolve"])
        self.assertEqual((7, "Alice"), (row["user_id"], row["username"]))

    def test_full_snapshot_without_event_id_requires_manual_review(self):
        access = self.link()
        del access["changes_made"][0]["history_id"]
        row = self.analyze([access])
        self.assertFalse(row["can_resolve"])
        self.assertEqual("legacy_snapshot_review", row["source"])
        self.assertEqual(7, row["user_id"])

    def test_conflicting_actors_on_the_same_event_are_not_guessed(self):
        row = self.analyze([self.link(7), self.link(8)])
        self.assertFalse(row["can_resolve"])
        self.assertTrue(row["conflict"])

    def test_unknown_access_followed_by_a_known_access_is_not_reattributed(self):
        self.assertFalse(self.analyze([self.link(0), self.link(7)])["can_resolve"])

    def test_parent_and_child_actor_disagreement_blocks_resolution(self):
        self.assertFalse(self.analyze([self.link(7, user_id=8)])["can_resolve"])

    def test_item_id_alone_does_not_link_a_different_event(self):
        for field, value in (("quantity", 2), ("action", "add"), ("item_barcode", "OTHER"),
                             ("item_name", "Other"), ("item_id", 6),
                             ("timestamp", "2026-12-01T02:00:00.123457Z")):
            with self.subTest(field=field):
                self.assertFalse(self.analyze([self.link(**{field: value})])["can_resolve"])

    def test_wrong_or_malformed_history_id_is_not_a_legacy_match(self):
        for identity in (43, True, "42", -1, [], {}):
            with self.subTest(identity=identity):
                self.assertFalse(self.analyze([self.link(history_id=identity)])["can_resolve"])

    def test_equivalent_timestamp_offsets_preserve_microseconds(self):
        row = self.analyze([self.link(timestamp="2026-11-30T21:00:00.123456-05:00")])
        self.assertTrue(row["can_resolve"])

    def test_repeated_same_actor_and_event_are_consistent(self):
        self.assertTrue(self.analyze([self.link(), self.link()])["can_resolve"])

    def test_evidence_analysis_does_not_modify_the_audit_payload(self):
        access = self.link()
        original = copy.deepcopy(access)
        self.analyze([access])
        self.assertEqual(original, access)

    def test_checker_detects_old_server_even_when_history_is_empty(self):
        report = summarize({"users": []}, {"history": []}, {"access_history": []})
        self.assertFalse(report["server_has_fix"])

    def test_runtime_check_distinguishes_the_two_possible_sqlite_locations(self):
        repo = Path("/example/safe")
        first = describe(["python3", "Database_Files/Websocket.py"], repo, {})
        second = describe(["python3", "Websocket.py"], repo / "Database_Files", {})
        self.assertEqual(str(repo / "Tables.db"), first["database_file"])
        self.assertEqual(str(repo / "Database_Files/Tables.db"), second["database_file"])

    def test_runtime_check_respects_an_explicit_database_and_does_not_print_other_environment_values(self):
        row = describe(["python3", "Websocket.py"], Path("/example/safe"),
                       {"SQLALCHEMY_DATABASE_URL": "sqlite:////data/safe.db", "SECRET": "do-not-print"})
        self.assertEqual("/data/safe.db", row["database_file"])
        self.assertNotIn("do-not-print", str(row))

    def test_checker_uses_version_and_reports_legacy_candidates_without_claiming_resolution(self):
        access = self.link()
        del access["changes_made"][0]["history_id"]
        report = summarize({"users": [{"user_id": 7, "username": "Alice"}]},
                           {"history": [self.event], "actor_tracking_version": 2},
                           {"access_history": [access]})
        self.assertTrue(report["server_has_fix"])
        self.assertEqual(0, report["events_with_user_id"])
        self.assertEqual(1, report["legacy_candidate_count"])
        self.assertEqual("Alice", report["legacy_candidates_for_review"][0]["candidate_username"])
