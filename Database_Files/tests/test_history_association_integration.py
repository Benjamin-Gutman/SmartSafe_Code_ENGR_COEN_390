"""Exercise association enrichment against SQLite and the actual command handler."""

import copy
import asyncio
import json
from pathlib import Path
import sys
import unittest

import test_inventory_actors as fixture
from sqlalchemy import select


class AssociationIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.fixture = fixture.InventoryActorTests()
        self.fixture.setUp()
        self.fixture.create()

    def tearDown(self):
        self.fixture.tearDown()

    def clear_saved_actor(self):
        with self.fixture.sessions() as db:
            row = db.scalar(select(fixture.InventoryHistoryModel))
            row.user_id = row.username = None
            db.commit()

    def test_exact_access_link_resolves_missing_actor_without_rewriting_the_row(self):
        self.clear_saved_actor()
        for _ in range(2):
            row = self.fixture.history()[0]
            self.assertEqual((7, "Alice"), (row["user_id"], row["username"]))
        with self.fixture.sessions() as db:
            row = db.scalar(select(fixture.InventoryHistoryModel))
            self.assertIsNone(row.user_id)
            self.assertIsNone(row.username)

    def test_link_snapshot_keeps_a_deleted_accounts_name(self):
        self.clear_saved_actor()
        with self.fixture.sessions() as db:
            db.delete(db.get(fixture.UserModel, 7))
            db.commit()
        self.assertEqual("Alice", self.fixture.history()[0]["username"])

    def test_conflicting_exact_links_leave_the_actor_unknown(self):
        self.clear_saved_actor()
        with self.fixture.sessions() as db:
            original = db.scalar(select(fixture.AccessHistoryModel))
            changes = copy.deepcopy(original.changes_made)
            changes[0].update(user_id=8, username="Bob")
            db.add(fixture.AccessHistoryModel(user_id=8, changes_made=changes, timestamp=original.timestamp))
            db.commit()
        self.assertIsNone(self.fixture.history()[0]["user_id"])

    def test_legacy_snapshot_is_not_automatically_assigned_to_a_person(self):
        self.clear_saved_actor()
        with self.fixture.sessions() as db:
            original = db.scalar(select(fixture.AccessHistoryModel))
            changes = copy.deepcopy(original.changes_made)
            for field in ("history_id", "user_id", "username"):
                changes[0].pop(field)
            original.changes_made = changes
            db.commit()
        self.assertIsNone(self.fixture.history()[0]["user_id"])

    def test_saved_actor_is_authoritative_when_other_access_records_disagree(self):
        with self.fixture.sessions() as db:
            original = db.scalar(select(fixture.AccessHistoryModel))
            changes = copy.deepcopy(original.changes_made)
            changes[0].update(user_id=8, username="Bob")
            db.add(fixture.AccessHistoryModel(user_id=8, changes_made=changes, timestamp=original.timestamp))
            db.commit()
        self.assertEqual("Alice", self.fixture.history()[0]["username"])

    def test_running_server_reports_the_actor_protocol_version(self):
        self.assertEqual(2, self.fixture.command("history")["actor_tracking_version"])

    def test_read_only_checker_runs_against_the_actual_websocket_server(self):
        async def check():
            async with fixture.websockets.serve(fixture.server.handler, "127.0.0.1", 0) as listener:
                url = "ws://127.0.0.1:" + str(listener.sockets[0].getsockname()[1])
                tool = Path(__file__).resolve().parents[2] / "tools/check_inventory_history.py"
                process = await asyncio.create_subprocess_exec(
                    sys.executable, str(tool), "--url", url,
                    stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
                output, error = await asyncio.wait_for(process.communicate(), timeout=20)
                self.assertEqual(0, process.returncode, error.decode())
                report = json.loads(output)
                self.assertTrue(report["server_has_fix"])
                self.assertEqual(1, report["events_with_user_id"])
                self.assertEqual(0, report["events_without_user_id"])
        before = self.fixture.counts()
        asyncio.run(check())
        self.assertEqual(before, self.fixture.counts())

    def test_reserved_keypad_account_cannot_be_deleted(self):
        self.fixture.command("deleteUser --user_id 1", ok=False)
        self.assertEqual("Keypad", self.fixture.command("getUserByID --user_id 1")["user"]["username"])
