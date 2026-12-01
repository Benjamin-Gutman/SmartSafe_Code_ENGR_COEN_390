# Inventory history: record the user who made each change

Target branch: `user_inverntoryhistory` (the spelling published on GitHub).
Base commit: `9c1cd4e1dbe340731182e198e78d943a186eff2a`.

## Result

New inventory events store the supplied server user ID and a snapshot of that
account's username. The existing Android Hotfix2 reads and caches `username`, so
the Inventory History cards show the actor once the Pi runs this backend.

Existing events without an actor stay unknown. The migration never guesses a
person from the current viewer, item ID, or most recent access. If an existing
event already has a user ID but lacks a name, history responses can resolve that
known ID against the server's users table. The phone's local user IDs are not
used for that lookup.

Names saved with new events survive account renames and deletion. Inventory
history also survives item deletion. Access records retain the exact new
`history_id` values. A name-only edit records an access with an empty list of
stock changes instead of reassigning a previous stock event to another user.

The item update, inventory event, and access record commit together. A database
or audit failure rolls back the request, including an entire scanner frame.

## Files

| File | Purpose |
| --- | --- |
| `Database_Files/Models/Inventory_History.py` | Nullable actor ID and username snapshot. |
| `Database_Files/Schemas/Inventory_History.py` | Actor fields and event IDs in JSON, including nested access changes. |
| `Database_Files/history_migration.py` | Idempotent migration and consistent SQLite backup before adding columns. |
| `Database_Files/DatabaseHelper.py` | Record actors and exact events; allow one transaction per request. |
| `Database_Files/Websocket.py` | Pass the request actor, save the matching access record, and roll back failures. Importing this module no longer starts a server. |
| `Database_Files/argparseCommands.py` | Optional actor ID on the scanner command. |
| `HW_Interface/scan_actor.py` | Bind a camera callback to its completed access, even if another user unlocks later. |
| `HW_Interface/main.py` | Capture actors on unlock and carry them with the resulting scan. |
| `HW_Interface/websocket/command_helper.py` | Send that actor in `scanResult -user_id`. |
| `Database_Files/tests/test_inventory_actors.py` | Isolated SQLite, protocol, migration, rollback, and hardware-callback tests. |
| `Database_Files/requirements-history.txt` | Compatible backend dependencies for the isolated tests. |
| `.gitignore` | Exclude private migration backups. |

## Apply on Windows

Save `SmartSafe_Inventory_User_History.ps1` to Downloads. Run in PowerShell:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$env:USERPROFILE\Downloads\SmartSafe_Inventory_User_History.ps1" -RunTests
```

The installer requires the target branch, checks the complete patch before
writing, and backs up existing source files inside `.git`. It can be rerun:
already-applied changes are detected. The installer prints any local conflicts
and stops without overwriting them. It does not commit or push automatically.

`-RunTests` runs the Android build and unit tests. When Python 3.10+ is installed,
it also prepares an isolated test environment under `.git` and runs the backend
tests. Backend test dependencies do not change the Pi's environment or a global
Python installation. If Windows has no Python, run the backend test command on
the Pi before restarting its programs.

Commit the changed/new files in GitHub Desktop and push the target branch so the
Pi teammate can retrieve them.

## Activate on the Pi

The repository's `README.md` and `run.sh` use terminal windows. There are no
systemd unit files in this repository. Use the Pi's existing environment and
startup method; no service names have been assumed.

From the Pi's repository, retrieve the branch and run its tests:

```bash
cd ~/SmartSafe_Code_ENGR_COEN_390
git fetch origin
git switch user_inverntoryhistory
git pull --ff-only origin user_inverntoryhistory
. myvenv/bin/activate
python -m unittest discover -s Database_Files/tests -v
```

If a required backend module is missing, install the listed dependencies into
that virtual environment with `python -m pip install -r
Database_Files/requirements-history.txt` and rerun the tests. The tests use
temporary databases, not the live safe database.

Restart BOTH the database/WebSocket program and hardware program using the
same terminal commands and working directories that were used previously.
The team's launcher is `./run.sh` from the repository root; use it after closing
the two previous program terminals only if it was already their startup method.
The hardware restart is needed to add the user ID to camera scan messages.

### Preserve the actual database location

`Database.py` resolves `sqlite:///Tables.db` relative to the server's working
directory unless `SQLALCHEMY_DATABASE_URL` is set. This patch preserves that
behavior. The repo's `run.sh` starts the server from the repository root; its
manual README example starts it from `Database_Files`. Those are different
database paths. Restart from the SAME directory and preserve any existing
`SQLALCHEMY_DATABASE_URL` value so the safe continues using its actual data.

On first updated server startup, `create_tables()` checks the actor columns.
An existing SQLite database is consistently backed up beside the database in
`.inventory-history-backups/` before missing columns are added. Startup fails
if the required backup or migration fails. Repeated startup does not add the
columns twice or rewrite old history.

## Verify in the app

1. Log in as account A, create a temporary item, and open Inventory History.
   Its new Added event should show account A's username.
2. Log in as account B and add/remove quantity. The new stock events should show
   B while A's older event still shows A.
3. Rename the item without changing quantity. No old stock event changes actor.
4. Delete the temporary item. Its previous events and deletion actor remain.
5. Restart the app and re-open history. Names should remain in the local cache.
6. With the updated hardware process running, unlock as A, change physical
   inventory, and close/lock the safe. The camera-generated event should show A.

A shared keypad PIN identifies the Keypad account (currently user ID 1), not an
individual person. Debug scans, old hardware messages without an actor, and
scans whose account no longer exists remain Unknown. The scan still updates
stock; an old global last-user value is never used to invent attribution.

The existing protocol supplies user IDs with actions; this change verifies
accounts and records those IDs. It does not introduce a new login/token system.
Physical camera/keypad verification must be performed on the actual Pi.
