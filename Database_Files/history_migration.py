"""Add actor fields without replacing the safe's existing inventory/history."""

from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
import logging
import os
import sqlite3

from sqlalchemy import inspect, text


def _backup_sqlite(engine):
    if engine.dialect.name != "sqlite" or not engine.url.database:
        return None
    path = Path(engine.url.database)
    if engine.url.database == ":memory:" or not path.is_file():
        return None
    folder = path.resolve().parent / ".inventory-history-backups"
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    backup = folder / (path.name + ".before-actors-" + stamp + ".bak")
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as source:
        with closing(sqlite3.connect(str(backup))) as target:
            source.backup(target)
    os.chmod(backup, 0o600)
    logging.getLogger(__name__).info("Inventory history backup: %s", backup)
    return backup


def migrate_inventory_history_actors(engine):
    """Idempotent, nullable additions; never guess actors for historical rows."""
    current = {column["name"] for column in inspect(engine).get_columns("inventory_history")}
    if {"user_id", "username"}.issubset(current):
        return None

    backup = _backup_sqlite(engine)
    with engine.connect() as connection:
        # Serialize concurrent SQLite startups before inspecting/altering columns.
        if engine.dialect.name == "sqlite":
            connection.exec_driver_sql("BEGIN IMMEDIATE")
        else:
            connection.begin()
        try:
            current = {column["name"] for column in inspect(connection).get_columns("inventory_history")}
            for name, sql_type in (("user_id", "INTEGER"), ("username", "TEXT")):
                if name not in current:
                    connection.execute(text("ALTER TABLE inventory_history ADD COLUMN " + name + " " + sql_type))
            connection.commit()
        except Exception:
            connection.rollback()
            raise
    return backup
