"""Server/SQLite/scan protocol tests; no camera, live Pi, or live database needed."""
import asyncio
import json
import os
from pathlib import Path
import shlex
import sqlite3
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from types import SimpleNamespace
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "Database_Files"))
sys.path.insert(0, str(ROOT))

from sqlalchemy import create_engine, func, inspect, select
from sqlalchemy.orm import sessionmaker
from sqlalchemy.pool import StaticPool

import DatabaseHelper as helpers
import Websocket as server
import websockets
from Database import Base
from Models.User import UserModel
from Models.Inventory import InventoryModel
from Models.Inventory_History import InventoryHistoryModel
from Models.Access_History import AccessHistoryModel
from argparseCommands import build_command_parser
from history_migration import migrate_inventory_history_actors
from HW_Interface.scan_actor import ScanActorTracker
from HW_Interface.websocket.command_helper import build_command


class InventoryActorTests(unittest.TestCase):
    def setUp(self):
        self.engine = create_engine("sqlite://", poolclass=StaticPool,
                                    connect_args={"check_same_thread": False})
        self.sessions = sessionmaker(bind=self.engine, autoflush=False, expire_on_commit=False)
        self.engine_patch = patch.object(helpers, "engine", self.engine)
        self.engine_patch.start()
        helpers.create_tables()
        self.session_patch = patch.object(server, "SessionLocal", self.sessions)
        self.session_patch.start()
        self.hardware_patch = patch.object(server, "sendHW")
        self.hardware_patch.start()
        self.parser = build_command_parser()
        server.doorStatus = server.Status()
        with self.sessions() as db:
            db.add_all([UserModel(user_id=i, username=name, email=name + "@example.test",
                                 password="test-only", isAdmin=1, hasOpenDoorPrivilege=1)
                        for i, name in ((1, "Keypad"), (7, "Alice"), (8, "Bob"))])
            db.commit()

    def tearDown(self):
        self.hardware_patch.stop()
        self.session_patch.stop()
        self.engine_patch.stop()
        self.engine.dispose()

    def command(self, text, ok=True):
        reply = server.handle_message(text, self.parser)
        self.assertEqual("ok" if ok else "error", reply["status"], reply)
        return reply

    def create(self, actor=7, name="Test", barcode="CODE", quantity=5):
        suffix = "" if actor is None else " --user_id " + str(actor)
        return self.command(f"create --name {shlex.quote(name)} --quantity {quantity} --barcode {barcode}" + suffix)["inventory"]

    def history(self):
        return self.command("history")["history"]

    def accesses(self):
        return self.command("getAccessList")["access_history"]

    def counts(self):
        with self.sessions() as db:
            return tuple(db.scalar(select(func.count()).select_from(model))
                         for model in (InventoryModel, InventoryHistoryModel, AccessHistoryModel))

    def scan(self, items, actor=7):
        details = {"inventory": [SimpleNamespace(item_barcode=barcode, quantity=qty)
                                  for barcode, qty in items], "user_id": actor}
        return self.command(build_command("scan", details=details))

    def test_create_returns_saved_actor(self):
        self.create()
        row = self.history()[0]
        self.assertEqual((7, "Alice"), (row["user_id"], row["username"]))
        self.assertGreater(row["history_id"], 0)

    def test_add_and_remove_keep_each_actual_actor(self):
        item = self.create()["item_id"]
        self.command(f"add {item} 2 8")
        self.command(f"remove {item} 2 7")
        self.assertEqual([("Alice", 5), ("Bob", 7), ("Alice", 5)],
                         [(r["username"], r["quantity"]) for r in self.history()])

    def test_quantity_update_records_its_actor(self):
        item = self.create()["item_id"]
        self.command(f'update {item} --name Changed --quantity 3 --barcode CODE --user_id 8')
        row = self.history()[-1]
        self.assertEqual(("Bob", "remove", 3, "Changed"),
                         (row["username"], row["action"], row["quantity"], row["item_name"]))

    def test_rename_does_not_reattribute_the_previous_event(self):
        item = self.create()["item_id"]
        self.command(f'update {item} --name Renamed --quantity 5 --barcode CODE --user_id 8')
        self.assertEqual(1, len(self.history()))
        self.assertEqual("Alice", self.history()[0]["username"])
        self.assertEqual([], self.accesses()[-1]["changes_made"])
        self.assertEqual(8, self.accesses()[-1]["user_id"])

    def test_delete_preserves_actor_and_exact_history_link(self):
        item = self.create()["item_id"]
        self.command(f"delete {item} 8")
        event = self.history()[-1]
        self.assertEqual((8, "Bob", "delete", 5),
                         (event["user_id"], event["username"], event["action"], event["quantity"]))
        self.assertEqual([], self.command("list")["inventory"])
        change = self.accesses()[-1]["changes_made"][0]
        self.assertEqual(event["history_id"], change["history_id"])
        self.assertEqual("Bob", change["username"])

    def test_access_records_link_only_their_new_rows(self):
        item = self.create()["item_id"]
        self.command(f"add {item} 1 8")
        events = self.history()
        accesses = self.accesses()
        self.assertEqual([[events[0]["history_id"]], [events[1]["history_id"]]],
                         [[row["history_id"] for row in access["changes_made"]] for access in accesses])

    def test_actor_name_survives_account_rename(self):
        item = self.create()["item_id"]
        with self.sessions() as db:
            db.get(UserModel, 7).username = "Alice V2"
            db.commit()
        self.command(f"add {item} 1 7")
        self.assertEqual(["Alice", "Alice V2"], [r["username"] for r in self.history()])

    def test_actor_history_survives_account_deletion(self):
        self.create()
        with self.sessions() as db:
            db.delete(db.get(UserModel, 7))
            db.commit()
        self.assertEqual((7, "Alice"), (self.history()[0]["user_id"], self.history()[0]["username"]))

    def test_unknown_actor_is_not_replaced_with_the_viewer(self):
        self.create(actor=None)
        self.assertIsNone(self.history()[0]["user_id"])
        self.assertIsNone(self.history()[0]["username"])
        self.assertEqual(0, self.accesses()[0]["user_id"])

    def test_invalid_actor_is_rejected_before_writes(self):
        for actor in (0, -1, 999):
            with self.subTest(actor=actor):
                self.command(f'create --name Test --quantity 1 --barcode CODE --user_id {actor}', ok=False)
                self.assertEqual((0, 0, 0), self.counts())

    def test_invalid_actor_does_not_change_existing_stock(self):
        item = self.create()["item_id"]
        before = self.counts()
        for text in (f"add {item} 1 999", f"remove {item} 1 999", f"delete {item} 999",
                     f"update {item} --name X --quantity 1 --barcode CODE --user_id 999"):
            self.command(text, ok=False)
            self.assertEqual(before, self.counts())
            self.assertEqual(5, self.command(f"get {item}")["inventory"]["quantity"])

    def test_excess_removal_preserves_both_audit_tables(self):
        item = self.create()["item_id"]
        before = self.counts()
        self.command(f"remove {item} 6 8", ok=False)
        self.assertEqual(before, self.counts())

    def test_noop_stock_change_does_not_duplicate_inventory_history(self):
        item = self.create()["item_id"]
        self.command(f"add {item} 0 8")
        self.assertEqual(1, len(self.history()))
        self.assertEqual([], self.accesses()[-1]["changes_made"])

    def test_repeated_history_reads_do_not_write_audit_records(self):
        self.create()
        before = self.counts()
        first = self.history()
        self.assertEqual(first, self.history())
        self.assertEqual(before, self.counts())

    def test_inventory_and_audit_are_atomic_when_access_write_fails(self):
        with patch.object(helpers, "create_access_history", side_effect=RuntimeError("simulated audit failure")):
            self.command('create --name Test --quantity 1 --barcode CODE --user_id 7', ok=False)
        self.assertEqual((0, 0, 0), self.counts())

    def test_stock_change_rolls_back_when_access_write_fails(self):
        item = self.create()["item_id"]
        before = self.counts()
        with patch.object(helpers, "create_access_history", side_effect=RuntimeError("simulated audit failure")):
            self.command(f"remove {item} 2 8", ok=False)
        self.assertEqual(before, self.counts())
        self.assertEqual(5, self.command(f"get {item}")["inventory"]["quantity"])

    def test_commit_failure_is_reported_and_rolled_back(self):
        db = self.sessions()
        db.commit = Mock(side_effect=RuntimeError("simulated commit failure"))
        with patch.object(server, "SessionLocal", return_value=db):
            self.command('create --name Test --quantity 1 --barcode CODE --user_id 7', ok=False)
        self.assertEqual((0, 0, 0), self.counts())

    def test_scan_captures_the_scanning_actor(self):
        self.scan([("CODE", 2)], actor=8)
        self.assertEqual((8, "Bob", ""), (self.history()[0]["user_id"],
                         self.history()[0]["username"], self.history()[0]["item_name"]))

    def test_scan_links_all_new_changes_to_one_access(self):
        self.create()
        reply = self.scan([("NEW", 2)], actor=8)
        self.assertEqual(2, len(reply["history"]))
        self.assertTrue(all(row["username"] == "Bob" for row in reply["history"]))
        self.assertEqual({row["history_id"] for row in reply["history"]},
                         {row["history_id"] for row in self.accesses()[-1]["changes_made"]})

    def test_scan_without_an_actor_does_not_use_the_last_status_user(self):
        self.command("giveStatus -isLocked false -isOpen false -alarm false -user_id 8")
        raw = 'scanResult -results ' + shlex.quote(json.dumps({"list": [{"item_barcode": "CODE", "quantity": 1}]}))
        self.command(raw)
        self.assertIsNone(self.history()[0]["username"])
        self.assertIsNone(self.history()[0]["user_id"])

    def test_unknown_scan_and_deleted_scan_account_remain_unknown(self):
        for actor in (None, 999):
            self.scan([("CODE", 2 if actor is None else 3)], actor=actor)
        self.assertTrue(all(row["user_id"] is None and row["username"] is None for row in self.history()))

    def test_keypad_is_identified_as_keypad_not_an_invented_person(self):
        self.scan([("CODE", 1)], actor=1)
        self.assertEqual("Keypad", self.history()[0]["username"])

    def test_invalid_scan_frame_is_atomic(self):
        self.create()
        before = self.counts()
        self.scan_error([("NEW", 1), ("BAD", -1)])
        self.assertEqual(before, self.counts())

    def scan_error(self, items):
        raw = build_command("scan", details={"inventory": [SimpleNamespace(item_barcode=b, quantity=q)
                                                            for b, q in items], "user_id": 8})
        self.command(raw, ok=False)

    def test_scan_access_failure_rolls_back_the_entire_frame(self):
        self.create()
        before = self.counts()
        with patch.object(helpers, "create_access_history", side_effect=RuntimeError("simulated audit failure")):
            raw = build_command("scan", details={"inventory": [SimpleNamespace(item_barcode="NEW", quantity=2)], "user_id": 8})
            self.command(raw, ok=False)
        self.assertEqual(before, self.counts())
        self.assertEqual(5, self.command("list")["inventory"][0]["quantity"])

    def test_scan_deduplicates_identical_barcode_entries(self):
        self.scan([("CODE", 1), ("CODE", 1)])
        self.assertEqual((1, 1, 1), self.counts())

    def test_unchanged_scan_does_not_duplicate_inventory_history(self):
        self.scan([("CODE", 2)])
        self.scan([("CODE", 2)])
        self.assertEqual(1, len(self.history()))
        self.assertEqual([], self.accesses()[-1]["changes_made"])

    def test_scan_zero_and_removed_items_are_handled(self):
        self.create()
        self.scan([("NEW", 0)], actor=8)
        self.assertEqual(1, len(self.command("list")["inventory"]))
        self.assertEqual(0, self.command("list")["inventory"][0]["quantity"])
        self.assertEqual(("Bob", "remove", 0), tuple(self.history()[-1][x]
                         for x in ("username", "action", "quantity")))

    def test_item_id_reuse_does_not_relink_previous_history(self):
        first = self.create()["item_id"]
        self.command(f"delete {first} 7")
        self.create(actor=8, name="New", barcode="NEW")
        newest = self.history()[-1]
        self.assertEqual("Bob", newest["username"])
        self.assertEqual(newest["history_id"], self.accesses()[-1]["changes_made"][0]["history_id"])
        self.assertTrue(all(r["username"] == "Alice" for r in self.history()[:-1]))

    def test_given_actor_id_can_resolve_a_missing_snapshot_name(self):
        self.create()
        with self.sessions() as db:
            event = db.scalar(select(InventoryHistoryModel))
            event.username = None
            db.commit()
        self.assertEqual("Alice", self.history()[0]["username"])

    def test_real_websocket_round_trip_returns_actor_and_exact_event(self):
        async def exchange():
            async with websockets.serve(server.handler, "127.0.0.1", 0) as listener:
                port = listener.sockets[0].getsockname()[1]
                async with websockets.connect(f"ws://127.0.0.1:{port}") as client:
                    await client.send('create --name Test --quantity 1 --barcode CODE --user_id 7')
                    created = json.loads(await asyncio.wait_for(client.recv(), timeout=5))
                    self.assertEqual("ok", created["status"])
                    await client.send("history")
                    history = json.loads(await asyncio.wait_for(client.recv(), timeout=5))["history"]
                    self.assertEqual((7, "Alice"), (history[0]["user_id"], history[0]["username"]))
                    await client.send("getAccessList")
                    access = json.loads(await asyncio.wait_for(client.recv(), timeout=5))["access_history"]
                    self.assertEqual(history[0]["history_id"], access[0]["changes_made"][0]["history_id"])
        asyncio.run(exchange())

    def test_separate_clients_keep_their_own_actor(self):
        async def exchange():
            async with websockets.serve(server.handler, "127.0.0.1", 0) as listener:
                port = listener.sockets[0].getsockname()[1]
                uri = f"ws://127.0.0.1:{port}"
                async with websockets.connect(uri) as alice, websockets.connect(uri) as bob:
                    await alice.send('create --name Test --quantity 1 --barcode CODE --user_id 7')
                    item = json.loads(await asyncio.wait_for(alice.recv(), timeout=5))["inventory"]["item_id"]
                    await bob.send(f"add {item} 1 8")
                    self.assertEqual("ok", json.loads(await asyncio.wait_for(bob.recv(), timeout=5))["status"])
                    await alice.send("history")
                    rows = json.loads(await asyncio.wait_for(alice.recv(), timeout=5))["history"]
                    self.assertEqual(["Alice", "Bob"], [row["username"] for row in rows])
        asyncio.run(exchange())


class ScanActorTrackerTests(unittest.TestCase):
    def test_delayed_camera_result_keeps_its_original_actor(self):
        tracker = ScanActorTracker()
        replies = []
        done = lambda inventory, user_id=None: replies.append(user_id)
        tracker.unlocked("7")
        first = tracker.finish_access(done)
        tracker.unlocked("8")
        first([])
        tracker.finish_access(done)([])
        self.assertEqual([7, 8], replies)

    def test_consumed_or_unidentified_access_does_not_reuse_a_user(self):
        tracker = ScanActorTracker()
        replies = []
        tracker.unlocked(7)
        tracker.finish_access(lambda data, user_id=None: replies.append(user_id))([])
        tracker.finish_access(lambda data, user_id=None: replies.append(user_id))([])
        self.assertEqual([7, None], replies)

    def test_alarm_and_invalid_unlock_sources_clear_the_actor(self):
        tracker = ScanActorTracker()
        replies = []
        for source in (None, "invalid", 0, -1, True, 7.5):
            tracker.unlocked(source)
            tracker.finish_access(lambda data, user_id=None: replies.append(user_id))([])
        tracker.unlocked(7)
        tracker.clear()
        tracker.finish_access(lambda data, user_id=None: replies.append(user_id))([])
        self.assertEqual([None] * 7, replies)


OLD_HISTORY = """CREATE TABLE inventory_history (
    history_id INTEGER PRIMARY KEY AUTOINCREMENT, item_id INTEGER NOT NULL,
    item_barcode TEXT NOT NULL, item_name TEXT NOT NULL, quantity INTEGER NOT NULL,
    action TEXT NOT NULL, timestamp TEXT NOT NULL%s)"""


class MigrationTests(unittest.TestCase):
    def legacy(self, folder, suffix=""):
        path = Path(folder) / "Tables.db"
        engine = create_engine("sqlite:///" + str(path))
        with engine.begin() as db:
            db.exec_driver_sql(OLD_HISTORY % suffix)
            db.exec_driver_sql("INSERT INTO inventory_history(item_id,item_barcode,item_name,quantity,action,timestamp) "
                               "VALUES(1,'CODE','',5,'add','2026-11-30 12:00:00.000001')")
        return path, engine

    def test_existing_database_is_backed_up_migrated_and_preserved(self):
        with tempfile.TemporaryDirectory() as folder:
            path, engine = self.legacy(folder)
            with patch.object(helpers, "engine", engine):
                helpers.create_tables()
            columns = {r["name"] for r in inspect(engine).get_columns("inventory_history")}
            self.assertTrue({"user_id", "username"}.issubset(columns))
            with engine.connect() as db:
                row = db.exec_driver_sql("SELECT item_name,quantity,user_id,username FROM inventory_history").one()
                self.assertEqual(("", 5, None, None), tuple(row))
            backups = list((Path(folder) / ".inventory-history-backups").glob("*.bak"))
            self.assertEqual(1, len(backups))
            with closing(sqlite3.connect(backups[0])) as db:
                self.assertEqual(5, db.execute("SELECT quantity FROM inventory_history").fetchone()[0])
                self.assertNotIn("user_id", {r[1] for r in db.execute("PRAGMA table_info(inventory_history)")})
            engine.dispose()

    def test_repeated_and_partial_migrations_do_not_duplicate_columns(self):
        for suffix in ("", ", user_id INTEGER", ", username TEXT", ", user_id INTEGER, username TEXT"):
            with self.subTest(suffix=suffix), tempfile.TemporaryDirectory() as folder:
                path, engine = self.legacy(folder, suffix)
                migrate_inventory_history_actors(engine)
                migrate_inventory_history_actors(engine)
                columns = [r["name"] for r in inspect(engine).get_columns("inventory_history")]
                self.assertEqual(1, columns.count("user_id"))
                self.assertEqual(1, columns.count("username"))
                self.assertEqual(0 if "user_id" in suffix and "username" in suffix else 1,
                                 len(list((Path(folder) / ".inventory-history-backups").glob("*.bak"))))
                engine.dispose()

    def test_preexisting_actor_values_are_not_overwritten(self):
        with tempfile.TemporaryDirectory() as folder:
            path, engine = self.legacy(folder, ", user_id INTEGER")
            with engine.begin() as db:
                db.exec_driver_sql("UPDATE inventory_history SET user_id=7")
            migrate_inventory_history_actors(engine)
            with engine.connect() as db:
                self.assertEqual((7, None), tuple(db.exec_driver_sql("SELECT user_id,username FROM inventory_history").one()))
            engine.dispose()

    def test_parallel_sqlite_migrations_are_safe(self):
        with tempfile.TemporaryDirectory() as folder:
            path, first = self.legacy(folder)
            second = create_engine("sqlite:///" + str(path))
            with ThreadPoolExecutor(max_workers=2) as pool:
                list(pool.map(migrate_inventory_history_actors, (first, second)))
            self.assertEqual(9, len(inspect(first).get_columns("inventory_history")))
            with first.connect() as db:
                self.assertEqual(1, db.exec_driver_sql("SELECT COUNT(*) FROM inventory_history").scalar())
            first.dispose()
            second.dispose()


if __name__ == "__main__":
    unittest.main()
