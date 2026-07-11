package dev.evt.module;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.joml.Matrix3x2fStack;
import org.joml.Vector3f;

import dev.evt.util.Chat;
import dev.evt.util.Projection;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.phys.Vec3;

/**
 * Evoker triangulation logger + tracking radar (port of hackware's
 * SorcererSupreme).
 * <p>
 * Each fang strike's bearing is printed to chat and appended to
 * {@code <gameDir>/evt/Evoker Triag/Inputsread.csv}. Death messages seen in
 * chat are appended to {@code Deaths.csv} in the same folder. Real
 * triangulation is done offline by the companion Python script across two
 * far-apart machines; that script writes {@code Tracking.txt} back into this
 * folder with the tracked player's position and every tracking bot's position,
 * which this module renders as a small radar so each bot can see where the
 * target (and the other bots) are.
 */
public class EvokerTrig extends Module {

    private static final Minecraft mc = Minecraft.getInstance();
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private static final long STABLE_MS = 300;
    private static final long BURST_GAP = 500;
    private static final double RENDER_GUARD = 4096.0;

    /** Substrings that identify a vanilla death message. */
    private static final String[] DEATH_FRAGMENTS = {
        "was slain", "was shot", "was killed", "was fireballed", "was pummeled",
        "was blown up", "was blown apart", "was pricked", "was skewered", "was impaled",
        "was squashed", "was squished", "was poked", "was stung", "was struck by lightning",
        "was frozen", "was doomed", "was roasted", "was burnt", "was smacked",
        "drowned", "blew up", "burned to death", "went up in flames", "walked into fire",
        "tried to swim in lava", "discovered the floor was lava", "suffocated",
        "starved to death", "withered away", "hit the ground too hard", "fell from a high place",
        "fell off", "fell out of the world", "fell into the void", "was knocked into the void",
        "experienced kinetic energy", "froze to death", "didn't want to live", "died",
    };

    /* ─── Settings ─── */

    public enum Mode { LOCAL, SHARED }

    /** LOCAL prediction is fixed: pool the last two rays inside this window. */
    private static final long LOCAL_WINDOW_MS = 12_000;
    private static final int LOCAL_RAYS = 2;
    /** Rays crossing shallower than this are unreliable to intersect. */
    private static final double PARALLEL_WARN_DEG = 5.0;
    private static final long PARALLEL_WARN_INTERVAL_MS = 10_000;

    private final Setting.Choice<Mode> mode = add(new Setting.Choice<>("Mode",
            "Local: takes 2 rays and predicts on this machine. "
                    + "Shared: requires python script and multiple instances, check the github.",
            Mode.LOCAL).onChanged(this::onModeChanged));
    private final Setting.Bool chat = add(new Setting.Bool("Chat", "Print each strike's angle to chat.", true));
    private final Setting.Bool logDeaths = add(new Setting.Bool("Log Deaths", "Append death messages seen in chat to Deaths.csv.", true)
            .visible(() -> mode.get() == Mode.SHARED));
    private final Setting.Text targetName = add(new Setting.Text("Target Name", "Only log deaths mentioning this name (blank = all deaths).", "")
            .visible(() -> mode.get() == Mode.SHARED));
    // Radar removed from the GUI — uncomment these (and the radar code below) to bring it back.
    // private final Setting.Bool radar = add(new Setting.Bool("Radar", "Render a radar of the tracked player + other bots (from Tracking.txt).", true)
    //         .visible(() -> mode.get() == Mode.SHARED));
    // private final Setting.Num radarRange = add((Setting.Num) new Setting.Num("Radar Range", "Blocks mapped to the radar edge.", 2000, 100, 200000, 100)
    //         .visible(() -> mode.get() == Mode.SHARED && radar.get()));
    private final Setting.Bool beacon = add(new Setting.Bool("Local Beacon", "Draw a beacon at the local two-ray estimate.", true)
            .visible(() -> mode.get() == Mode.LOCAL));

    /* ─── State ─── */

    private static final class Cast {
        double ax, az, bx, bz, cx, cz, yawHint;
        int fangCount;
        long lastFangMs;
        boolean haveEnds, converted;

        void addFang(double x, double z) {
            cx = (cx * fangCount + x) / (fangCount + 1);
            cz = (cz * fangCount + z) / (fangCount + 1);
            fangCount++;
            if (!haveEnds) { ax = bx = x; az = bz = z; haveEnds = true; return; }
            double dAB = d2(ax, az, bx, bz), dA = d2(ax, az, x, z), dB = d2(bx, bz, x, z);
            if (dA >= dAB && dA >= dB) { bx = x; bz = z; }
            else if (dB >= dAB && dB >= dA) { ax = x; az = z; }
        }

        static double d2(double x1, double z1, double x2, double z2) {
            double dx = x1 - x2, dz = z1 - z2;
            return dx * dx + dz * dz;
        }
    }

    private record Ray(double ox, double oy, double oz, double dx, double dz,
                       double yaw, int evokerId, long timeMs) {}

    // /** A radar blip parsed from Tracking.txt. */
    // private record RadarTarget(String label, double x, double z, boolean isPlayer) {}

    private final Set<Integer> seenFangIds = new HashSet<>();
    private final List<Cast> casts = new ArrayList<>();
    private final List<Ray> rays = new ArrayList<>();
    private boolean dirty;

    private final Map<Integer, Double> lastYawByEvoker = new HashMap<>();
    private final Map<Integer, Integer> evokerNumbers = new HashMap<>();
    private int evokerNumCounter = 0;

    private boolean havePrediction;
    private double predX, predY, predZ;
    private long lastParallelWarn;

    private BufferedWriter logWriter;
    private BufferedWriter deathWriter;
    // private Path trackingPath;
    // private volatile List<RadarTarget> radarTargets = new ArrayList<>();
    // private long lastTrackRead;

    public EvokerTrig() {
        super("EvokerTrig", "Logs evoker fang bearings + deaths for offline triangulation, renders a tracking radar.");
        // Broadcast the target to the python script whenever it changes, so the
        // triangulation reports are headed with the tracked player's name.
        targetName.onChanged(this::writeTarget);
    }

    @Override
    protected void onEnable() {
        reset();
        if (mode.get() == Mode.SHARED) openFiles();
    }

    @Override
    protected void onDisable() {
        reset();
        closeFiles();
    }

    /** Switching modes while enabled swaps the file writers in/out. */
    private void onModeChanged() {
        if (!isEnabled()) return;
        closeFiles();
        reset();
        if (mode.get() == Mode.SHARED) openFiles();
    }

    private void reset() {
        seenFangIds.clear();
        casts.clear();
        rays.clear();
        dirty = false;
        lastYawByEvoker.clear();
        evokerNumbers.clear();
        evokerNumCounter = 0;
        havePrediction = false;
        // radarTargets = new ArrayList<>();
        // lastTrackRead = 0;
    }

    private int evokerNumber(int evokerId) {
        if (evokerId == -1) return -1;
        return evokerNumbers.computeIfAbsent(evokerId, k -> ++evokerNumCounter);
    }

    private static String evokerLabel(int number) {
        return number == -1 ? "Evoker ?" : "Evoker " + number;
    }

    private void info(String message) {
        Chat.send("&8[&7EVT&8] &7[&dEvokerTrig&7] &f" + message);
    }

    /* ─── Files ─── */

    private void openFiles() {
        try {
            Path dir = mc.gameDirectory.toPath().resolve("evt").resolve("Evoker Triag");
            Files.createDirectories(dir);
            // trackingPath = dir.resolve("Tracking.txt");

            Path strikes = dir.resolve("Inputsread.csv");
            boolean freshS = !Files.exists(strikes) || Files.size(strikes) == 0;
            logWriter = Files.newBufferedWriter(strikes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (freshS) {
                logWriter.write("# timestamp_ms,iso_local,angle_deg,evoker_x,evoker_y,evoker_z");
                logWriter.newLine();
                logWriter.flush();
            }

            Path deaths = dir.resolve("Deaths.csv");
            boolean freshD = !Files.exists(deaths) || Files.size(deaths) == 0;
            deathWriter = Files.newBufferedWriter(deaths, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (freshD) {
                deathWriter.write("# timestamp_ms,iso_local,message");
                deathWriter.newLine();
                deathWriter.flush();
            }

            Chat.send("&aEvokerTrig&7: logging to &f" + dir.toAbsolutePath());
        } catch (IOException e) {
            Chat.send("&cEvokerTrig&7: failed to open log files &c" + e.getMessage());
            logWriter = null;
            deathWriter = null;
        }
        writeTarget();
    }

    /**
     * Writes the tracked player's name to {@code Target.txt} in the log folder.
     * The python triangulator reads it and heads every report with it.
     */
    private void writeTarget() {
        if (!isEnabled() || mode.get() != Mode.SHARED) return;
        try {
            Path dir = mc.gameDirectory.toPath().resolve("evt").resolve("Evoker Triag");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("Target.txt"), targetName.get().trim() + System.lineSeparator());
        } catch (IOException e) {
            Chat.send("&cEvokerTrig&7: target write failed &c" + e.getMessage());
        }
    }

    private void closeFiles() {
        if (logWriter != null) { try { logWriter.flush(); logWriter.close(); } catch (IOException ignored) {} logWriter = null; }
        if (deathWriter != null) { try { deathWriter.flush(); deathWriter.close(); } catch (IOException ignored) {} deathWriter = null; }
    }

    private void logStrike(long ms, double angle, Vec3 o) {
        if (logWriter == null) return;
        try {
            logWriter.write(ms + "," + LocalDateTime.now().format(ISO) + ","
                    + String.format(Locale.US, "%.5f,%.3f,%.3f,%.3f", angle, o.x, o.y, o.z));
            logWriter.newLine();
            logWriter.flush();
        } catch (IOException e) {
            Chat.send("&cEvokerTrig&7: strike log write failed &c" + e.getMessage());
        }
    }

    /* ─── Death message logging ─── */

    @Override
    public void onChat(String text) {
        if (!logDeaths.get() || deathWriter == null) return;
        if (text == null || !isDeathMessage(text)) return;

        String tn = targetName.get();
        if (tn != null && !tn.isBlank()
                && !text.toLowerCase(Locale.ROOT).contains(tn.toLowerCase(Locale.ROOT))) return;

        try {
            long now = System.currentTimeMillis();
            deathWriter.write(now + "," + LocalDateTime.now().format(ISO) + ","
                    + text.replace(",", ";").replace("\n", " ").replace("\r", " "));
            deathWriter.newLine();
            deathWriter.flush();
        } catch (IOException e) {
            Chat.send("&cEvokerTrig&7: death log write failed &c" + e.getMessage());
        }
    }

    private static boolean isDeathMessage(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        for (String frag : DEATH_FRAGMENTS) if (t.contains(frag)) return true;
        return false;
    }

    /* ─── Detection ─── */

    @Override
    public void onTick() {
        if (mc.level == null || mc.player == null) return;
        long now = System.currentTimeMillis();

        for (Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof EvokerFangs fang)) continue;
            if (!seenFangIds.add(fang.getId())) continue;
            ingestFang(fang, now);
        }

        casts.removeIf(c -> now - c.lastFangMs > 15_000);
        rays.removeIf(r -> now - r.timeMs() > LOCAL_WINDOW_MS);
        if (seenFangIds.size() > 8192) seenFangIds.clear();

        finalizeCasts(now);
        reportEstimate(now);
        // readTracking(now);
    }

    private void finalizeCasts(long now) {
        for (Cast c : casts) {
            if (c.converted || c.fangCount < 2) continue;
            if (now - c.lastFangMs < STABLE_MS) continue;
            double[] d = dir(c);
            if (d == null) continue;
            c.converted = true;

            double yaw = Math.toDegrees(Math.atan2(d[1], d[0]));
            Evoker ev = resolveEvoker(c);
            int eid = ev != null ? ev.getId() : -1;
            int num = evokerNumber(eid);
            Vec3 o = evokerPos(ev, c, d);

            Double prev = eid != -1 ? lastYawByEvoker.put(eid, yaw) : null;
            rays.add(new Ray(o.x, o.y, o.z, d[0], d[1], yaw, eid, now));
            dirty = true;

            logStrike(now, yaw, o);

            if (chat.get()) {
                String delta = prev != null
                        ? String.format(Locale.US, " &7(Δ %+.2f)", Mth.wrapDegrees((float) (yaw - prev)))
                        : "";
                if (ev != null) {
                    info(String.format(Locale.US, "&d%s &7strike | angle &f%.2f°%s &7@ &fX %d Y %d Z %d",
                            evokerLabel(num), yaw, delta, Mth.floor(o.x), Mth.floor(o.y), Mth.floor(o.z)));
                } else {
                    info(String.format(Locale.US, "&d%s &7strike | angle &f%.2f°%s", evokerLabel(num), yaw, delta));
                }
            }
        }
    }

    private void ingestFang(EvokerFangs fang, long now) {
        double yaw = fang.getYRot();
        double fx = fang.getX(), fz = fang.getZ();

        for (Cast c : casts) {
            if (c.converted) continue;
            if (now - c.lastFangMs > BURST_GAP) continue;
            double[] dir = dir(c);
            if (dir == null) {
                if (Math.abs(Mth.wrapDegrees((float) (c.yawHint - yaw))) > 4.0) continue;
            } else {
                double perp = Math.abs((fx - c.cx) * dir[1] - (fz - c.cz) * dir[0]);
                double castYaw = Math.toDegrees(Math.atan2(dir[1], dir[0]));
                if (Math.abs(Mth.wrapDegrees((float) (castYaw - yaw))) > 6.0 || perp > 2.5) continue;
            }
            c.addFang(fx, fz);
            c.lastFangMs = now;
            c.yawHint = yaw;
            return;
        }

        Cast c = new Cast();
        c.addFang(fx, fz);
        c.lastFangMs = now;
        c.yawHint = yaw;
        casts.add(c);
    }

    private void reportEstimate(long now) {
        if (!dirty) return;
        dirty = false;
        if (mode.get() != Mode.LOCAL) return;

        List<Ray> use = new ArrayList<>();
        for (Ray r : rays) if (now - r.timeMs() <= LOCAL_WINDOW_MS) use.add(r);
        if (use.size() < LOCAL_RAYS) return;

        // Rays from (nearly) the same bearing can't intersect reliably —
        // there's no distance cap anymore, so warn instead of clamping.
        if (maxCrossingAngle(use) < PARALLEL_WARN_DEG) {
            if (now - lastParallelWarn >= PARALLEL_WARN_INTERVAL_MS) {
                lastParallelWarn = now;
                info("&crays are nearly parallel — no reliable fix. "
                        + "&7Cast from multiple locations (or use &fShared&7 mode with instances at different spots).");
            }
            return;
        }

        double[] sol = solveLeastSquares(use);
        if (sol == null) return;

        double sy = 0;
        for (Ray r : use) sy += r.oy();
        havePrediction = true;
        predX = sol[0];
        predY = Math.round(sy / use.size());
        predZ = sol[1];
    }

    /** Largest pairwise crossing angle (degrees) among the pooled rays. */
    private static double maxCrossingAngle(List<Ray> rs) {
        double best = 0;
        for (int i = 0; i < rs.size(); i++) {
            for (int j = i + 1; j < rs.size(); j++) {
                double dot = Mth.clamp(rs.get(i).dx() * rs.get(j).dx() + rs.get(i).dz() * rs.get(j).dz(), -1, 1);
                double ang = Math.toDegrees(Math.acos(Math.abs(dot))); // 0 = parallel/antiparallel
                best = Math.max(best, ang);
            }
        }
        return best;
    }

    private double[] solveLeastSquares(List<Ray> rs) {
        double x = 0, z = 0;
        boolean have = false;
        for (int iter = 0; iter < 3; iter++) {
            double m00 = 0, m01 = 0, m11 = 0, v0 = 0, v1 = 0;
            for (Ray r : rs) {
                double a0 = r.dz(), a1 = -r.dx();
                double bi = r.dz() * r.ox() - r.dx() * r.oz();
                double w = 1.0;
                if (have) {
                    double di2 = (x - r.ox()) * (x - r.ox()) + (z - r.oz()) * (z - r.oz());
                    w = 1.0 / Math.max(di2, 1.0);
                }
                m00 += w * a0 * a0; m01 += w * a0 * a1; m11 += w * a1 * a1;
                v0 += w * a0 * bi;  v1 += w * a1 * bi;
            }
            double det = m00 * m11 - m01 * m01;
            if (Math.abs(det) < 1e-9) return have ? new double[] { x, z } : null;
            x = (v0 * m11 - v1 * m01) / det;
            z = (m00 * v1 - m01 * v0) / det;
            have = true;
        }
        return new double[] { x, z };
    }

    /* ─── Evoker resolution & geometry ─── */

    private Evoker resolveEvoker(Cast c) {
        if (mc.level == null) return null;
        Evoker best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof Evoker ev)) continue;
            double da = e.position().distanceToSqr(c.ax, e.getY(), c.az);
            double db = e.position().distanceToSqr(c.bx, e.getY(), c.bz);
            double d = Math.min(da, db);
            if (d < bestD) { bestD = d; best = ev; }
        }
        return bestD <= 25.0 ? best : null;
    }

    private Vec3 evokerPos(Evoker ev, Cast c, double[] dir) {
        if (ev != null) return ev.position();
        double ta = c.ax * dir[0] + c.az * dir[1];
        double tb = c.bx * dir[0] + c.bz * dir[1];
        double nx = ta <= tb ? c.ax : c.bx;
        double nz = ta <= tb ? c.az : c.bz;
        return new Vec3(nx - dir[0] * 1.25, mc.player.getY(), nz - dir[1] * 1.25);
    }

    private double[] dir(Cast c) {
        double dx = c.bx - c.ax, dz = c.bz - c.az;
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 1.0e-3) return null;
        dx /= len; dz /= len;
        double rx = Math.cos(Math.toRadians(c.yawHint)), rz = Math.sin(Math.toRadians(c.yawHint));
        if (dx * rx + dz * rz < 0) { dx = -dx; dz = -dz; }
        return new double[] { dx, dz };
    }

    /* ─── Tracking.txt (written by the Python triangulator) ─── */
    // Radar removed from the GUI; readTracking/renderRadar kept commented out
    // below (with the settings up top) in case it comes back.

    // private void readTracking(long now) {
    //     if (mode.get() != Mode.SHARED || !radar.get() || trackingPath == null) return;
    //     if (now - lastTrackRead < 1000) return;
    //     lastTrackRead = now;
    //     try {
    //         if (!Files.exists(trackingPath)) return;
    //         List<RadarTarget> list = new ArrayList<>();
    //         for (String line : Files.readAllLines(trackingPath)) {
    //             line = line.trim();
    //             if (line.isEmpty() || line.startsWith("#")) continue;
    //             String[] p = line.split(",");
    //             if (p.length >= 3 && p[0].equals("player")) {
    //                 Double x = parse(p[1]), z = parse(p[2]);
    //                 if (x != null && z != null) list.add(new RadarTarget("Player", x, z, true));
    //             } else if (p.length >= 4 && p[0].equals("bot")) {
    //                 Double x = parse(p[2]), z = parse(p[3]);
    //                 if (x != null && z != null) list.add(new RadarTarget(p[1], x, z, false));
    //             }
    //         }
    //         radarTargets = list;
    //     } catch (Exception ignored) {}
    // }

    // private static Double parse(String s) {
    //     try { return Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return null; }
    // }

    /* ─── Render ─── */

    @Override
    public void onHud(GuiGraphicsExtractor graphics, float partialTick) {
        // renderRadar(graphics);
        renderBeacon(graphics);
    }

    // private void renderRadar(GuiGraphicsExtractor graphics) {
    //     if (mode.get() != Mode.SHARED || !radar.get() || mc.player == null) return;
    //     List<RadarTarget> targets = radarTargets;
    //     if (targets == null || targets.isEmpty()) return;
    //
    //     int r = 45;
    //     int cx = mc.getWindow().getGuiScaledWidth() - r - 16;
    //     int cy = mc.getWindow().getGuiScaledHeight() / 2;
    //
    //     // Background + N marker (north-up radar) + self at centre
    //     graphics.fill(cx - r - 2, cy - r - 2, cx + r + 2, cy + r + 2, 0x88000000);
    //     graphics.text(mc.font, "N", cx - 3, cy - r - 11, 0xFFAAAAAA, true);
    //     graphics.fill(cx - 1, cy - 1, cx + 2, cy + 2, 0xFFFFFFFF);
    //
    //     double px = mc.player.getX(), pz = mc.player.getZ();
    //     double range = radarRange.get();
    //
    //     for (RadarTarget t : targets) {
    //         double dx = t.x() - px, dz = t.z() - pz;
    //         double d = Math.hypot(dx, dz);
    //         if (!t.isPlayer() && d < 4) continue;   // that's us — skip our own bot blip
    //         double scale = d < 1e-6 ? 0 : (Math.min(d, range) / range) * r;
    //         int sx = cx + (int) Math.round(d < 1e-6 ? 0 : dx / d * scale);
    //         int sy = cy + (int) Math.round(d < 1e-6 ? 0 : dz / d * scale);
    //         int color = t.isPlayer() ? 0xFFFF5555 : 0xFF55AAFF;
    //         graphics.fill(sx - 2, sy - 2, sx + 3, sy + 3, color);
    //     }
    // }

    /**
     * The local-estimate beacon: a vertical line + ground cross at the predicted
     * position, projected to the HUD (E.V.T draws no world-space geometry).
     */
    private void renderBeacon(GuiGraphicsExtractor graphics) {
        if (mode.get() != Mode.LOCAL || !beacon.get() || !havePrediction || mc.level == null) return;
        Camera camera = mc.gameRenderer.mainCamera();
        Vec3 cam = camera.position();
        double dx = predX - cam.x, dz = predZ - cam.z;
        if (dx * dx + dz * dz > RENDER_GUARD * RENDER_GUARD) return;

        int color = 0xDCFF5555;
        double s = 1.5;
        line(graphics, camera, new Vec3(predX, predY - 32, predZ), new Vec3(predX, predY + 64, predZ), color);
        line(graphics, camera, new Vec3(predX - s, predY, predZ), new Vec3(predX + s, predY, predZ), color);
        line(graphics, camera, new Vec3(predX, predY, predZ - s), new Vec3(predX, predY, predZ + s), color);
    }

    /** Projects a world segment and draws it as a rotated 2px HUD quad. */
    private void line(GuiGraphicsExtractor graphics, Camera camera, Vec3 a, Vec3 b, int color) {
        Vector3f sa = Projection.worldToScreen(a.x, a.y, a.z, camera);
        Vector3f sb = Projection.worldToScreen(b.x, b.y, b.z, camera);
        if (sa == null || sb == null) return;

        float ddx = sb.x - sa.x, ddy = sb.y - sa.y;
        float len = (float) Math.sqrt(ddx * ddx + ddy * ddy);
        if (len < 0.5f) return;

        Matrix3x2fStack pose = graphics.pose();
        pose.pushMatrix();
        pose.translate(sa.x, sa.y);
        pose.rotate((float) Math.atan2(ddy, ddx));
        pose.scale(len, 1f);
        graphics.fill(0, -1, 1, 1, color);
        pose.popMatrix();
    }
}
