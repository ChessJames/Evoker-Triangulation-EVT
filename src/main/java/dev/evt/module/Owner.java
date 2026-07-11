package dev.evt.module;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.joml.Matrix3x2fStack;
import org.joml.Vector3f;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.evt.EVT;
import dev.evt.util.Chat;
import dev.evt.util.Projection;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.PlayerSkin;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.BreezeWindCharge;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Draws hackware-style owner nametags above thrown ender pearls, wind charges
 * and shot arrows.
 *
 * <p>Owner resolution, in order of trust:
 * <ol>
 * <li><b>Transfers</b> — inferred owner changes when a wind charge is deflected
 *     (by an arrow, another wind charge, a crystal/TNT/anchor explosion, or a
 *     punch). Uncertain inferences are flagged and shown with a {@code ?}.</li>
 * <li><b>Synced owner data</b> — the owner the server sent with the spawn.</li>
 * <li><b>Witnessing</b> — a freshly spawned, ownerless projectile moving away
 *     along a nearby player's line of sight is attributed to that player (a
 *     {@code /summon}ed projectile fails the velocity/look checks).</li>
 * <li><b>Sync</b> — owner info merged back from the master sync file the
 *     companion python script writes into the Evoker Triag folder.</li>
 * </ol>
 *
 * <p>Pearl owners persist per server; all owner records are appended to
 * {@code <gameDir>/evt/Evoker Triag/Owners.csv} so the python script can sync
 * entity UUIDs to player UUIDs across instances.
 */
public class Owner extends Module {

    private static final Minecraft mc = Minecraft.getInstance();

    private static final Identifier PEARL_ICON = Identifier.fromNamespaceAndPath("minecraft", "textures/item/ender_pearl.png");
    private static final Identifier WIND_ICON = Identifier.fromNamespaceAndPath("minecraft", "textures/item/wind_charge.png");
    private static final Identifier ARROW_ICON = Identifier.fromNamespaceAndPath("minecraft", "textures/item/arrow.png");
    private static final Identifier TNT_ICON = Identifier.fromNamespaceAndPath("minecraft", "textures/block/tnt_side.png");
    private static final Identifier CRYSTAL_ICON = Identifier.fromNamespaceAndPath("minecraft", "textures/item/end_crystal.png");

    private static final int TEXT_HEIGHT = 9;
    private static final int PADDING_H = 2;
    private static final int PADDING_V = 1;
    private static final int HEAD_SIZE = 8;
    private static final int HEAD_GAP = 2;
    private static final int ICON_SIZE = 8;
    private static final float ICON_SCALE = 1.5f;

    /* Witnessing: young + moving + aligned with the thrower's look. */
    private static final int WITNESS_MAX_AGE = 3;
    /** TNT/crystals don't move — allow the (possibly laggy) spawn to be seen later. */
    private static final int WITNESS_MAX_AGE_STATIC = 60;
    private static final double WITNESS_RANGE_SQ = 5.0 * 5.0;
    private static final double WITNESS_MIN_SPEED_SQ = 0.25;   // > 0.5 b/t — /summon spawns are still
    private static final double WITNESS_LOOK_DOT = 0.85;       // velocity ~parallel to the look vector
    /** How long after the local player's action packet a spawn may claim it (server RTT included). */
    private static final long SELF_ACTION_WINDOW_MS = 3000;
    /** How recently a remote player must have swung to count as "seen interacting". */
    private static final long SWING_WINDOW_MS = 600;
    /** Block interaction reach for placed TNT / crystals. */
    private static final double REACH_SQ = 5.5 * 5.5;
    /** Remote player must be facing the entity they interact with. */
    private static final double FACING_DOT = 0.90;
    /** TNT / crystals nearly always belong to somebody — nearest-player fallback range. */
    private static final double NEAREST_FALLBACK_SQ = 8.0 * 8.0;
    /** Blocks scanned around primed TNT for a dispenser that could have lit it. */
    private static final int DISPENSER_SCAN = 2;

    /* Deflection inference. */
    private static final double DEFLECT_MIN_SPEED_SQ = 0.0025; // 0.05 b/t
    private static final double DEFLECT_ANGLE_DOT = 0.866;     // > ~30° direction change
    private static final long VANISH_MAX_AGE_MS = 400;
    /** Direct projectile contact (arrow / pearl bouncing a wind charge off). */
    private static final double CONTACT_RANGE_SQ = 2.0 * 2.0;
    private static final double CAUSE_PLAYER_RANGE_SQ = 8.0 * 8.0;

    /*
     * Vanilla explosions knock back entities within 2 * explosion radius
     * (ServerExplosion inflates by the diameter). Radii from 26.2 code:
     * TNT 4.0, end crystal 6.0, wind charge 1.2, breeze wind charge 3.0.
     * +1 block of margin for client-side position lag.
     */
    private static final double BLAST_TNT_SQ = sq(4.0 * 2 + 1);       // 81
    private static final double BLAST_CRYSTAL_SQ = sq(6.0 * 2 + 1);   // 169
    private static final double BLAST_WIND_SQ = sq(1.2 * 2 + 1);
    private static final double BLAST_BREEZE_WIND_SQ = sq(3.0 * 2 + 1);
    private static final double BLAST_PEARL_SQ = sq(2.5);             // contact, not a blast

    private static double sq(double v) {
        return v * v;
    }

    /* ─── Settings ─── */

    private final Setting.Num minScale = add(new Setting.Num("Min Scale", "Minimum tag scale so tags stay readable at distance.", 0.2, 0.0, 5.0, 0.1, "x"));
    private final Setting.Bool background = add(new Setting.Bool("Background", "Dark backdrop behind the tag.", true));
    private final Setting.Bool vanillaMode = add(new Setting.Bool("Vanilla", "Doesn't let you see nametags through walls.", false));
    private final Setting.Bool showUnknown = add(new Setting.Bool("Show Unknown", "Show a tag even when the owner is unknown.", true));
    private final Setting.Bool witness = add(new Setting.Bool("Witness", "Attribute ownerless projectiles to the player who visibly threw them.", true));
    private final Setting.Bool transfers = add(new Setting.Bool("Track Transfers", "Track wind charge owner changes from arrows, pearls, other wind charges, crystal/TNT/anchor explosions and punches.", true));
    private final Setting.Color transferColor = add(new Setting.Color("Transfer Color", "Name color for owners acquired through a transfer.", 0x00FFFF).visible(transfers::get));
    private final Setting.Bool sync = add(new Setting.Bool("Sync", "Write owner info to the Evoker Triag folder and read the master sync back. Requires python script and multiple instances, check the github.", true));

    private final Setting.Group entities = add(new Setting.Group("Entities", "Which entities get owner tags.", false, true));
    private final Setting.Bool pearls = entities.add(new Setting.Bool("Pearls", "Thrown ender pearls.", true));
    private final Setting.Bool windCharges = entities.add(new Setting.Bool("Wind Charges", "Thrown wind charges.", true));
    private final Setting.Bool arrows = entities.add(new Setting.Bool("Arrows", "Arrows and tridents (stuck ones keep their tag).", true));
    private final Setting.Bool tnt = entities.add(new Setting.Bool("TNT", "Primed TNT (the igniter).", true));
    private final Setting.Bool crystals = entities.add(new Setting.Bool("Crystals", "End crystals (the placer).", true));

    private final Setting.Group colors = add(new Setting.Group("Colors", "Owner name color per entity type.", false, true));
    private final Setting.Color pearlColor = colors.add(new Setting.Color("Pearls", "Pearl owner name color.", 0x00C5B5));
    private final Setting.Color windColor = colors.add(new Setting.Color("Wind Charges", "Wind charge owner name color.", 0x8CD9D3));
    private final Setting.Color arrowColor = colors.add(new Setting.Color("Arrows", "Arrow owner name color.", 0xE0C48C));
    private final Setting.Color tntColor = colors.add(new Setting.Color("TNT", "TNT igniter name color.", 0xFF7070));
    private final Setting.Color crystalColor = colors.add(new Setting.Color("Crystals", "Crystal placer name color.", 0xDD77DD));

    private final Setting.Group esp = add(new Setting.Group("ESP", "Wireframe highlight around the selected entities. This could be considered cheating as you see entities through walls.", true, false));
    private final Setting.Num espWidth = esp.add(new Setting.Num("Line Width", "Outline thickness in pixels.", 1.0, 0.5, 3.0, 0.5, "px"));

    private final Setting.Bool showIcon = add(new Setting.Bool("Show Icon", "Entity icon on the tag.", true));
    private final Setting.Bool showFace = add(new Setting.Bool("Show Face", "Owner's face on the tag.", true));
    private final Setting.Bool pearlRemember = add(new Setting.Bool("Remember Pearls", "Persist pearl owners per server across relogs.", true));

    /* ─── State ─── */

    /**
     * An owner record. {@code guess} marks uncertain attribution (shown with a
     * "?"); {@code transferred} marks a deflection-inferred owner change, which
     * outranks the (stale) spawn owner the server keeps reporting.
     */
    record Owned(UUID uuid, String name, long seen, boolean guess, boolean transferred) {

        /**
         * Trust order: confirmed transfer > guessed transfer > spawn owner >
         * witness guess. A late-identified explosion cause (rank 3) therefore
         * overwrites the nearest-player fallback guess (rank 2) it may have
         * been beaten to by a tick.
         */
        int rank() {
            if (transferred) return guess ? 2 : 3;
            return guess ? 0 : 1;
        }

        static Owned better(Owned a, Owned b) {
            if (a == null) return b;
            if (b == null) return a;
            if (a.rank() != b.rank()) return a.rank() > b.rank() ? a : b;
            return b.seen() > a.seen() ? b : a;
        }
    }

    /** Live projectile → owner map (all types); pearls additionally persist. */
    private final Map<UUID, Owned> owners = new ConcurrentHashMap<>();

    private final Interactions interactions = new Interactions();
    private final Deflections deflections = new Deflections();
    private final SyncFolder syncFolder = new SyncFolder();

    public Owner() {
        super("Owner", "Nametags above pearls, wind charges and arrows showing who threw them.");
    }

    @Override
    protected void onDisable() {
        PearlMemory.flush();
        syncFolder.close();
        deflections.clear();
    }

    @Override
    public void onDisconnect() {
        PearlMemory.flush();
        PearlMemory.reset();
        syncFolder.close();
        deflections.clear();
        interactions.clear();
        owners.clear();
    }

    /* ─── Self action packets (wired up by EVT's Fabric callbacks) ─── */

    /** The local player used an item (the use packet is going out). */
    public void onSelfUseItem(Player player, InteractionHand hand) {
        if (!isEnabled()) return;
        ItemStack stack = player.getItemInHand(hand);
        if (stack.is(Items.WIND_CHARGE)) interactions.recordSelf("wind_charge");
        else if (stack.is(Items.ENDER_PEARL)) interactions.recordSelf("pearl");
        else if (stack.getItem() instanceof CrossbowItem) interactions.recordSelf("arrow");
    }

    /** The local player used an item on a block. */
    public void onSelfUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!isEnabled()) return;
        ItemStack stack = player.getItemInHand(hand);
        if (stack.is(Items.END_CRYSTAL)) {
            interactions.recordSelf("crystal");
        }
    }

    /**
     * {@code .set nearest windcharge <name>} — manually overwrite the owner of
     * the wind charge closest to the local player.
     */
    public void setNearestWindCharge(String playerName) {
        ClientLevel level = mc.level;
        if (!isEnabled() || level == null || mc.player == null) {
            Chat.send("&8[&7EVT&8] &cOwner module is off or no world loaded.");
            return;
        }

        AbstractWindCharge nearest = null;
        double nearestD = Double.MAX_VALUE;
        for (Entity e : level.entitiesForRendering()) {
            if (!(e instanceof AbstractWindCharge charge)) continue;
            double d = charge.position().distanceToSqr(mc.player.position());
            if (d < nearestD) {
                nearestD = d;
                nearest = charge;
            }
        }
        if (nearest == null) {
            Chat.send("&8[&7EVT&8] &cNo wind charge in range.");
            return;
        }

        // Online player's real UUID when available, offline-style UUID otherwise.
        UUID uuid;
        String name = playerName;
        PlayerInfo info = mc.getConnection() != null ? mc.getConnection().getPlayerInfo(playerName) : null;
        if (info != null) {
            uuid = info.getProfile().id();
            name = info.getProfile().name();
        } else {
            uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + playerName)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        // Manual set = highest trust; overwrites whatever was recorded before.
        Owned manual = new Owned(uuid, name, System.currentTimeMillis(), false, true);
        owners.put(nearest.getUUID(), manual);
        if (sync.get()) syncFolder.append("wind_charge", nearest.getUUID(), manual);

        Chat.send(String.format(java.util.Locale.ROOT,
                "&8[&7EVT&8] &fNearest wind charge (&7%.1f blocks&f) set to &b%s&f.",
                Math.sqrt(nearestD), name));
    }

    /** The local player attacked an entity (the attack packet is going out). */
    public void onSelfAttack(Player player, Entity target) {
        if (!isEnabled() || !transfers.get()) return;
        if (target instanceof AbstractWindCharge) {
            // Punching a wind charge deflects it — a certain self transfer.
            offer(target, new Owned(player.getUUID(), player.getName().getString(),
                    System.currentTimeMillis(), false, true));
        }
    }

    /* ─── Tracking ─── */

    @Override
    public void onTick() {
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) return;

        if (pearlRemember.get()) PearlMemory.tick(owners);
        if (sync.get()) syncFolder.tick();

        // Record swings BEFORE the spawn sweep: a same-tick swing + spawn must
        // match as a watched action, not fall through to the nearest player.
        interactions.tick(level);

        for (Entity entity : level.entitiesForRendering()) {
            if (!isTracked(entity)) continue;

            Entity spawnOwner = spawnOwnerOf(entity);
            if (spawnOwner != null) {
                offer(entity, new Owned(spawnOwner.getUUID(), spawnOwner.getName().getString(),
                        System.currentTimeMillis(), false, false));
            } else if (witness.get() && entity.tickCount <= witnessMaxAge(entity) && !owners.containsKey(entity.getUUID())) {
                Witnessed w = witnessOwner(level, entity);
                if (w != null) {
                    offer(entity, new Owned(w.uuid(), w.name(),
                            System.currentTimeMillis(), w.guess(), false));
                }
            }
        }

        if (transfers.get()) deflections.tick(level);

        if (owners.size() > 512) trim();
    }

    private boolean isTracked(Entity entity) {
        return entity instanceof ThrownEnderpearl
                || entity instanceof AbstractWindCharge
                || entity instanceof AbstractArrow
                || entity instanceof PrimedTnt
                || entity instanceof EndCrystal;
    }

    /** AbstractArrow#isInGround is protected in 26.2; a stopped arrow is a stuck arrow. */
    private boolean isStuck(AbstractArrow arrow) {
        return arrow.getDeltaMovement().lengthSqr() < 1.0e-6;
    }

    /** Records an owner if it beats what we already know, and logs it for sync. */
    private void offer(Entity entity, Owned incoming) {
        Owned prev = owners.get(entity.getUUID());
        Owned kept = Owned.better(prev, incoming);
        // Same owner at the same trust level = nothing new (the spawn owner is
        // re-observed every tick; don't spam the map or the sync log with it).
        if (prev != null && kept.uuid().equals(prev.uuid()) && kept.rank() == prev.rank()) return;
        owners.put(entity.getUUID(), kept);
        if (entity instanceof ThrownEnderpearl && pearlRemember.get()) PearlMemory.markDirty();
        if (sync.get()) syncFolder.append(entityType(entity), entity.getUUID(), kept);
    }

    private static String entityType(Entity entity) {
        if (entity instanceof ThrownEnderpearl) return "pearl";
        if (entity instanceof AbstractWindCharge) return "wind_charge";
        if (entity instanceof AbstractArrow) return "arrow";
        if (entity instanceof PrimedTnt) return "tnt";
        if (entity instanceof EndCrystal) return "crystal";
        return "other";
    }

    /** The owner the server synced with the entity, if any. */
    private static Entity spawnOwnerOf(Entity entity) {
        if (entity instanceof Projectile projectile) return projectile.getOwner();
        if (entity instanceof PrimedTnt tnt) return tnt.getOwner();
        return null;
    }

    private static int witnessMaxAge(Entity entity) {
        return entity instanceof PrimedTnt || entity instanceof EndCrystal
                ? WITNESS_MAX_AGE_STATIC
                : WITNESS_MAX_AGE;
    }

    private record Witnessed(UUID uuid, String name, boolean guess) {

        static Witnessed of(Player player, boolean guess) {
            return new Witnessed(player.getUUID(), player.getName().getString(), guess);
        }
    }

    /**
     * Two-tier witness.
     *
     * <p><b>Self</b>: attributed only when the local player actually SENT the
     * matching action packet (use-item / use-block / bow release) within the
     * last moments, plus a geometry sanity check. Walking next to an entity
     * never attributes it to you. Self attributions are certain, not guesses.
     *
     * <p><b>Others</b>: attributed only when the remote player was SEEN
     * interacting — swing animation and/or holding the matching item, facing
     * the right way, within range. These stay flagged as guesses.
     */
    private Witnessed witnessOwner(ClientLevel level, Entity entity) {
        String type = entityType(entity);
        Player self = mc.player;

        // ── TNT / crystals: the simple rule that works. A fresh one is just an
        //    entity that appeared — it belongs to the nearest player. Only a
        //    dispenser next to TNT rules a player out. ──
        if (entity instanceof PrimedTnt || entity instanceof EndCrystal) {
            if (entity instanceof PrimedTnt && nearDispenser(level, entity)) return null;
            Player nearest = nearestPlayerTo(level, entity, NEAREST_FALLBACK_SQ);
            return nearest != null ? Witnessed.of(nearest, true) : null;
        }

        // ── Self (projectiles): packet-gated ──
        if (self != null && interactions.selfActed(type) && selfGeometry(self, entity, type)) {
            return Witnessed.of(self, false);
        }

        Vec3 vel = entity.getDeltaMovement();
        if (vel.lengthSqr() < WITNESS_MIN_SPEED_SQ) return null;
        Vec3 dir = vel.normalize();

        Player best = null;
        double bestD = WITNESS_RANGE_SQ;
        for (Player player : level.players()) {
            if (player == self) continue; // self only ever via packets
            double d = player.getEyePosition().distanceToSqr(entity.position());
            if (d >= bestD) continue;
            if (dir.dot(player.getLookAngle()) < WITNESS_LOOK_DOT) continue;
            if (!interactions.holdsFor(player, type) && !interactions.swungRecently(player)) continue;
            bestD = d;
            best = player;
        }
        return best != null ? Witnessed.of(best, true) : null;
    }

    private static Player nearestPlayerTo(ClientLevel level, Entity entity, double maxDistSq) {
        Player nearest = null;
        double nearestD = maxDistSq;
        for (Player player : level.players()) {
            double d = player.position().distanceToSqr(entity.position());
            if (d < nearestD) {
                nearestD = d;
                nearest = player;
            }
        }
        return nearest;
    }

    /** Sanity check tying a self action to this specific spawn. */
    private boolean selfGeometry(Player self, Entity entity, String type) {
        if (entity instanceof PrimedTnt || entity instanceof EndCrystal) {
            return self.getEyePosition().distanceToSqr(entity.position()) <= REACH_SQ;
        }
        Vec3 vel = entity.getDeltaMovement();
        if (vel.lengthSqr() < WITNESS_MIN_SPEED_SQ) return false;
        return self.getEyePosition().distanceToSqr(entity.position()) <= WITNESS_RANGE_SQ
                && vel.normalize().dot(self.getLookAngle()) >= WITNESS_LOOK_DOT;
    }

    /** Is there a dispenser within a couple of blocks that could have primed this TNT? */
    private static boolean nearDispenser(ClientLevel level, Entity entity) {
        BlockPos center = entity.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(
                center.offset(-DISPENSER_SCAN, -DISPENSER_SCAN, -DISPENSER_SCAN),
                center.offset(DISPENSER_SCAN, DISPENSER_SCAN, DISPENSER_SCAN))) {
            if (level.getBlockState(pos).is(Blocks.DISPENSER)) return true;
        }
        return false;
    }

    private static boolean facing(Player player, Vec3 target) {
        Vec3 toTarget = target.subtract(player.getEyePosition());
        double len = toTarget.length();
        if (len < 0.5) return true; // basically inside it
        return toTarget.scale(1 / len).dot(player.getLookAngle()) >= FACING_DOT;
    }

    /**
     * Drops the oldest records, but never one whose entity still exists — a
     * stuck arrow keeps its owner until the entity itself despawns.
     */
    private void trim() {
        Set<UUID> alive = new HashSet<>();
        if (mc.level != null) {
            for (Entity entity : mc.level.entitiesForRendering()) {
                if (isTracked(entity)) alive.add(entity.getUUID());
            }
        }
        List<Map.Entry<UUID, Owned>> entries = new ArrayList<>(owners.entrySet());
        entries.sort(Comparator.comparingLong(e -> e.getValue().seen()));
        int toRemove = entries.size() - 384;
        for (Map.Entry<UUID, Owned> entry : entries) {
            if (toRemove <= 0) break;
            if (alive.contains(entry.getKey())) continue;
            owners.remove(entry.getKey());
            toRemove--;
        }
    }

    /* Used by render + deflection cause resolution. */
    private Owned resolveOwned(Entity entity) {
        Owned cached = owners.get(entity.getUUID());
        if (cached != null) return cached;
        Entity o = spawnOwnerOf(entity);
        if (o != null) {
            return new Owned(o.getUUID(), o.getName().getString(), System.currentTimeMillis(), false, false);
        }
        return null;
    }

    /* ═══ Interaction watching ═══ */

    /**
     * Tracks what we can actually verify: the local player's outgoing action
     * packets (via Fabric's interaction callbacks + bow-release detection),
     * and remote players' visible swings and held items.
     */
    private final class Interactions {

        /** self action type → time it was sent. */
        private final Map<String, Long> selfActions = new HashMap<>();
        /** remote player → last visible swing. */
        private final Map<UUID, Long> swings = new HashMap<>();
        private boolean selfDrawing;

        void clear() {
            selfActions.clear();
            swings.clear();
            selfDrawing = false;
        }

        void recordSelf(String type) {
            selfActions.put(type, System.currentTimeMillis());
        }

        boolean selfActed(String type) {
            Long t = selfActions.get(type);
            return t != null && System.currentTimeMillis() - t <= SELF_ACTION_WINDOW_MS;
        }

        void tick(ClientLevel level) {
            long now = System.currentTimeMillis();

            // Watch every player's swings (the animation is server-synced).
            for (Player player : level.players()) {
                if (player != mc.player && player.swinging) swings.put(player.getUUID(), now);
            }
            swings.values().removeIf(t -> now - t > 5000);

            // Self bow / trident release: the release packet has no callback,
            // so detect the stop-using edge.
            Player self = mc.player;
            if (self != null) {
                boolean drawing = self.isUsingItem()
                        && (self.getUseItem().getItem() instanceof BowItem
                                || self.getUseItem().getItem() instanceof TridentItem);
                if (selfDrawing && !drawing) recordSelf("arrow");
                selfDrawing = drawing;
            }
        }

        boolean swungRecently(Player player) {
            Long t = swings.get(player.getUUID());
            return t != null && System.currentTimeMillis() - t <= SWING_WINDOW_MS;
        }

        /** Is the player visibly holding something that produces this entity type? */
        boolean holdsFor(Player player, String type) {
            return holdsFor(player.getMainHandItem(), type) || holdsFor(player.getOffhandItem(), type);
        }

        private boolean holdsFor(ItemStack stack, String type) {
            return switch (type) {
                case "pearl" -> stack.is(Items.ENDER_PEARL);
                case "wind_charge" -> stack.is(Items.WIND_CHARGE);
                case "crystal" -> stack.is(Items.END_CRYSTAL);
                case "tnt" -> stack.is(Items.FLINT_AND_STEEL) || stack.is(Items.FIRE_CHARGE);
                case "arrow" -> stack.getItem() instanceof BowItem
                        || stack.getItem() instanceof CrossbowItem
                        || stack.getItem() instanceof TridentItem;
                default -> false;
            };
        }
    }

    /* ═══ Wind charge owner-transfer inference ═══ */

    /**
     * Watches every wind charge's velocity. A wind charge flies straight, so a
     * sharp direction (or dead-stop → moving) change means something deflected
     * it. The cause is guessed from what's nearby at that moment:
     * an arrow, a wind charge that just detonated, a crystal or TNT that just
     * vanished (explosion), or — failing those — the closest player (punch /
     * respawn anchor).
     */
    private final class Deflections {

        /** A tracked cause source. {@code blastSq} is its entity-affecting range². */
        private record Candidate(String type, Vec3 pos, double blastSq, Owned owner,
                                 UUID nearPlayer, String nearPlayerName) {}

        private record Vanished(String type, Vec3 pos, double blastSq, Owned owner,
                                UUID nearPlayer, String nearPlayerName, long at) {}

        private final Map<Integer, Vec3> lastPos = new HashMap<>();
        private final Map<Integer, Vec3> lastVel = new HashMap<>();
        private final Map<Integer, Candidate> candidates = new HashMap<>();
        private final Deque<Vanished> vanished = new ArrayDeque<>();

        void clear() {
            lastPos.clear();
            lastVel.clear();
            candidates.clear();
            vanished.clear();
        }

        void tick(ClientLevel level) {
            long now = System.currentTimeMillis();

            // 1. Track cause sources (crystals, TNT, wind charges, pearls) and detect vanishes.
            Set<Integer> present = new HashSet<>();
            for (Entity e : level.entitiesForRendering()) {
                double blastSq = blastRangeSq(e);
                if (blastSq <= 0) continue;
                present.add(e.getId());
                // The stand-in for an ownerless source (e.g. who set a crystal
                // off) must have been SEEN interacting with it — swinging while
                // facing it — not merely standing nearby.
                Player near = watchedInteractor(level, e.position(), CAUSE_PLAYER_RANGE_SQ);
                candidates.put(e.getId(), new Candidate(causeType(e), e.position(), blastSq, causeOwner(e),
                        near != null ? near.getUUID() : null,
                        near != null ? near.getName().getString() : null));
            }
            Iterator<Map.Entry<Integer, Candidate>> it = candidates.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Integer, Candidate> entry = it.next();
                if (present.contains(entry.getKey())) continue;
                Candidate c = entry.getValue();
                Vanished v = new Vanished(c.type(), c.pos(), c.blastSq(), c.owner(),
                        c.nearPlayer(), c.nearPlayerName(), now);
                vanished.addLast(v);
                it.remove();
                // The explosion affects everything in its blast range — transfer
                // the owner to every wind charge inside it right now, no velocity
                // heuristics (client interpolation smears the knockback and made
                // deflection-based detection unreliable).
                blastTransfer(level, v, now);
            }
            while (!vanished.isEmpty() && now - vanished.peekFirst().at() > VANISH_MAX_AGE_MS) {
                vanished.removeFirst();
            }
            while (vanished.size() > 32) vanished.removeFirst();

            // 2. Watch wind charge velocities for deflections.
            Set<Integer> liveCharges = new HashSet<>();
            for (Entity e : level.entitiesForRendering()) {
                if (!(e instanceof AbstractWindCharge charge)) continue;
                liveCharges.add(charge.getId());
                Vec3 pos = charge.position();
                Vec3 prevPos = lastPos.put(charge.getId(), pos);
                if (prevPos == null) continue;
                Vec3 vel = pos.subtract(prevPos);
                Vec3 prevVel = lastVel.put(charge.getId(), vel);
                if (prevVel == null) continue;

                boolean turned = prevVel.lengthSqr() > DEFLECT_MIN_SPEED_SQ
                        && vel.lengthSqr() > DEFLECT_MIN_SPEED_SQ
                        && prevVel.normalize().dot(vel.normalize()) < DEFLECT_ANGLE_DOT;
                // Client interpolation shows knockback gradually, so the first
                // tick of movement on a still charge can be tiny — trigger low.
                boolean kicked = prevVel.lengthSqr() <= DEFLECT_MIN_SPEED_SQ
                        && vel.lengthSqr() > 0.001;
                if (turned || kicked) {
                    Owned cause = findCause(level, pos, now);
                    if (cause != null) offer(charge, cause);
                }
            }
            lastPos.keySet().retainAll(liveCharges);
            lastVel.keySet().retainAll(liveCharges);
        }

        /** Entity-affecting range² of this source, or 0 when it isn't a cause we track. */
        private double blastRangeSq(Entity e) {
            if (e instanceof EndCrystal) return BLAST_CRYSTAL_SQ;
            if (e instanceof PrimedTnt) return BLAST_TNT_SQ;
            if (e instanceof ThrownEnderpearl) return BLAST_PEARL_SQ;
            if (e instanceof AbstractWindCharge) {
                // Breeze charges blow up with radius 3.0, player charges 1.2.
                return e instanceof BreezeWindCharge ? BLAST_BREEZE_WIND_SQ : BLAST_WIND_SQ;
            }
            return 0;
        }

        private String causeType(Entity e) {
            if (e instanceof EndCrystal) return "crystal";
            if (e instanceof PrimedTnt) return "tnt";
            if (e instanceof ThrownEnderpearl) return "pearl";
            return "wind_charge";
        }

        private Owned causeOwner(Entity e) {
            // Includes synced, witnessed and transferred owners; crystals have no
            // synced owner but may carry a witnessed placer. When this is null,
            // the near-player-at-explosion guess covers it.
            return resolveOwned(e);
        }

        /** Owner transfer derived from a vanished source (null when it knows nothing). */
        private Owned transferFrom(Vanished v, long now) {
            if (v.owner() != null) {
                return new Owned(v.owner().uuid(), v.owner().name(), now, v.owner().guess(), true);
            }
            if (v.nearPlayer() != null) {
                // crystal / unowned TNT: whoever stood closest probably set it off
                return new Owned(v.nearPlayer(), v.nearPlayerName(), now, true, true);
            }
            return null;
        }

        /** A source just blew up — transfer its owner to every wind charge in the blast. */
        private void blastTransfer(ClientLevel level, Vanished v, long now) {
            Owned cause = transferFrom(v, now);
            if (cause == null) return;
            for (Entity e : level.entitiesForRendering()) {
                if (!(e instanceof AbstractWindCharge charge)) continue;
                if (v.pos().distanceToSqr(charge.position()) > v.blastSq()) continue;
                offer(charge, cause); // rank decides whether it overwrites
            }
        }

        private Owned findCause(ClientLevel level, Vec3 pos, long now) {
            // a) a projectile in contact right now (arrow or pearl bouncing it)
            Owned contact = null;
            double contactD = CONTACT_RANGE_SQ;
            for (Entity e : level.entitiesForRendering()) {
                boolean projectile = (e instanceof AbstractArrow arrow && !isStuck(arrow))
                        || e instanceof ThrownEnderpearl;
                if (!projectile) continue;
                double d = e.position().distanceToSqr(pos);
                if (d >= contactD) continue;
                Owned o = resolveOwned(e);
                if (o != null) {
                    contactD = d;
                    contact = new Owned(o.uuid(), o.name(), now, o.guess(), true);
                }
            }
            if (contact != null) return contact;

            // b) something that just blew up within ITS OWN blast range — sources
            //    that actually know their owner beat nearest-player stand-ins.
            Vanished best = null;
            double bestD = Double.MAX_VALUE;
            boolean bestKnowsOwner = false;
            for (Vanished v : vanished) {
                double d = v.pos().distanceToSqr(pos);
                if (d > v.blastSq()) continue;
                boolean knowsOwner = v.owner() != null;
                if (best == null || (knowsOwner && !bestKnowsOwner)
                        || (knowsOwner == bestKnowsOwner && d < bestD)) {
                    best = v;
                    bestD = d;
                    bestKnowsOwner = knowsOwner;
                }
            }
            if (best != null) {
                Owned cause = transferFrom(best, now);
                if (cause != null) return cause;
            }

            // c) fallback: a punch we watched happen. Proximity alone never
            //    attributes — the player must have swung while facing the
            //    charge, in melee reach. (A self punch is handled precisely
            //    through the attack packet in onSelfAttack.)
            Player puncher = watchedInteractor(level, pos, 4.5 * 4.5);
            if (puncher != null) {
                return new Owned(puncher.getUUID(), puncher.getName().getString(), now, true, true);
            }
            return null;
        }

        /** The closest remote player recently seen swinging while facing {@code pos}. */
        private Player watchedInteractor(ClientLevel level, Vec3 pos, double maxDistSq) {
            Player best = null;
            double bestD = maxDistSq;
            for (Player player : level.players()) {
                if (player == mc.player) continue; // self only ever via packets
                double d = player.getEyePosition().distanceToSqr(pos);
                if (d >= bestD) continue;
                if (!interactions.swungRecently(player)) continue;
                if (!facing(player, pos)) continue;
                bestD = d;
                best = player;
            }
            return best;
        }
    }

    /* ─── Rendering ─── */

    @Override
    public void onHud(GuiGraphicsExtractor graphics, float partialTick) {
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) return;

        Camera camera = mc.gameRenderer.mainCamera();
        Font font = mc.font;

        // Farthest first so nearby tags draw on top.
        List<Entity> targets = new ArrayList<>();
        for (Entity entity : level.entitiesForRendering()) {
            if (isTracked(entity)) targets.add(entity);
        }
        targets.sort((a, b) -> Double.compare(
                b.distanceToSqr(camera.position()), a.distanceToSqr(camera.position())));

        for (Entity entity : targets) {
            Identifier icon;
            int color;
            if (entity instanceof ThrownEnderpearl) {
                if (!pearls.get()) continue;
                icon = PEARL_ICON;
                color = pearlColor.rgb();
            } else if (entity instanceof AbstractWindCharge) {
                if (!windCharges.get()) continue;
                icon = WIND_ICON;
                color = windColor.rgb();
            } else if (entity instanceof PrimedTnt) {
                if (!tnt.get()) continue;
                icon = TNT_ICON;
                color = tntColor.rgb();
            } else if (entity instanceof EndCrystal) {
                if (!crystals.get()) continue;
                icon = CRYSTAL_ICON;
                color = crystalColor.rgb();
            } else {
                if (!arrows.get()) continue;
                // Stuck arrows keep rendering — the owner stays until the entity despawns.
                icon = ARROW_ICON;
                color = arrowColor.rgb();
            }
            if (esp.get()) renderEsp(graphics, camera, partialTick, entity, color);
            renderTag(graphics, font, camera, partialTick, entity, icon, color, showIcon.get(), showFace.get());
        }
    }

    private void renderTag(GuiGraphicsExtractor graphics, Font font, Camera camera, float partialTick,
                           Entity entity, Identifier icon, int colorRgb, boolean showIcon, boolean showFace) {
        double x = entity.xOld + (entity.getX() - entity.xOld) * partialTick;
        double y = entity.yOld + (entity.getY() - entity.yOld) * partialTick;
        double z = entity.zOld + (entity.getZ() - entity.zOld) * partialTick;

        Vec3 anchor = new Vec3(x, y + entity.getBbHeight() + 0.3, z);
        Vector3f screen = Projection.worldToScreen(anchor.x, anchor.y, anchor.z, camera);
        if (screen == null || !onScreen(screen)) return;

        // Vanilla mode: tags don't show through walls.
        if (vanillaMode.get() && occluded(camera, anchor)) return;

        float scale = Projection.nameplateScale(-screen.z, minScale.floatValue());

        Owned owned = resolveOwned(entity);
        if (owned == null && !showUnknown.get()) return;
        String name = owned != null ? owned.name() : "Unknown";
        // Transferred owners render in the transfer color instead of the type color.
        if (owned != null && owned.transferred()) colorRgb = transferColor.rgb();
        PlayerSkin faceSkin = showFace && owned != null ? skinFor(owned.uuid()) : null;

        boolean face = faceSkin != null;
        int iconWidth = showIcon ? (int) (ICON_SIZE * ICON_SCALE) : 0;
        int faceWidth = face ? HEAD_SIZE + HEAD_GAP : 0;
        int textWidth = font.width(name);
        int totalWidth = iconWidth + faceWidth + textWidth + PADDING_H * 2;
        int totalHeight = TEXT_HEIGHT + PADDING_V * 2;

        Matrix3x2fStack pose = graphics.pose();
        pose.pushMatrix();
        pose.translate(screen.x, screen.y);
        pose.scale(scale, scale);

        int drawX = -totalWidth / 2;
        int drawY = -totalHeight - 4;

        if (background.get()) {
            graphics.fill(drawX, drawY, drawX + totalWidth, drawY + totalHeight, 0x80000000);
        }

        int cx = drawX + PADDING_H;
        int cy = drawY + PADDING_V;

        if (showIcon) {
            int iconCenterX = cx + ICON_SIZE / 2;
            int iconCenterY = drawY + totalHeight / 2;
            pose.pushMatrix();
            pose.translate(iconCenterX, iconCenterY);
            pose.scale(ICON_SCALE, ICON_SCALE);
            graphics.blit(RenderPipelines.GUI_TEXTURED, icon,
                    -ICON_SIZE / 2, -ICON_SIZE / 2, 0f, 0f,
                    ICON_SIZE, ICON_SIZE, ICON_SIZE, ICON_SIZE);
            pose.popMatrix();
            cx += iconWidth;
        }

        if (face) {
            pose.pushMatrix();
            pose.translate(0, 0.5f);
            PlayerFaceExtractor.extractRenderState(graphics, faceSkin, cx, cy, HEAD_SIZE);
            pose.popMatrix();
            cx += HEAD_SIZE + HEAD_GAP;
        }

        pose.pushMatrix();
        pose.translate(0, -0.5f);
        graphics.text(font, name, cx, cy + 1, colorRgb | 0xFF000000, true);
        pose.popMatrix();

        pose.popMatrix();
    }

    /* ─── ESP: projected wireframe box around the entity ─── */

    private void renderEsp(GuiGraphicsExtractor graphics, Camera camera, float partialTick, Entity entity, int colorRgb) {
        Owned owned = owners.get(entity.getUUID());
        if (owned != null && owned.transferred()) colorRgb = transferColor.rgb();
        int color = colorRgb | 0xFF000000;

        // Bounding box at the interpolated render position.
        double dx = entity.xOld + (entity.getX() - entity.xOld) * partialTick - entity.getX();
        double dy = entity.yOld + (entity.getY() - entity.yOld) * partialTick - entity.getY();
        double dz = entity.zOld + (entity.getZ() - entity.zOld) * partialTick - entity.getZ();
        AABB bb = entity.getBoundingBox().move(dx, dy, dz);

        Vector3f[] corners = new Vector3f[8];
        for (int i = 0; i < 8; i++) {
            double x = (i & 1) == 0 ? bb.minX : bb.maxX;
            double y = (i & 2) == 0 ? bb.minY : bb.maxY;
            double z = (i & 4) == 0 ? bb.minZ : bb.maxZ;
            corners[i] = Projection.worldToScreen(x, y, z, camera);
            if (corners[i] == null) return; // a corner behind the camera — skip
        }

        float width = espWidth.floatValue();
        // 12 box edges: 4 along each axis (x: bit 1, y: bit 2, z: bit 4).
        for (int i = 0; i < 8; i++) {
            if ((i & 1) == 0) line2d(graphics, corners[i], corners[i | 1], color, width);
            if ((i & 2) == 0) line2d(graphics, corners[i], corners[i | 2], color, width);
            if ((i & 4) == 0) line2d(graphics, corners[i], corners[i | 4], color, width);
        }
    }

    /** Draws a screen-space line as a rotated quad. */
    private void line2d(GuiGraphicsExtractor graphics, Vector3f a, Vector3f b, int color, float width) {
        float dx = b.x - a.x, dy = b.y - a.y;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len < 0.01f) return;

        Matrix3x2fStack pose = graphics.pose();
        pose.pushMatrix();
        pose.translate(a.x, a.y);
        pose.rotate((float) Math.atan2(dy, dx));
        pose.translate(0, -width / 2f);
        pose.scale(len, width);
        graphics.fill(0, 0, 1, 1, color);
        pose.popMatrix();
    }

    private PlayerSkin skinFor(UUID ownerUuid) {
        if (ownerUuid == null || mc.getConnection() == null) return null;
        PlayerInfo info = mc.getConnection().getPlayerInfo(ownerUuid);
        return info != null ? info.getSkin() : null;
    }

    /** Is the line of sight from the camera to the tag anchor blocked by blocks? */
    private boolean occluded(Camera camera, Vec3 target) {
        if (mc.level == null || mc.player == null) return false;
        ClipContext ctx = new ClipContext(camera.position(), target,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player);
        return mc.level.clip(ctx).getType() == HitResult.Type.BLOCK;
    }

    private boolean onScreen(Vector3f screen) {
        int w = mc.getWindow().getGuiScaledWidth();
        int h = mc.getWindow().getGuiScaledHeight();
        float margin = Math.max(w, h);
        return screen.x >= -margin && screen.x <= w + margin
                && screen.y >= -margin && screen.y <= h + margin;
    }

    /* ═══ Evoker Triag sync folder (Owners.csv out, OwnersSync.csv in) ═══ */

    /**
     * Every accepted owner record is appended to {@code Owners.csv} in the
     * Evoker Triag folder. The companion python script merges the file from
     * every instance and writes {@code OwnersSync.csv} back as a master sync,
     * which is polled here — so all instances learn who owns which wind charge
     * (or pearl, or arrow) even if only one of them saw the throw.
     */
    private final class SyncFolder {

        private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
        private static final long READ_INTERVAL_MS = 1000;

        private BufferedWriter writer;
        private Path syncPath;
        private long lastRead;
        private boolean failed;

        private Path dir() {
            return mc.gameDirectory.toPath().resolve("evt").resolve("Evoker Triag");
        }

        private boolean open() {
            if (writer != null) return true;
            if (failed) return false;
            try {
                Path dir = dir();
                Files.createDirectories(dir);
                syncPath = dir.resolve("OwnersSync.csv");
                Path out = dir.resolve("Owners.csv");
                boolean fresh = !Files.exists(out) || Files.size(out) == 0;
                writer = Files.newBufferedWriter(out, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                if (fresh) {
                    writer.write("# timestamp_ms,iso_local,entity_type,entity_uuid,owner_uuid,owner_name,flags");
                    writer.newLine();
                    writer.flush();
                }
                return true;
            } catch (IOException e) {
                EVT.LOGGER.warn("Failed to open Owners.csv", e);
                failed = true;
                return false;
            }
        }

        void close() {
            if (writer != null) {
                try { writer.flush(); writer.close(); } catch (IOException ignored) {}
                writer = null;
            }
            failed = false;
            lastRead = 0;
        }

        void append(String type, UUID entityUuid, Owned owned) {
            if (!open()) return;
            try {
                String flags = (owned.transferred() ? "transfer" : "")
                        + (owned.guess() ? (owned.transferred() ? "|guess" : "guess") : "");
                writer.write(owned.seen() + "," + LocalDateTime.now().format(ISO) + "," + type + ","
                        + entityUuid + "," + owned.uuid() + ","
                        + owned.name().replace(",", ";") + "," + flags);
                writer.newLine();
                writer.flush();
            } catch (IOException e) {
                EVT.LOGGER.warn("Owners.csv write failed", e);
            }
        }

        /** Polls the master sync the python script writes and merges it in. */
        void tick() {
            if (!open()) return;
            long now = System.currentTimeMillis();
            if (now - lastRead < READ_INTERVAL_MS) return;
            lastRead = now;
            try {
                if (syncPath == null || !Files.exists(syncPath)) return;
                for (String line : Files.readAllLines(syncPath)) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    String[] p = line.split(",");
                    if (p.length < 7) continue;
                    try {
                        long seen = Long.parseLong(p[0].trim());
                        UUID entityUuid = UUID.fromString(p[3].trim());
                        UUID ownerUuid = UUID.fromString(p[4].trim());
                        String name = p[5].trim();
                        String flags = p[6].trim();
                        Owned incoming = new Owned(ownerUuid, name, seen,
                                flags.contains("guess"), flags.contains("transfer"));
                        owners.merge(entityUuid, incoming, Owned::better);
                    } catch (IllegalArgumentException ignored) {}
                }
            } catch (IOException e) {
                EVT.LOGGER.warn("OwnersSync.csv read failed", e);
            }
        }
    }

    /* === Pearl owner persistence (config/evt-pearls.json, per server) === */

    private static final class PearlMemory {

        private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
        private static final long SAVE_INTERVAL_MS = 30_000;
        private static final int LIMIT = 200;

        /** pearl uuid → owner, for the current server only. */
        private static final Map<UUID, Owned> saved = new HashMap<>();
        private static String serverKey = "";
        private static boolean dirty;
        private static long lastSave;

        static void markDirty() {
            dirty = true;
        }

        static void reset() {
            saved.clear();
            serverKey = "";
            dirty = false;
        }

        /** Detects server changes, loads saved owners into the live map, throttled saves. */
        static void tick(Map<UUID, Owned> live) {
            String key = currentServerKey();
            if (key == null) return;
            if (!key.equals(serverKey)) {
                serverKey = key;
                saved.clear();
                load(key);
                for (Map.Entry<UUID, Owned> e : saved.entrySet()) {
                    live.merge(e.getKey(), e.getValue(), Owned::better);
                }
            }
            // Mirror live pearl owners into the saved set.
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                for (Entity entity : mc.level.entitiesForRendering()) {
                    if (!(entity instanceof ThrownEnderpearl)) continue;
                    Owned owned = live.get(entity.getUUID());
                    if (owned != null && !owned.equals(saved.put(entity.getUUID(), owned))) dirty = true;
                }
            }
            if (dirty && System.currentTimeMillis() - lastSave >= SAVE_INTERVAL_MS) save();
        }

        static void flush() {
            if (dirty && !serverKey.isEmpty()) save();
        }

        private static String currentServerKey() {
            Minecraft mc = Minecraft.getInstance();
            if (mc.getCurrentServer() != null) return mc.getCurrentServer().ip;
            if (mc.hasSingleplayerServer()) return "singleplayer";
            return null;
        }

        private static Path file() {
            return FabricLoader.getInstance().getConfigDir().resolve("evt-pearls.json");
        }

        private static void load(String key) {
            try {
                Path path = file();
                if (!Files.exists(path)) return;
                JsonObject root = GSON.fromJson(Files.readString(path), JsonObject.class);
                if (root == null || !(root.get(key) instanceof JsonArray list)) return;
                for (var el : list) {
                    if (!(el instanceof JsonObject o)) continue;
                    try {
                        boolean guess = o.has("guess") && o.get("guess").getAsBoolean();
                        boolean transferred = o.has("transfer") && o.get("transfer").getAsBoolean();
                        saved.put(UUID.fromString(o.get("pearl").getAsString()), new Owned(
                                UUID.fromString(o.get("owner").getAsString()),
                                o.get("name").getAsString(),
                                o.get("seen").getAsLong(),
                                guess, transferred));
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                EVT.LOGGER.warn("Failed to load pearl owners", e);
            }
        }

        private static void save() {
            dirty = false;
            lastSave = System.currentTimeMillis();
            try {
                Path path = file();
                JsonObject root = null;
                if (Files.exists(path)) {
                    try {
                        root = GSON.fromJson(Files.readString(path), JsonObject.class);
                    } catch (Exception ignored) {}
                }
                if (root == null) root = new JsonObject();

                List<Map.Entry<UUID, Owned>> entries = new ArrayList<>(saved.entrySet());
                entries.sort(Comparator.comparingLong(e -> -e.getValue().seen()));
                JsonArray list = new JsonArray();
                for (int i = 0; i < Math.min(entries.size(), LIMIT); i++) {
                    Map.Entry<UUID, Owned> e = entries.get(i);
                    JsonObject o = new JsonObject();
                    o.addProperty("pearl", e.getKey().toString());
                    o.addProperty("owner", e.getValue().uuid().toString());
                    o.addProperty("name", e.getValue().name());
                    o.addProperty("seen", e.getValue().seen());
                    if (e.getValue().guess()) o.addProperty("guess", true);
                    if (e.getValue().transferred()) o.addProperty("transfer", true);
                    list.add(o);
                }
                root.add(serverKey, list);
                Files.writeString(file(), GSON.toJson(root));
            } catch (Exception e) {
                EVT.LOGGER.warn("Failed to save pearl owners", e);
            }
        }
    }
}
