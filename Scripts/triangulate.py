#!/usr/bin/env python3
"""
Evoker-Tri offline triangulator.

Two Minecraft clients — one evoker per machine, on OPPOSITE ends of the world —
each run the Hackware "Evoker-Tri" module, which appends every fang strike to
    <gameDir>/hackware/Evoker Triag/Inputsread.csv
as:
    timestamp_ms,iso_local,angle_deg,evoker_x,evoker_y,evoker_z

This script reads those two files (paths listed in Inputfiles.txt), matches
strikes that happened at (nearly) the same moment, intersects the two bearings,
and posts the predicted coordinates to a Discord webhook.

Only the Python standard library is used — just run:  python triangulate.py
"""

import datetime
import json
import math
import os
import sys
import time
import urllib.request

# ─────────────────────────── CONFIG — EDIT THESE ───────────────────────────

WEBHOOK_URL = "https://discord.com/api/webhooks/1524848124592652300/67dex2av75-tiGVgwgrMlhQuLgGvos8U9kYPSOt7M-80fM5yHFR7cvxlV38PkwJCcwUw"          # Discord webhook URL to post predictions to
NAME        = "Mooose"     # label shown at the top of each report

MATCH_TOLERANCE_SEC = 20.0  # pair strikes that happened within this many seconds of each other
LOOKBACK_SEC        = 600   # ignore strikes older than this (avoids replaying ancient history)
POLL_SECONDS        = 2     # how often to re-scan the input files
NEW_POSITION_MIN_MOVE = 1.0   # only post when the predicted coords move at least this many blocks

SPEED_EVENT_THRESHOLD = 500   # blocks/sec above which a jump is a Stasis (no death) or Death (death msg)
DEATH_WINDOW_SEC      = 10    # a death message this close to a big jump ⇒ classify it as a Death

INPUTFILES_NAME = "Inputfiles.txt"   # list of Inputsread.csv paths, one per line
TRACKING_NAME   = "Tracking.txt"     # written back into each machine's folder for the in-game radar
DEATHS_NAME     = "Deaths.csv"       # death-message log written by the Hackware module
TARGET_NAME_FILE = "Target.txt"      # target player broadcast by the E.V.T module (heads each report)

# ────────────────────────────────────────────────────────────────────────────

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))


class Strike:
    __slots__ = ("ts", "angle", "x", "y", "z")

    def __init__(self, ts, angle, x, y, z):
        self.ts = ts        # epoch milliseconds
        self.angle = angle  # degrees, dir = (cos a, sin a) in (x, z)
        self.x = x
        self.y = y
        self.z = z


def read_inputfiles():
    """Return the list of Inputsread.csv paths from Inputfiles.txt (skips blanks/# comments)."""
    path = os.path.join(SCRIPT_DIR, INPUTFILES_NAME)
    if not os.path.exists(path):
        print(f"[!] {INPUTFILES_NAME} not found next to the script ({path}).")
        return []
    files = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            s = line.strip().strip('"')
            if not s or s.startswith("#"):
                continue
            # A folder path (e.g. the "Evoker Triag" dir) resolves to its Inputsread.csv
            if os.path.isdir(s):
                s = os.path.join(s, "Inputsread.csv")
            files.append(s)
    return files


def read_strikes(path):
    """Parse an Inputsread.csv file into a list of Strike (silently skips bad/comment lines)."""
    strikes = []
    try:
        with open(path, "r", encoding="utf-8") as f:
            for line in f:
                s = line.strip()
                if not s or s.startswith("#"):
                    continue
                parts = s.split(",")
                if len(parts) < 6:
                    continue
                try:
                    ts = int(parts[0])
                    angle = float(parts[2])
                    x = float(parts[3])
                    y = float(parts[4])
                    z = float(parts[5])
                except ValueError:
                    continue
                strikes.append(Strike(ts, angle, x, y, z))
    except OSError as e:
        print(f"[!] cannot read {path}: {e}")
    return strikes


def direction(angle_deg):
    a = math.radians(angle_deg)
    return math.cos(a), math.sin(a)   # (dx, dz)


def intersect(a, b):
    """Intersect two bearing rays in the XZ plane. Returns (x, z) or None if parallel."""
    dxa, dza = direction(a.angle)
    dxb, dzb = direction(b.angle)
    denom = dxa * dzb - dza * dxb
    if abs(denom) < 1e-9:
        return None
    t = ((b.x - a.x) * dzb - (b.z - a.z) * dxb) / denom
    return (a.x + dxa * t, a.z + dza * t)


def solve_group(strikes):
    """Best-fit point for 2+ bearing rays.

    Two rays intersect directly; three (or more) are fused by least squares —
    the point minimizing the summed squared perpendicular distance to every
    ray's line. Returns (x, z) or None when the rays are (nearly) parallel.
    """
    if len(strikes) == 2:
        return intersect(strikes[0], strikes[1])

    m00 = m01 = m11 = v0 = v1 = 0.0
    for s in strikes:
        dx, dz = direction(s.angle)
        a0, a1 = dz, -dx                      # line normal
        b = dz * s.x - dx * s.z               # normal · origin
        m00 += a0 * a0
        m01 += a0 * a1
        m11 += a1 * a1
        v0 += a0 * b
        v1 += a1 * b
    det = m00 * m11 - m01 * m01
    if abs(det) < 1e-9:
        return None
    return ((v0 * m11 - v1 * m01) / det, (m00 * v1 - m01 * v0) / det)


def best_crossing_angle(strikes):
    """The widest pairwise crossing angle in the group (its geometric quality)."""
    best = 0.0
    for i in range(len(strikes)):
        for j in range(i + 1, len(strikes)):
            best = max(best, crossing_angle(strikes[i], strikes[j]))
    return best


def crossing_angle(a, b):
    dxa, dza = direction(a.angle)
    dxb, dzb = direction(b.angle)
    dot = max(-1.0, min(1.0, dxa * dxb + dza * dzb))
    ang = math.degrees(math.acos(dot))
    return min(ang, 180.0 - ang)   # 0 = parallel, 90 = perpendicular


def post_discord(content, raw=False):
    """Post to the webhook. raw=True sends content verbatim; otherwise it's code-fenced."""
    if not WEBHOOK_URL.startswith("http"):
        print("[!] WEBHOOK_URL is not set — printing instead:\n" + content)
        return
    body = content if raw else "```\n" + content + "\n```"
    data = json.dumps({"content": body}).encode("utf-8")
    # Discord rejects urllib's default agent with 403 — send a normal User-Agent.
    req = urllib.request.Request(
        WEBHOOK_URL,
        data=data,
        headers={
            "Content-Type": "application/json",
            "User-Agent": "Mozilla/5.0 (EvokerTri triangulator)",
        },
    )
    try:
        urllib.request.urlopen(req, timeout=10)
    except Exception as e:  # noqa: BLE001 - keep the loop alive
        print(f"[!] webhook post failed: {e}")


def classify_event(speed, pair_ts, death_times):
    """A jump faster than SPEED_EVENT_THRESHOLD is a Death (if a death message is nearby) or a Stasis."""
    if speed <= SPEED_EVENT_THRESHOLD:
        return None
    for dts in death_times:
        if abs(dts - pair_ts) <= DEATH_WINDOW_SEC * 1000:
            return "Death"
    return "Stasis"


def fmt_time(ms):
    return datetime.datetime.fromtimestamp(ms / 1000.0).strftime("%Y-%m-%d %H:%M:%S")


def read_target(dirs):
    """The tracked player's name, broadcast by the E.V.T module into Target.txt.

    Reads every machine's folder and uses the most recently written non-empty
    file. Falls back to the NAME constant when no target is set anywhere.
    """
    best = None
    best_mtime = -1.0
    for d in dirs:
        p = os.path.join(d, TARGET_NAME_FILE)
        try:
            mtime = os.path.getmtime(p)
            with open(p, "r", encoding="utf-8") as f:
                name = f.readline().strip()
            if name and mtime > best_mtime:
                best = name
                best_mtime = mtime
        except OSError:
            continue
    return best or NAME


def build_report(group, hit, prev, death_times, target):
    """group = list of (machine_number, Strike), 2 or 3 entries."""
    pair_ts = max(s.ts for _, s in group)
    spread = (pair_ts - min(s.ts for _, s in group)) / 1000.0
    strikes = [s for _, s in group]

    lines = [target]
    lines.append("Tracked: " + fmt_time(pair_ts))
    for num, s in group:
        lines.append("Evoker %d P: X: %d Y: %d Z: %d  angle %.2f" %
                     (num, math.floor(s.x), math.floor(s.y), math.floor(s.z), s.angle))

    if hit is None:
        lines.append("Predicted Position: unavailable")
        return "\n".join(lines)

    px, pz = hit
    lines.append("Predicted Position: X: %d Z: %d  (%d evokers)" % (round(px), round(pz), len(group)))
    lines.append("Crossing angle: %.1f deg   Δt: %.2fs" %
                 (best_crossing_angle(strikes), spread))

    # Movement since the previous prediction + Stasis/Death classification
    if prev is not None:
        ppx, ppz, pts = prev
        dt = (pair_ts - pts) / 1000.0
        moved = math.hypot(px - ppx, pz - ppz)
        if dt > 0.05:
            speed = moved / dt
            heading = math.degrees(math.atan2(pz - ppz, px - ppx))
            lines.append("Movement: %.2f b/s, %.1f blocks, heading %.1f deg" %
                         (speed, moved, heading))
            event = classify_event(speed, pair_ts, death_times)
            if event:
                lines.append("EVENT: " + event)
    return "\n".join(lines)


def read_deaths(dirs):
    """Collect death-message timestamps (ms) from every machine's Deaths.csv."""
    times = []
    for d in dirs:
        p = os.path.join(d, DEATHS_NAME)
        try:
            with open(p, "r", encoding="utf-8") as f:
                for line in f:
                    s = line.strip()
                    if not s or s.startswith("#"):
                        continue
                    try:
                        times.append(int(s.split(",")[0]))
                    except (ValueError, IndexError):
                        continue
        except OSError:
            pass
    return times


def write_tracking(dirs, px, pz, group):
    """Write the tracked player + every bot position to Tracking.txt in each machine's folder (for the radar)."""
    lines = [
        "# triangulate.py output — read by the Evoker-Tri radar",
        "player,%.1f,%.1f" % (px, pz),
    ]
    for num, s in group:
        lines.append("bot,Bot %d,%.1f,%.1f" % (num, s.x, s.z))
    content = "\n".join(lines) + "\n"
    for d in dirs:
        try:
            with open(os.path.join(d, TRACKING_NAME), "w", encoding="utf-8") as f:
                f.write(content)
        except OSError:
            pass


def main():
    files = read_inputfiles()
    if len(files) < 2:
        print("[!] Need at least two file paths in Inputfiles.txt "
              "(one Inputsread.csv per machine, far apart in the world).")
        sys.exit(1)
    files = files[:3]   # two machines pair up; a third joins the least-squares fix

    dirs = [os.path.dirname(f) for f in files]
    for i, f in enumerate(files):
        print(f"[+] Machine {i + 1}: {f}")
    print(f"[+] Triangulating with {len(files)} machines "
          f"({'pairwise intersection' if len(files) == 2 else 'least-squares fusion'}).")
    print(f"[+] Posting to: {'Discord webhook' if WEBHOOK_URL.startswith('http') else 'stdout (no webhook set)'}")
    print(f"[+] Matching strikes within {MATCH_TOLERANCE_SEC}s, lookback {LOOKBACK_SEC}s, polling every {POLL_SECONDS}s.\n")

    # Announce that tracking has begun
    post_discord("**start tracking**" + (f" — {NAME}" if NAME else ""), raw=True)

    start_ms = time.time() * 1000.0   # ignore strikes logged before launch (old history)
    posted = set()          # strike-timestamp groups already reported
    prev_pred = None        # (x, z, ts) of the last posted prediction
    last_pos = None         # (x, z) of the last posted position — only post when it changes

    # Run forever: re-scan every log each tick, group every new same-moment
    # strike across machines, and re-triangulate — so a moving target keeps
    # producing fresh coordinates.
    while True:
        try:
            now_ms = time.time() * 1000.0
            recs = [read_strikes(f) for f in files]
            recs[0] = [s for s in recs[0] if now_ms - s.ts <= LOOKBACK_SEC * 1000]
            death_times = read_deaths(dirs)

            # Anchor on machine 1: pair each of its recent strikes with the
            # nearest-in-time strike from every other machine (when in tolerance).
            for a in sorted(recs[0], key=lambda s: s.ts):
                group = [(1, a)]
                for m in range(1, len(files)):
                    if not recs[m]:
                        continue
                    b = min(recs[m], key=lambda s: abs(s.ts - a.ts))
                    if abs(b.ts - a.ts) <= MATCH_TOLERANCE_SEC * 1000:
                        group.append((m + 1, b))
                if len(group) < 2:
                    continue

                key = tuple((num, s.ts) for num, s in group)
                if key in posted:
                    continue
                posted.add(key)

                pair_ts = max(s.ts for _, s in group)
                if pair_ts < start_ms:
                    continue  # strike from before launch — old, skip

                hit = solve_group([s for _, s in group])
                if hit is None:
                    continue  # rays (nearly) parallel → no position to report

                # Only post when the position is genuinely new
                if last_pos is not None and \
                        math.hypot(hit[0] - last_pos[0], hit[1] - last_pos[1]) < NEW_POSITION_MIN_MOVE:
                    continue

                report = build_report(group, hit, prev_pred, death_times, read_target(dirs))
                print(report + "\n" + ("-" * 40))
                post_discord(report)
                write_tracking(dirs, hit[0], hit[1], group)

                prev_pred = (hit[0], hit[1], pair_ts)
                last_pos = (hit[0], hit[1])

            # Keep the posted set from growing without bound over a long run
            if len(posted) > 20000:
                posted = set(sorted(posted)[-10000:])
        except Exception as e:  # noqa: BLE001 - never let one bad tick stop tracking
            print(f"[!] loop error (continuing): {e}")

        time.sleep(POLL_SECONDS)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\n[+] stopped.")
