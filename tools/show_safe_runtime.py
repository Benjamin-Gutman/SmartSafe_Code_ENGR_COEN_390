#!/usr/bin/env python3
"""Show existing Pi process working directories before restarting them. Read-only."""

import json
from pathlib import Path


def describe(command, cwd, environment):
    role = None
    if any(Path(arg).name == "Websocket.py" for arg in command):
        role = "database_server"
    elif any(command[i:i + 2] == ["-m", "HW_Interface.main"] for i in range(len(command))):
        role = "hardware"
    if role is None:
        return None
    result = {"role": role, "working_directory": str(cwd)}
    if role == "database_server":
        url = environment.get("SQLALCHEMY_DATABASE_URL", "sqlite:///Tables.db")
        if url.startswith("sqlite:///"):
            database = url[len("sqlite:///"):].split("?", 1)[0]
            result["database_file"] = ":memory:" if database == ":memory:" else str((cwd / database).resolve())
        else:
            result["database_file"] = "Custom database URL configured; preserve the existing environment."
        result["database_url_override_present"] = "SQLALCHEMY_DATABASE_URL" in environment
    return result


def main():
    processes = []
    for folder in Path("/proc").glob("[0-9]*"):
        try:
            command = folder.joinpath("cmdline").read_bytes().decode().rstrip("\0").split("\0")
            if not command or "python" not in Path(command[0]).name.lower():
                continue
            cwd = folder.joinpath("cwd").resolve(strict=True)
            environment = dict(entry.split("=", 1) for entry in folder.joinpath("environ").read_bytes()
                               .decode().split("\0") if "=" in entry)
            result = describe(command, cwd, environment)
            if result:
                result["pid"] = int(folder.name)
                processes.append(result)
        except (OSError, UnicodeError, ValueError):
            continue
    print(json.dumps({"processes": processes,
                      "note": "Preserve these working directories and database settings when restarting. "
                              "No processes were stopped or changed."}, indent=2))


if __name__ == "__main__":
    main()
