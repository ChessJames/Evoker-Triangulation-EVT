package dev.evt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import dev.evt.module.Module;
import dev.evt.module.Setting;
import net.fabricmc.loader.api.FabricLoader;

/**
 * The whole mod persists to one JSON file: {@code config/evt.json}.
 * Layout: panel position + one block per module (enabled, bind, gui state,
 * and a flat "Group.Child" path → value map for settings).
 */
public final class Config {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long SAVE_DELAY_MS = 1500;

    private static boolean dirty;
    private static long dirtyAt;
    private static boolean loading;

    /** Panel state owned by the GUI, persisted here. */
    public static int panelX = 10;
    public static int panelY = 10;

    private Config() {}

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("evt.json");
    }

    /* ─── Dirty tracking ─── */

    /** Called from Setting.set(); write-behind so slider drags don't hammer the disk. */
    public static void markDirty() {
        if (loading) return;
        if (!dirty) dirtyAt = System.currentTimeMillis();
        dirty = true;
    }

    /** An important state change (toggle, gui close): save on the next tick. */
    public static void saveSoon() {
        if (loading) return;
        dirty = true;
        dirtyAt = 0;
    }

    /** Ticked by EVT; flushes a pending save once the delay has passed. */
    public static void tick() {
        if (dirty && System.currentTimeMillis() - dirtyAt >= SAVE_DELAY_MS) save();
    }

    /* ─── Save ─── */

    public static void save() {
        dirty = false;
        JsonObject root = new JsonObject();

        JsonObject panel = new JsonObject();
        panel.addProperty("x", panelX);
        panel.addProperty("y", panelY);
        root.add("panel", panel);

        JsonObject modules = new JsonObject();
        for (Module m : EVT.MODULES) {
            JsonObject mo = new JsonObject();
            mo.addProperty("enabled", m.isEnabled());
            if (m.bind.bound()) mo.addProperty("bind", m.bind.get());
            if (m.isGuiExpanded()) mo.addProperty("expanded", true);
            if (!m.expandedGroups().isEmpty()) {
                var arr = new com.google.gson.JsonArray();
                for (String g : m.expandedGroups()) arr.add(g);
                mo.add("open-groups", arr);
            }
            JsonObject so = new JsonObject();
            writeSettings(so, "", m.settings());
            mo.add("settings", so);
            modules.add(m.name(), mo);
        }
        root.add("modules", modules);

        try {
            Path path = file();
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(root));
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            EVT.LOGGER.warn("Failed to save config", e);
        }
    }

    private static void writeSettings(JsonObject out, String prefix, Iterable<Setting<?>> settings) {
        for (Setting<?> s : settings) {
            String path = prefix.isEmpty() ? s.name() : prefix + "." + s.name();
            Object v = s.save();
            switch (v) {
                case Boolean b -> out.addProperty(path, b);
                case Number n -> out.addProperty(path, n);
                case String str -> out.addProperty(path, str);
                default -> {}
            }
            if (s instanceof Setting.Group g) writeSettings(out, path, g.children());
        }
    }

    /* ─── Load ─── */

    public static void load() {
        Path path = file();
        if (!Files.exists(path)) return;
        loading = true;
        try {
            JsonObject root = GSON.fromJson(Files.readString(path), JsonObject.class);
            if (root == null) return;

            if (root.get("panel") instanceof JsonObject panel) {
                if (panel.get("x") instanceof JsonPrimitive x) panelX = x.getAsInt();
                if (panel.get("y") instanceof JsonPrimitive y) panelY = y.getAsInt();
            }

            if (!(root.get("modules") instanceof JsonObject modules)) return;
            for (Module m : EVT.MODULES) {
                if (!(modules.get(m.name()) instanceof JsonObject mo)) continue;
                if (mo.get("bind") instanceof JsonPrimitive b) m.bind.load(b.getAsNumber());
                if (mo.get("expanded") instanceof JsonPrimitive e) m.setGuiExpanded(e.getAsBoolean());
                if (mo.get("open-groups") instanceof com.google.gson.JsonArray arr) {
                    for (JsonElement el : arr) m.expandedGroups().add(el.getAsString());
                }
                if (mo.get("settings") instanceof JsonObject so) readSettings(so, "", m.settings());
                // Enabled last, so onEnable sees loaded settings.
                if (mo.get("enabled") instanceof JsonPrimitive en) m.loadEnabled(en.getAsBoolean());
            }
        } catch (Exception e) {
            EVT.LOGGER.warn("Failed to load config", e);
        } finally {
            loading = false;
            dirty = false;
        }
    }

    private static void readSettings(JsonObject in, String prefix, Iterable<Setting<?>> settings) {
        for (Setting<?> s : settings) {
            String path = prefix.isEmpty() ? s.name() : prefix + "." + s.name();
            JsonElement el = in.get(path);
            if (el instanceof JsonPrimitive p) {
                if (p.isBoolean()) s.load(p.getAsBoolean());
                else if (p.isNumber()) s.load(p.getAsNumber());
                else if (p.isString()) s.load(p.getAsString());
            }
            if (s instanceof Setting.Group g) readSettings(in, path, g.children());
        }
    }
}
