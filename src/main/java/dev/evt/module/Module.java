package dev.evt.module;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import dev.evt.Config;
import dev.evt.util.Chat;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * A toggleable feature. E.V.T has no event bus — {@link dev.evt.EVT} calls the
 * hook methods below directly from the handful of Fabric callbacks it registers.
 */
public abstract class Module {

    private final String name;
    private final String description;
    private final List<Setting<?>> settings = new ArrayList<>();
    private boolean enabled;

    /** Toggle key, rebindable from the GUI (GLFW code, -1 = unbound). */
    public final Setting.Bind bind = new Setting.Bind("Keybind", "Key to toggle this module.");

    // GUI state, persisted so the panel reopens the way it was left.
    private boolean guiExpanded;
    private final Set<String> expandedGroups = new HashSet<>();

    protected Module(String name, String description) {
        this.name = name;
        this.description = description;
    }

    public String name() { return name; }
    public String description() { return description; }
    public List<Setting<?>> settings() { return settings; }

    protected <S extends Setting<?>> S add(S setting) {
        settings.add(setting);
        return setting;
    }

    public boolean isEnabled() { return enabled; }

    public void toggle() {
        enabled = !enabled;
        if (enabled) onEnable();
        else onDisable();
        Config.saveSoon();
        Chat.send("&8[&7EVT&8] &f" + name + " &7" + (enabled ? "&aon" : "&coff"));
    }

    /** Applies the enabled state read from config: no chat feedback, no re-save. */
    public void loadEnabled(boolean enabled) {
        if (this.enabled == enabled) return;
        this.enabled = enabled;
        if (enabled) onEnable();
        else onDisable();
    }

    public boolean isGuiExpanded() { return guiExpanded; }
    public void setGuiExpanded(boolean expanded) { this.guiExpanded = expanded; }
    public Set<String> expandedGroups() { return expandedGroups; }

    /* ─── Hooks, called by EVT only while enabled ─── */

    protected void onEnable() {}
    protected void onDisable() {}

    /** End of every client tick (world may be null). */
    public void onTick() {}

    /** HUD overlay pass (gui-scaled coordinates). */
    public void onHud(GuiGraphicsExtractor graphics, float partialTick) {}

    /** A chat/system message arrived (already flattened to plain text). */
    public void onChat(String text) {}

    /** Left the server / world. */
    public void onDisconnect() {}
}
