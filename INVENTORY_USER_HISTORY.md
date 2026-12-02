# Inventory history identity fix

This fix supports the checked GitHub baselines `main` (`c232611`) and
`user_inverntoryhistory` (`e5086fb`), plus the older UI branch (`9c1cd4e`).
It includes the complete server/scanner actor path and the Android cache/UI changes.

## What was wrong

The current main server saves a user ID on an access record but omits it from the
inventory-history row. Android requests the separate `history` endpoint, so an
outer `getAccessList` user ID does not appear automatically on those cards.
Android also discarded inventory event/user IDs even if a server sent them.

The old createAccess helper reused the latest stock event after a rename or a
no-op. Therefore matching an item ID, the latest access, or an old snapshot alone
is not sufficient evidence of who made a particular stock change.

## Result

- Every new inventory event saves its actor ID and a username snapshot. App
  create/add/remove/update/delete requests pass the logged-in server account ID.
- Each access record includes the exact newly created `history_id` values.
  A rename without a stock change does not reassign an older inventory event.
- Inventory, inventory-history, and access-history writes commit together. Failed
  writes and invalid scan frames roll back the entire request.
- The camera callback captures its own access actor. A later unlock cannot change
  the user attributed to an earlier scan. Restart the hardware program to use it.
- Android retains both IDs in its local cache and displays `Alice (ID 7)`.
  If the name is unavailable but the ID is recorded, it displays
  `User #7 (name unavailable)`. Missing actors remain `Unknown`.
- The phone cache upgrades to version 14 without deleting existing events,
  accounts, or inventory. Column additions tolerate partially updated schemas.
- Inventory writes wait for a valid account ID. The direct getUserByID command
  now sends the required `--user_id` argument.
- History responses identify this backend as `actor_tracking_version: 2` so the
  checker can detect an outdated process, including when its history is empty.

This records the account ID supplied by the existing protocol. The protocol has
no new authentication token mechanism. A shared keypad PIN identifies the
Keypad account, not a particular person using that PIN.

## Existing Unknown entries

Original audit rows are preserved. A missing actor can be resolved in the
response only when access history contains an explicit matching `history_id`,
the complete event snapshot agrees, and its recorded actors are consistent.
An existing saved actor remains authoritative. Recorded names survive account
rename/deletion; a known ID without a name is retained.

Old snapshots without a history ID are listed as **unverified review candidates**
by the checker. They are never automatically assigned to a person. Conflicting
actors, an unknown original actor, and missing links stay Unknown. The earlier
server could attach stale inventory changes, so guessing here would falsify the
history. This fix does not claim every historical Unknown can be recovered.

## Apply on the Windows PC

Download `SmartSafe_Identity_Fix.ps1` into Downloads and run:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$env:USERPROFILE\Downloads\SmartSafe_Identity_Fix.ps1" -RepoPath 'C:\Users\jjy36\eclipse-workspace\GITHUB\SmartSafe_Code_ENGR_COEN_390' -RunTests -CheckServer
```

The installer verifies every payload and every existing source file before any
source is changed. It accepts the three checked baselines, their mix of supported
files, and already fixed files. Other local edits are reported without replacing
any source. Backups preserve the relative source paths inside the Git directory.
A write failure restores the attempted writes. Re-running skips fixed files.
`-CheckOnly` shows the pending source updates without applying them.
`-CheckServer` makes a read-only check against the app server and reports whether
the running process has this fix. Its default URL is the existing app endpoint;
`-ServerUrl` can override it. A network failure does not undo the source fix.

`-RunTests` builds the debug APK and runs Android unit tests using the existing
Android SDK and JDK. Test failure leaves the changes available for review, with
the backup path printed. The script does not commit or push. Review the changes
in GitHub Desktop, commit them to `user_inverntoryhistory`, and push that branch.
Install/run the newly built Android app on the test phone.

## Activate on the Raspberry Pi

Updating Android alone cannot supply actor information omitted by the running
server. The Pi must retrieve the same changes and restart both programs.

From the Pi checkout, after the Windows changes have been committed and pushed:

```bash
cd ~/SmartSafe_Code_ENGR_COEN_390
git fetch origin
git switch user_inverntoryhistory
git pull --ff-only origin user_inverntoryhistory
. myvenv/bin/activate
python -m pip install -r Database_Files/requirements-history.txt
SQLALCHEMY_DATABASE_URL=sqlite:// python -m unittest discover -s Database_Files/tests -v
python tools/show_safe_runtime.py
```

The tests use isolated databases. `show_safe_runtime.py` is read-only and reports
existing server/hardware process IDs, working directories, and the resolved
SQLite database path. It does not stop processes or print environment secrets.

Record those locations before stopping the two old program terminals with
Ctrl+C. Restart the database server and hardware program using the same working
directories and database environment settings they used before. The repository
ships terminal-based `run.sh`; it has no systemd unit definitions. If the team
was already using `./run.sh` from the repository root, run it again after closing
the old programs. Do not launch duplicate processes.

`sqlite:///Tables.db` is relative to the server working directory. The repository
root and `Database_Files` can therefore refer to different databases. Preserve
that working directory and any `SQLALCHEMY_DATABASE_URL` override. Do not delete
or replace Tables.db. On updated startup the server backs up an existing SQLite
database beside it before adding missing actor columns. Repeated migrations are
safe, and old history is retained.

After restarting, run this read-only check from the repository root:

```bash
python tools/check_inventory_history.py --url ws://localhost:8765
```

Expect `server_has_fix: true` and `actor_tracking_version: 2`. If false, the
process listening on port 8765 is still an older server. The report also gives
known/unknown event counts and unverified legacy candidates. It does not change
any rows or print passwords/emails. From another machine on the same network,
use the app's existing endpoint `ws://100.93.188.101:8765` instead of localhost.

## Device acceptance checks

1. Sign in as A, create a temporary item, then open Inventory History. The new
   Added event shows A and A's server ID.
2. Sign in as B and add/remove quantity. Only B's new events show B; A's original
   event still shows A.
3. Rename without changing quantity. Old stock events retain their original actor.
4. Delete the temporary item. Existing history and the deletion actor remain.
5. Reopen the app. The cached user IDs/names remain available.
6. Unlock through A's account, change physical stock, then close/lock the safe.
   The updated scanner reports A for that scan. Test a delayed scan followed by
   a different account's unlock to confirm the actor is not replaced.
7. A shared keypad access shows Keypad. Unidentified/debug scans stay Unknown.

Full physical camera/keypad acceptance requires the team's Pi. This change fixes
inventory attribution; it does not add a complete door-open/close/alarm audit
schema or enable unrelated access-history editing/deletion commands.

## Validation performed

- `:app:assembleDebug :app:testDebugUnitTest`: successful debug build; 110 Android
  unit tests passed, including SQLite upgrades, cached identities, navigation,
  TextView rendering, network callbacks, and existing access-history behavior.
- Backend unittest discovery: 60 tests passed using isolated databases, including
  real WebSocket exchanges, scanner actor capture, audit rollback, parallel
  migration, exact-link recovery, legacy ambiguity, and the read-only checker.
- The installer is written for Windows PowerShell 5.1. Its execution was checked
  using PowerShell 7.7 on Linux against all three checked source baselines, LF
  and Windows CRLF files, paths containing spaces, repeat application, source
  conflicts, rollback after a write failure, and old/new running-server replies.
- The live Raspberry Pi and physical scanner were not accessed. The deployment
  and device checks above remain necessary on the team's actual hardware.
