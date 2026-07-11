#!/usr/bin/env python3
"""
E.V.T owner-sync master.

Each Minecraft instance running the E.V.T "Owner" module appends every owner
record it learns (who threw which pearl / wind charge / arrow, including
guessed wind-charge owner transfers) to:
    <gameDir>/evt/Evoker Triag/Owners.csv
as:
    timestamp_ms,iso_local,entity_type,entity_uuid,owner_uuid,owner_name,flags

This script polls the Owners.csv of every instance listed in Inputfiles.txt,
merges them into one master view (highest-trust record per entity: transfer >
plain > guess, newest timestamp breaking ties), and writes the result back to
each instance's folder as:
    OwnersSync.csv
which the mod polls — so every instance knows who owns what wind charge, even
if only one of them saw the throw or the deflection.

Only the Python standard library is used — just run:  python owners_sync.py
"""

import os
import sys
import time
import datetime

# ─────────────────────────── CONFIG — EDIT THESE ───────────────────────────

POLL_SECONDS = 1          # how often to re-scan the Owners.csv files
LOOKBACK_SEC = 3600       # forget records older than this (entities despawn)
MAX_RECORDS = 2000        # cap on entities kept in the master view

INPUTFILES_NAME = "Inputfiles.txt"   # one instance folder (or Inputsread.csv path) per line
OWNERS_NAME = "Owners.csv"           # written by the mod
SYNC_NAME = "OwnersSync.csv"         # written back by this script

# ────────────────────────────────────────────────────────────────────────────

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))


class Record:
    __slots__ = ("ts", "etype", "entity", "owner", "name", "flags")

    def __init__(self, ts, etype, entity, owner, name, flags):
        self.ts = ts            # epoch milliseconds
        self.etype = etype      # pearl | wind_charge | arrow | other
        self.entity = entity    # entity uuid (string)
        self.owner = owner      # owner uuid (string)
        self.name = name        # owner name
        self.flags = flags      # "", "guess", "transfer", "transfer|guess"

    def rank(self):
        """transfer > plain > guess — same ordering the mod uses."""
        if "transfer" in self.flags:
            return 2
        return 0 if "guess" in self.flags else 1


def read_dirs():
    """Instance folders from Inputfiles.txt (a csv path resolves to its folder)."""
    path = os.path.join(SCRIPT_DIR, INPUTFILES_NAME)
    if not os.path.exists(path):
        print(f"[!] {INPUTFILES_NAME} not found next to the script ({path}).")
        return []
    dirs = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            s = line.strip().strip('"')
            if not s or s.startswith("#"):
                continue
            if not os.path.isdir(s):
                s = os.path.dirname(s)
            if s and s not in dirs:
                dirs.append(s)
    return dirs


def read_owners(folder):
    """Parse one instance's Owners.csv (silently skips bad/comment lines)."""
    records = []
    path = os.path.join(folder, OWNERS_NAME)
    try:
        with open(path, "r", encoding="utf-8") as f:
            for line in f:
                s = line.strip()
                if not s or s.startswith("#"):
                    continue
                parts = s.split(",")
                if len(parts) < 7:
                    continue
                try:
                    records.append(Record(int(parts[0]), parts[2].strip(), parts[3].strip(),
                                          parts[4].strip(), parts[5].strip(), parts[6].strip()))
                except ValueError:
                    continue
    except OSError:
        pass
    return records


def merge(all_records):
    """Best record per entity uuid: higher rank wins, then newer timestamp."""
    best = {}
    for r in all_records:
        cur = best.get(r.entity)
        if cur is None or r.rank() > cur.rank() or (r.rank() == cur.rank() and r.ts > cur.ts):
            best[r.entity] = r
    return best


def write_sync(dirs, best):
    """Write the master view into every instance folder (same format as Owners.csv)."""
    rows = sorted(best.values(), key=lambda r: -r.ts)[:MAX_RECORDS]
    lines = ["# owners_sync.py master sync — read by the E.V.T Owner module",
             "# timestamp_ms,iso_local,entity_type,entity_uuid,owner_uuid,owner_name,flags"]
    for r in rows:
        iso = datetime.datetime.fromtimestamp(r.ts / 1000.0).isoformat(timespec="seconds")
        lines.append(f"{r.ts},{iso},{r.etype},{r.entity},{r.owner},{r.name},{r.flags}")
    content = "\n".join(lines) + "\n"
    for d in dirs:
        try:
            with open(os.path.join(d, SYNC_NAME), "w", encoding="utf-8") as f:
                f.write(content)
        except OSError:
            pass


def wind_charge_summary(best):
    """One console line per known wind charge: who owns it (and how sure we are)."""
    lines = []
    for r in sorted(best.values(), key=lambda r: -r.ts):
        if r.etype != "wind_charge":
            continue
        sure = "guessed" if "guess" in r.flags else "known"
        via = " via transfer" if "transfer" in r.flags else ""
        lines.append(f"  wind charge {r.entity[:8]}… -> {r.name} ({sure}{via})")
    return lines


def main():
    dirs = read_dirs()
    if not dirs:
        print("[!] Need at least one instance folder in Inputfiles.txt.")
        sys.exit(1)

    for d in dirs:
        print(f"[+] Instance folder: {d}")
    print(f"[+] Polling every {POLL_SECONDS}s, lookback {LOOKBACK_SEC}s.\n")

    last_summary = None
    while True:
        try:
            now_ms = time.time() * 1000.0
            all_records = []
            for d in dirs:
                all_records.extend(r for r in read_owners(d)
                                   if now_ms - r.ts <= LOOKBACK_SEC * 1000)

            best = merge(all_records)
            write_sync(dirs, best)

            summary = wind_charge_summary(best)
            if summary and summary != last_summary:
                print(f"[{datetime.datetime.now().strftime('%H:%M:%S')}] wind charge owners:")
                print("\n".join(summary))
                last_summary = summary
        except Exception as e:  # noqa: BLE001 - never let one bad tick stop syncing
            print(f"[!] loop error (continuing): {e}")

        time.sleep(POLL_SECONDS)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\n[+] stopped.")
