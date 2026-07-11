# Evoker-Tri offline triangulator

Two evokers on **opposite ends of the world** give a long enough baseline to
triangulate a hidden player from their fang-attack bearings. One machine per
evoker logs strikes; this script fuses the two logs and posts coordinates to
Discord.

## Setup

1. **On each machine**, enable the Hackware **Evoker-Tri** module (dev build,
   Debug category). It writes every fang strike to:

   ```
   <.minecraft>/hackware/Evoker Triag/Inputsread.csv
   ```

   Format (one line per strike):

   ```
   timestamp_ms,iso_local,angle_deg,evoker_x,evoker_y,evoker_z
   ```

   > The two machines' clocks must be roughly in sync (both use epoch time), so
   > strikes at the same real moment get paired. Enable Windows internet time.

2. **Make both files reachable** from wherever you run this script (a network
   share, synced folder, or copy them over).

3. Edit **`Inputfiles.txt`** — put each machine's `Inputsread.csv` path on its
   own line (2 or 3 machines). With two lines the bearings are intersected
   directly; with three, all bearings are fused by least squares — the third
   machine removes the two-machine blind line and tightens every fix.

4. Edit the **CONFIG** block at the top of `triangulate.py`:
   - `WEBHOOK_URL` — your Discord webhook (leave blank to just print to console).
   - `NAME` — label shown at the top of each report.
   - `MATCH_TOLERANCE_SEC` — pair two strikes that happened within this many
     seconds of each other (default 20s).
   - `LOOKBACK_SEC` — how far back to consider strikes (avoids replaying history).

## Run

```
python triangulate.py
```

It polls the two files, pairs same-moment strikes, intersects the two bearings,
and posts:

```
James
Evoker 1 P: X: -180 Y: -62 Z: 1500  angle 74.45
Evoker 2 P: X: 120000 Y: 63 Z: -90000  angle 254.40
Predicted Position: X: -132 Z: 1487
Crossing angle: 88.3 deg   Δt: 0.14s
Movement: 0.30 b/s, 1.2 blocks, heading 88.4 deg
```

No Y is triangulated (fang attacks are yaw-only). Stop with Ctrl+C.

## Owner sync (E.V.T)

The E.V.T mod's **Owner** module appends every projectile-owner record it
learns (pearls, wind charges, arrows — including guessed wind-charge owner
transfers) to `Owners.csv` in the same `evt/Evoker Triag` folder.

Run the sync master alongside (or instead of) the triangulator:

```
python owners_sync.py
```

It reuses `Inputfiles.txt`, merges every instance's `Owners.csv` (transfer >
plain > guess, newest wins ties), writes the master view back to each folder
as `OwnersSync.csv` (which the mod polls every second), and prints a live
who-owns-what-wind-charge summary to the console.
