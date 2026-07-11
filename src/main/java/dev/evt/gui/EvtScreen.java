package dev.evt.gui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix3x2fStack;
import org.lwjgl.glfw.GLFW;

import com.mojang.blaze3d.platform.InputConstants;

import dev.evt.Config;
import dev.evt.EVT;
import dev.evt.module.Module;
import dev.evt.module.Setting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * The E.V.T click GUI: a single draggable "EVT" panel in the hackware style —
 * grey header, dark rows, animated expansion — with no tab bar. Left click
 * toggles, right click expands, sliders drag, and text/number/color settings
 * edit inline.
 */
public class EvtScreen extends Screen {

    private static final String ARROW = ">";
    private static final String CHECK = "✔";
    private static final String RESET = "✕";

    /* ─── Panel state ─── */

    private int panelX = Config.panelX;
    private int panelY = Config.panelY;
    private int panelWidth = Palette.PANEL_MIN_WIDTH;

    private double scrollOffset;
    private float smoothScroll;

    private boolean draggingPanel;
    private double dragOffX, dragOffY;

    /* ─── Interaction state ─── */

    private Module listeningBind;
    private Edit edit;
    private Hit activeSlider;

    /* ─── Animation ─── */

    private final Map<String, Float> anim = new HashMap<>();
    private long lastFrameNanos;
    private float frameDeltaMs;

    /* ─── Hits (rebuilt every rendered frame) ─── */

    private enum Kind { HEADER, MODULE, BOOL, GROUP, SLIDER, TEXT, COLOR, CHOICE, BIND, EDIT_RESET }

    private record Hit(Kind kind, int x, int y, int w, int h, Module module, Setting<?> setting, String path) {}

    private final List<Hit> hits = new ArrayList<>();

    /* ─── Tooltip ─── */

    private String tooltipText;
    private String tooltipCandidate;
    private long tooltipSince;

    /* ─── Inline editor ─── */

    private static final class Edit {
        final Setting<?> target;
        final StringBuilder text;
        int caret;

        Edit(Setting<?> target, String initial) {
            this.target = target;
            this.text = new StringBuilder(initial);
            this.caret = initial.length();
        }
    }

    public EvtScreen() {
        super(Component.literal("EVT"));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        commitEdit();
        Config.panelX = panelX;
        Config.panelY = panelY;
        Config.saveSoon();
        super.onClose();
    }

    /* ═══ Rendering ═══ */

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, Palette.SCREEN_DIM);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        long now = System.nanoTime();
        frameDeltaMs = lastFrameNanos == 0 ? 16f : (now - lastFrameNanos) / 1_000_000f;
        lastFrameNanos = now;

        extractBackground(graphics, mouseX, mouseY, partialTick);

        hits.clear();
        tooltipCandidate = null;

        panelWidth = computePanelWidth();
        clampPanel();

        // The whole panel renders (and hit-tests) in "virtual" coordinates that
        // the pose scales down — half size on top of the video-settings GUI scale.
        Matrix3x2fStack pose = graphics.pose();
        pose.pushMatrix();
        pose.scale(Palette.GUI_SCALE, Palette.GUI_SCALE);
        renderPanel(graphics, virt(mouseX), virt(mouseY));
        renderTooltip(graphics, virt(mouseX), virt(mouseY));
        pose.popMatrix();
    }

    /** Real gui-scaled coordinate -> virtual panel coordinate. */
    private static int virt(double v) {
        return (int) (v / Palette.GUI_SCALE);
    }

    private int virtualWidth() {
        return (int) (this.width / Palette.GUI_SCALE);
    }

    private int virtualHeight() {
        return (int) (this.height / Palette.GUI_SCALE);
    }

    private void renderPanel(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        int x = panelX;
        int y = panelY;
        int headerH = Palette.HEADER_HEIGHT;

        int fullBody = fullBodyHeight();
        int visibleLimit = maxVisibleBottom() - (y + headerH);
        int bodyH = Math.min(fullBody, Math.max(visibleLimit, 0));
        int bodyTop = y + headerH;
        int bodyBottom = bodyTop + bodyH;

        boolean scrollbar = fullBody > visibleLimit && bodyH > 0;
        int contentRight = scrollbar ? x + panelWidth - 2 : x + panelWidth;

        // Scroll clamp + smoothing
        double maxScroll = Math.max(0, fullBody - Math.max(visibleLimit, 0));
        scrollOffset = Mth.clamp(scrollOffset, 0, maxScroll);
        smoothScroll = smoothScroll + (float) (scrollOffset - smoothScroll) * Math.min(1f, frameDeltaMs / 40f);
        int scroll = Math.round(smoothScroll);

        // Body
        if (bodyH > 0) {
            graphics.fill(x, bodyTop, x + panelWidth, bodyBottom, Palette.PANEL_BG);
            graphics.enableScissor(x, bodyTop, x + panelWidth, bodyBottom);

            int curY = bodyTop - scroll;
            for (Module module : EVT.MODULES) {
                curY += renderModule(graphics, module, x, curY, contentRight - x, mouseX, mouseY, bodyTop, bodyBottom);
            }

            graphics.disableScissor();

            if (scrollbar) {
                int trackX = x + panelWidth - 2;
                graphics.fill(trackX, bodyTop, trackX + 2, bodyBottom, Palette.SCROLL_TRACK);
                int visible = bodyBottom - bodyTop;
                int thumbH = Math.max(8, visible * visible / Math.max(fullBody, 1));
                int thumbY = bodyTop + (int) ((visible - thumbH) * (maxScroll == 0 ? 0 : smoothScroll / maxScroll));
                graphics.fill(trackX, thumbY, trackX + 2, thumbY + thumbH, Palette.SCROLL_THUMB);
            }
        }

        // Header (drawn after the body so it always sits cleanly on top)
        graphics.fill(x, y, x + panelWidth, y + headerH, Palette.CATEGORY);
        int textY = y + (headerH - font.lineHeight) / 2 + 1;
        String title = "EVT";
        graphics.text(font, title, x + (panelWidth - font.width(title)) / 2, textY, Palette.TEXT, true);
        hits.add(new Hit(Kind.HEADER, x, y, panelWidth, headerH, null, null, null));

        // 1px border
        int borderBottom = bodyH > 0 ? bodyBottom : y + headerH;
        drawBorder(graphics, x, y, x + panelWidth, borderBottom, Palette.CATEGORY);
    }

    /** @return the module's on-screen height (header row + animated settings). */
    private int renderModule(GuiGraphicsExtractor graphics, Module module, int px, int py, int contentWidth,
                             int mouseX, int mouseY, int bodyTop, int bodyBottom) {
        float expand = animate(key("m", module.name()), module.isGuiExpanded() ? 1f : 0f);
        float enabledP = animate(key("e", module.name()), module.isEnabled() ? 1f : 0f);

        int rowH = Palette.ROW_HEIGHT;
        boolean hovered = hover(mouseX, mouseY, px, py, contentWidth, rowH, bodyTop, bodyBottom);

        // Row background + enabled tint + hover + left accent bar
        graphics.fill(px, py, px + contentWidth, py + rowH, Palette.MODULE_BG);
        int tintAlpha = Math.round(Palette.MODULE_ACTIVE_ALPHA * enabledP);
        if (tintAlpha > 0) {
            graphics.fill(px, py, px + contentWidth, py + rowH, (Palette.CATEGORY & 0x00FFFFFF) | (tintAlpha << 24));
        }
        if (hovered) {
            graphics.fill(px, py, px + contentWidth, py + rowH, Palette.HOVER);
        }
        if (enabledP > 0) {
            int barAlpha = Math.round(0xFF * enabledP);
            graphics.fill(px, py, px + 1, py + rowH, (Palette.CATEGORY & 0x00FFFFFF) | (barAlpha << 24));
        }

        int textY = py + (rowH - font.lineHeight) / 2 + 1;
        graphics.text(font, module.name(), px + 5, textY, Palette.TEXT, false);

        // Keybind tag, fading out as the module expands
        int arrowX = px + contentWidth - font.width(ARROW) - 4;
        if (module.bind.bound()) {
            float tagAlpha = 1f - easeInOutCubic(expand);
            if (tagAlpha > 0.05f) {
                String keyName = bindName(module.bind.get());
                String tag = "[" + keyName + "]";
                int tagX = arrowX - font.width(tag) - font.width("  ");
                int a = Math.round(0xFF * tagAlpha);
                graphics.text(font, "[", tagX, textY, (Palette.TEXT_DIM & 0xFFFFFF) | (a << 24), false);
                graphics.text(font, keyName, tagX + font.width("["), textY, (Palette.TEXT & 0xFFFFFF) | (a << 24), false);
                graphics.text(font, "]", tagX + font.width("[") + font.width(keyName), textY, (Palette.TEXT_DIM & 0xFFFFFF) | (a << 24), false);
            }
        }

        drawArrow(graphics, arrowX, textY, expand, hovered || module.isEnabled() ? Palette.TEXT_DIM : Palette.TEXT_MUTED);

        if (hovered) {
            hits.add(new Hit(Kind.MODULE, px, Math.max(py, bodyTop), contentWidth, rowH, module, null, null));
            reportTooltip(module.description());
        } else {
            hits.add(new Hit(Kind.MODULE, px, py, contentWidth, rowH, module, null, null));
        }

        int settingsFull = settingsHeight(module);
        int shown = Math.round(settingsFull * easeInOutCubic(expand));
        if (shown > 0) {
            int clipTop = Math.max(py + rowH, bodyTop);
            int clipBottom = Math.min(py + rowH + shown, bodyBottom);
            if (clipBottom > clipTop) {
                graphics.enableScissor(px, clipTop, px + contentWidth, clipBottom);
                int sy = py + rowH;
                sy += renderSettings(graphics, module, module.settings(), "", 0, px, sy, contentWidth, mouseX, mouseY, bodyTop, bodyBottom);
                renderBindRow(graphics, module, px, sy, contentWidth, mouseX, mouseY, bodyTop, bodyBottom);
                graphics.disableScissor();
            }
        }

        return rowH + shown;
    }

    /** Renders a settings list recursively; returns the pixel height consumed. */
    private int renderSettings(GuiGraphicsExtractor graphics, Module module, List<Setting<?>> settings, String path,
                               int indent, int px, int startY, int contentWidth,
                               int mouseX, int mouseY, int bodyTop, int bodyBottom) {
        int sy = startY;
        List<Setting<?>> visible = new ArrayList<>();
        for (Setting<?> s : settings) if (s.isVisible()) visible.add(s);

        for (int i = 0; i < visible.size(); i++) {
            Setting<?> s = visible.get(i);
            boolean last = i == visible.size() - 1;
            String childPath = path.isEmpty() ? s.name() : path + "." + s.name();

            sy += renderSettingRow(graphics, module, s, childPath, indent, last, px, sy, contentWidth, mouseX, mouseY, bodyTop, bodyBottom);

            if (s instanceof Setting.Group group && group.hasVisibleChildren()) {
                float progress = animate(key("g", module.name() + "/" + childPath),
                        module.expandedGroups().contains(childPath) ? 1f : 0f);
                int childFull = settingsListHeightFor(module, group.children(), childPath);
                int shown = Math.round(childFull * easeInOutCubic(progress));
                if (shown > 0) {
                    int clipTop = Math.max(sy, bodyTop);
                    int clipBottom = Math.min(sy + shown, bodyBottom);
                    if (clipBottom > clipTop) {
                        graphics.enableScissor(px, clipTop, px + contentWidth, clipBottom);
                        renderSettings(graphics, module, group.children(), childPath, indent + 1, px, sy, contentWidth, mouseX, mouseY, bodyTop, bodyBottom);
                        graphics.disableScissor();
                    }
                    sy += shown;
                }
            }
        }
        return sy - startY;
    }

    private int renderSettingRow(GuiGraphicsExtractor graphics, Module module, Setting<?> setting, String path,
                                 int indent, boolean last, int px, int sy, int contentWidth,
                                 int mouseX, int mouseY, int bodyTop, int bodyBottom) {
        int h = Palette.SETTING_HEIGHT;
        boolean hovered = hover(mouseX, mouseY, px, sy, contentWidth, h, bodyTop, bodyBottom);
        int textX = px + 3 + (indent + 1) * Palette.INDENT + 2;
        int textY = sy + (h - font.lineHeight) / 2 + 1;

        // Inline editor takes over the whole row
        if (edit != null && edit.target == setting) {
            renderEditRow(graphics, px, sy, contentWidth, h, textX, textY);
            return h;
        }

        graphics.fill(px, sy, px + contentWidth, sy + h, Palette.SETTING_BG);

        boolean activeTint = (setting instanceof Setting.Group g && g.toggleable() && g.get())
                || (!(setting instanceof Setting.Group) && setting instanceof Setting.Bool b && b.get());
        if (setting instanceof Setting.Num num) {
            double ratio = (num.get() - num.min()) / (num.max() - num.min());
            int fill = (int) Math.round(contentWidth * Mth.clamp(ratio, 0, 1));
            if (fill > 0) {
                graphics.fill(px, sy, px + fill, sy + h,
                        (Palette.CATEGORY & 0x00FFFFFF) | (Palette.SETTING_ACTIVE_ALPHA << 24));
            }
        } else if (activeTint) {
            graphics.fill(px, sy, px + contentWidth, sy + h,
                    (Palette.CATEGORY & 0x00FFFFFF) | (Palette.SETTING_ACTIVE_ALPHA << 24));
        }
        if (hovered) {
            graphics.fill(px, sy, px + contentWidth, sy + h, Palette.HOVER);
        }
        if (activeTint) {
            graphics.fill(px, sy, px + 1, sy + h, Palette.CATEGORY);
        }

        drawTreeGuides(graphics, px, sy, h, indent, last, textY);

        // Name (ellipsized to leave room for the value)
        String name = setting.name();
        int valueRight = px + contentWidth - 4;

        Kind kind;
        if (setting instanceof Setting.Group group) {
            kind = Kind.GROUP;
            graphics.text(font, ellipsize(name, valueRight - font.width(ARROW) - 2 - textX), textX, textY, Palette.TEXT, false);
            if (group.hasVisibleChildren()) {
                float progress = anim.getOrDefault(key("g", module.name() + "/" + path), 0f);
                drawArrow(graphics, px + contentWidth - font.width(ARROW) - 4, textY, progress,
                        (hovered || (group.toggleable() && group.get())) ? Palette.TEXT_DIM : Palette.TEXT_MUTED);
            }
        } else if (setting instanceof Setting.Bool) {
            kind = Kind.BOOL;
            graphics.text(font, ellipsize(name, valueRight - font.width(CHECK) - 2 - textX), textX, textY, Palette.TEXT, false);
            if (((Setting.Bool) setting).get()) {
                graphics.text(font, CHECK, valueRight - font.width(CHECK), textY, Palette.CATEGORY, false);
            }
        } else if (setting instanceof Setting.Num num) {
            kind = Kind.SLIDER;
            String value = num.format();
            graphics.text(font, value, valueRight - font.width(value), textY, Palette.CATEGORY, false);
            graphics.text(font, ellipsize(name, valueRight - font.width(value) - 4 - textX), textX, textY, Palette.TEXT, false);
        } else if (setting instanceof Setting.Choice<?> choice) {
            kind = Kind.CHOICE;
            String value = choice.label();
            graphics.text(font, value, valueRight - font.width(value), textY, Palette.CATEGORY, false);
            graphics.text(font, ellipsize(name, valueRight - font.width(value) - 4 - textX), textX, textY, Palette.TEXT, false);
        } else if (setting instanceof Setting.Color color) {
            kind = Kind.COLOR;
            int sw = 8;
            int swX = valueRight - sw;
            int swY = sy + (h - sw) / 2;
            graphics.fill(swX - 1, swY - 1, swX + sw + 1, swY + sw + 1, 0xFF000000);
            graphics.fill(swX, swY, swX + sw, swY + sw, color.toARGB() | 0xFF000000);
            String hex = color.hex();
            graphics.text(font, hex, swX - 2 - font.width(hex), textY, Palette.CATEGORY, false);
            graphics.text(font, ellipsize(name, swX - 2 - font.width(hex) - 4 - textX), textX, textY, Palette.TEXT, false);
        } else if (setting instanceof Setting.Text text) {
            kind = Kind.TEXT;
            String value = text.get().isEmpty() ? "..." : text.get();
            value = ellipsize(value, 70);
            graphics.text(font, value, valueRight - font.width(value), textY, Palette.CATEGORY, false);
            graphics.text(font, ellipsize(name, valueRight - font.width(value) - 4 - textX), textX, textY, Palette.TEXT, false);
        } else {
            kind = Kind.TEXT;
            graphics.text(font, name, textX, textY, Palette.TEXT, false);
        }

        if (hovered) {
            hits.add(new Hit(kind, px, sy, contentWidth, h, module, setting, path));
            reportTooltip(setting.description());
        } else {
            hits.add(new Hit(kind, px, sy, contentWidth, h, module, setting, path));
        }
        return h;
    }

    private void renderBindRow(GuiGraphicsExtractor graphics, Module module, int px, int sy, int contentWidth,
                               int mouseX, int mouseY, int bodyTop, int bodyBottom) {
        int h = Palette.SETTING_HEIGHT;
        boolean hovered = hover(mouseX, mouseY, px, sy, contentWidth, h, bodyTop, bodyBottom);
        int textX = px + 3 + Palette.INDENT + 2;
        int textY = sy + (h - font.lineHeight) / 2 + 1;

        graphics.fill(px, sy, px + contentWidth, sy + h, Palette.SETTING_BG);
        if (hovered) graphics.fill(px, sy, px + contentWidth, sy + h, Palette.HOVER);

        graphics.text(font, "Keybind", textX, textY, Palette.TEXT, false);
        String value = listeningBind == module ? "..." : (module.bind.bound() ? bindName(module.bind.get()) : "None");
        int color = listeningBind == module ? Palette.TEXT : Palette.CATEGORY;
        graphics.text(font, value, px + contentWidth - font.width(value) - 4, textY, color, false);

        hits.add(new Hit(Kind.BIND, px, sy, contentWidth, h, module, null, null));
        if (hovered) reportTooltip(module.bind.description());
    }

    private void renderEditRow(GuiGraphicsExtractor graphics, int px, int sy, int contentWidth, int h, int textX, int textY) {
        graphics.fill(px, sy, px + contentWidth, sy + h, Palette.EDIT_BG);
        graphics.fill(px, sy + h - 1, px + contentWidth, sy + h, Palette.CATEGORY);

        int resetX = px + contentWidth - h;
        String text = edit.text.toString();
        int maxTextW = resetX - textX - 4;
        String shown = text;
        while (!shown.isEmpty() && font.width(shown) > maxTextW) shown = shown.substring(1);
        graphics.text(font, shown, textX, textY, Palette.TEXT, false);

        // Caret (blinking) at the end of the shown text
        if ((System.currentTimeMillis() / 500) % 2 == 0) {
            int caretX = textX + font.width(shown);
            graphics.fill(caretX, sy + 2, caretX + 1, sy + h - 2, Palette.TEXT);
        }

        // Reset box
        boolean resetHover = false;
        graphics.text(font, RESET, resetX + (h - font.width(RESET)) / 2, textY,
                resetHover ? Palette.TEXT : Palette.TEXT_MUTED, false);
        hits.add(new Hit(Kind.EDIT_RESET, resetX, sy, h, h, null, edit.target, null));
    }

    private void drawTreeGuides(GuiGraphicsExtractor graphics, int px, int sy, int h, int indent, boolean last, int textY) {
        int base = px + 3;
        for (int lvl = 0; lvl < indent; lvl++) {
            int gx = base + (lvl + 1) * Palette.INDENT - 2;
            graphics.fill(gx, sy, gx + 1, sy + h, Palette.TEXT_MUTED & 0x60FFFFFF | 0x60000000);
        }
        if (indent > 0) {
            int gx = base + indent * Palette.INDENT + Palette.INDENT - 2;
            int midY = sy + h / 2;
            graphics.fill(gx, sy, gx + 1, last ? midY : sy + h, 0x60555555);
            graphics.fill(gx, midY, gx + 3, midY + 1, 0x60555555);
        }
    }

    private void drawArrow(GuiGraphicsExtractor graphics, int x, int y, float progress, int color) {
        Matrix3x2fStack pose = graphics.pose();
        float cx = x + font.width(ARROW) / 2f;
        float cy = y + font.lineHeight / 2f - 1;
        pose.pushMatrix();
        pose.translate(cx, cy);
        pose.rotate(easeInOutCubic(progress) * (float) (Math.PI / 2));
        graphics.text(font, ARROW, -font.width(ARROW) / 2, -font.lineHeight / 2 + 1, color, false);
        pose.popMatrix();
    }

    private void drawBorder(GuiGraphicsExtractor graphics, int x1, int y1, int x2, int y2, int color) {
        graphics.fill(x1 - 1, y1 - 1, x2 + 1, y1, color);
        graphics.fill(x1 - 1, y2, x2 + 1, y2 + 1, color);
        graphics.fill(x1 - 1, y1, x1, y2, color);
        graphics.fill(x2, y1, x2 + 1, y2, color);
    }

    /* ─── Tooltip ─── */

    private void reportTooltip(String text) {
        if (text != null && !text.isBlank()) tooltipCandidate = text;
    }

    private void renderTooltip(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        if (tooltipCandidate == null || draggingPanel || activeSlider != null || edit != null) {
            tooltipText = null;
            return;
        }
        if (!tooltipCandidate.equals(tooltipText)) {
            tooltipText = tooltipCandidate;
            tooltipSince = System.currentTimeMillis();
            return;
        }
        if (System.currentTimeMillis() - tooltipSince < Palette.TOOLTIP_DELAY_MS) return;

        var lines = font.split(Component.literal(tooltipText), Palette.TOOLTIP_WRAP);
        int padX = 4, padY = 3;
        int lineH = font.lineHeight + 1;
        int w = 0;
        for (var line : lines) w = Math.max(w, font.width(line));
        int boxW = w + padX * 2;
        int boxH = lines.size() * lineH - 1 + padY * 2;

        int bx = mouseX + 4;
        int by = mouseY + 4;
        if (bx + boxW > virtualWidth()) bx = mouseX - 4 - boxW;
        if (by + boxH > virtualHeight()) by = mouseY - 4 - boxH;
        bx = Math.max(bx, 0);
        by = Math.max(by, 0);

        drawBorder(graphics, bx, by, bx + boxW, by + boxH, Palette.TOOLTIP_BORDER);
        graphics.fill(bx, by, bx + boxW, by + boxH, Palette.TOOLTIP_BG);
        for (int i = 0; i < lines.size(); i++) {
            graphics.text(font, lines.get(i), bx + padX, by + padY + i * lineH, Palette.TEXT_DIM, false);
        }
    }

    /* ═══ Layout measurement ═══ */

    private int computePanelWidth() {
        int w = 5 + font.width("EVT") + Palette.HEADER_HEIGHT + 6;
        for (Module module : EVT.MODULES) {
            int row = 5 + font.width(module.name()) + font.width("  ") + font.width(ARROW) + 8;
            if (module.bind.bound()) row += font.width("[" + bindName(module.bind.get()) + "]");
            w = Math.max(w, row);
            w = Math.max(w, measureSettings(module.settings(), 0));
        }
        return Mth.clamp(w + 2, Palette.PANEL_MIN_WIDTH, Palette.PANEL_MAX_WIDTH);
    }

    private int measureSettings(List<Setting<?>> settings, int indent) {
        int w = 0;
        for (Setting<?> s : settings) {
            if (!s.isVisible()) continue;
            int textX = 3 + (indent + 1) * Palette.INDENT + 2;
            int value = switch (s) {
                case Setting.Num num -> font.width(num.format());
                case Setting.Color c -> font.width(c.hex()) + 12;
                case Setting.Group g -> font.width(ARROW);
                case Setting.Bool b -> font.width(CHECK);
                case Setting.Choice<?> c -> font.width(c.label());
                default -> Math.min(font.width(String.valueOf(s.get())), 70);
            };
            w = Math.max(w, textX + font.width(s.name()) + 8 + value + 4);
            if (s instanceof Setting.Group g) {
                w = Math.max(w, measureSettings(g.children(), indent + 1));
            }
        }
        return w;
    }

    private int fullBodyHeight() {
        int h = 0;
        for (Module module : EVT.MODULES) {
            float expand = anim.getOrDefault(key("m", module.name()), module.isGuiExpanded() ? 1f : 0f);
            h += Palette.ROW_HEIGHT + Math.round(settingsHeight(module) * easeInOutCubic(expand));
        }
        return h;
    }

    private int settingsHeight(Module module) {
        return settingsListHeightFor(module, module.settings(), "") + Palette.SETTING_HEIGHT; // + bind row
    }

    /** Static (fully expanded) height of a list — used as the animation target basis. */
    private int settingsListHeight(List<Setting<?>> settings, boolean expandedOnly) {
        int h = 0;
        for (Setting<?> s : settings) {
            if (!s.isVisible()) continue;
            h += Palette.SETTING_HEIGHT;
            if (s instanceof Setting.Group g && g.hasVisibleChildren()) {
                h += settingsListHeight(g.children(), expandedOnly);
            }
        }
        return h;
    }

    /** Animated height of a list, honoring each group's live expand progress. */
    private int settingsListHeightFor(Module module, List<Setting<?>> settings, String path) {
        int h = 0;
        for (Setting<?> s : settings) {
            if (!s.isVisible()) continue;
            h += Palette.SETTING_HEIGHT;
            if (s instanceof Setting.Group g && g.hasVisibleChildren()) {
                String childPath = path.isEmpty() ? s.name() : path + "." + s.name();
                float progress = anim.getOrDefault(key("g", module.name() + "/" + childPath),
                        module.expandedGroups().contains(childPath) ? 1f : 0f);
                if (progress > 0) {
                    h += Math.round(settingsListHeightFor(module, g.children(), childPath) * easeInOutCubic(progress));
                }
            }
        }
        return h;
    }

    private int maxVisibleBottom() {
        return virtualHeight() - Palette.SCREEN_MARGIN;
    }

    private void clampPanel() {
        panelX = Mth.clamp(panelX, 0, Math.max(0, virtualWidth() - panelWidth));
        panelY = Mth.clamp(panelY, 0, Math.max(0, virtualHeight() - Palette.HEADER_HEIGHT));
    }

    /* ═══ Input ═══ */

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean consumed) {
        int mx = virt(event.x());
        int my = virt(event.y());
        int button = event.button();

        if (listeningBind != null) {
            // Any mouse button (including side buttons) becomes the bind.
            listeningBind.bind.set(Setting.Bind.fromMouse(button));
            listeningBind = null;
            Config.saveSoon();
            return true;
        }

        // Editor: clicking outside commits, clicking reset resets.
        if (edit != null) {
            Hit reset = hitAt(mx, my, Kind.EDIT_RESET);
            if (reset != null) {
                resetEdit(reset.setting());
                return true;
            }
        }

        Hit hit = hitAt(mx, my, null);
        if (hit == null) {
            commitEdit();
            return super.mouseClicked(event, consumed);
        }

        if (edit != null && hit.setting() != edit.target) commitEdit();

        switch (hit.kind()) {
            case HEADER -> {
                if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
                    draggingPanel = true;
                    dragOffX = virt(event.x()) - panelX;
                    dragOffY = virt(event.y()) - panelY;
                }
            }
            case MODULE -> {
                if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) hit.module().toggle();
                else if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
                    hit.module().setGuiExpanded(!hit.module().isGuiExpanded());
                    Config.saveSoon();
                }
            }
            case BOOL -> {
                if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) ((Setting.Bool) hit.setting()).toggle();
            }
            case GROUP -> {
                Setting.Group group = (Setting.Group) hit.setting();
                if (group.toggleable() && button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
                    group.toggle();
                } else {
                    toggleGroup(hit.module(), hit.path());
                }
            }
            case SLIDER -> {
                if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
                    activeSlider = hit;
                    dragSlider(hit, mx);
                } else if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
                    edit = new Edit(hit.setting(), ((Setting.Num) hit.setting()).format().replace(((Setting.Num) hit.setting()).suffix(), ""));
                }
            }
            case CHOICE -> ((Setting.Choice<?>) hit.setting()).cycle();
            case TEXT -> edit = new Edit(hit.setting(), String.valueOf(hit.setting().get()));
            case COLOR -> edit = new Edit(hit.setting(), ((Setting.Color) hit.setting()).hex());
            case BIND -> {
                if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) listeningBind = hit.module();
            }
            case EDIT_RESET -> resetEdit(hit.setting());
        }
        return true;
    }

    private void toggleGroup(Module module, String path) {
        if (module.expandedGroups().contains(path)) {
            module.expandedGroups().removeIf(p -> p.equals(path) || p.startsWith(path + "."));
        } else {
            module.expandedGroups().add(path);
        }
        Config.saveSoon();
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double deltaX, double deltaY) {
        if (draggingPanel) {
            panelX = (int) (virt(event.x()) - dragOffX);
            panelY = (int) (virt(event.y()) - dragOffY);
            clampPanel();
            return true;
        }
        if (activeSlider != null) {
            dragSlider(activeSlider, virt(event.x()));
            return true;
        }
        return super.mouseDragged(event, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (draggingPanel) {
            draggingPanel = false;
            Config.panelX = panelX;
            Config.panelY = panelY;
            Config.saveSoon();
            return true;
        }
        if (activeSlider != null) {
            activeSlider = null;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        int mx = virt(mouseX);
        int my = virt(mouseY);
        if (mx >= panelX && mx <= panelX + panelWidth && my >= panelY) {
            scrollOffset -= verticalAmount * Palette.ROW_HEIGHT;
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    private void dragSlider(Hit hit, int mx) {
        Setting.Num num = (Setting.Num) hit.setting();
        double ratio = Mth.clamp((mx - hit.x()) / (double) hit.w(), 0, 1);
        num.set(num.min() + ratio * (num.max() - num.min()));
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();

        if (listeningBind != null) {
            if (key == GLFW.GLFW_KEY_ESCAPE || key == GLFW.GLFW_KEY_BACKSPACE || key == GLFW.GLFW_KEY_DELETE) {
                listeningBind.bind.set(-1);
            } else {
                listeningBind.bind.set(key);
            }
            listeningBind = null;
            Config.saveSoon();
            return true;
        }

        if (edit != null) {
            switch (key) {
                case GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> commitEdit();
                case GLFW.GLFW_KEY_ESCAPE -> edit = null;
                case GLFW.GLFW_KEY_BACKSPACE -> {
                    if (edit.caret > 0) {
                        edit.text.deleteCharAt(edit.caret - 1);
                        edit.caret--;
                    }
                }
                default -> { }
            }
            return true;
        }

        if (key == GLFW.GLFW_KEY_ESCAPE || EVT.matchesOpenKey(event)) {
            onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (edit != null) {
            edit.text.insert(edit.caret, event.codepointAsString());
            edit.caret += event.codepointAsString().length();
            return true;
        }
        return super.charTyped(event);
    }

    /* ─── Editor commit ─── */

    private void commitEdit() {
        if (edit == null) return;
        String text = edit.text.toString().trim();
        switch (edit.target) {
            case Setting.Num num -> {
                try {
                    num.set(Double.parseDouble(text));
                } catch (NumberFormatException ignored) {}
            }
            case Setting.Color color -> color.setHex(text);
            case Setting.Text str -> str.set(text);
            default -> { }
        }
        edit = null;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void resetEdit(Setting<?> target) {
        ((Setting) target).reset();
        edit = null;
    }

    /* ─── Helpers ─── */

    private Hit hitAt(int mx, int my, Kind filter) {
        // Later-added hits are visually on top; search back-to-front.
        for (int i = hits.size() - 1; i >= 0; i--) {
            Hit h = hits.get(i);
            if (filter != null && h.kind() != filter) continue;
            if (mx >= h.x() && mx < h.x() + h.w() && my >= h.y() && my < h.y() + h.h()) return h;
        }
        return null;
    }

    private boolean hover(int mx, int my, int x, int y, int w, int h, int bodyTop, int bodyBottom) {
        return mx >= x && mx <= x + w
                && my >= Math.max(y, bodyTop)
                && my < Math.min(y + h, bodyBottom);
    }

    private String ellipsize(String text, int maxWidth) {
        if (font.width(text) <= maxWidth) return text;
        String ellipsis = "…";
        int budget = maxWidth - font.width(ellipsis);
        if (budget <= 0) return ellipsis;
        StringBuilder sb = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (font.width(sb.toString() + c) > budget) break;
            sb.append(c);
        }
        return sb + ellipsis;
    }

    private String bindName(int code) {
        var input = code <= -100
                ? InputConstants.Type.MOUSE.getOrCreate(-code - 100)
                : InputConstants.Type.KEYSYM.getOrCreate(code);
        return input.getDisplayName().getString().toUpperCase(java.util.Locale.ROOT);
    }

    private float animate(float current, float target) {
        float speed = frameDeltaMs / Palette.ANIM_MS;
        if (current < target) return Math.min(current + speed, target);
        if (current > target) return Math.max(current - speed, target);
        return current;
    }

    private float animate(String animKey, float target) {
        float current = anim.getOrDefault(animKey, target);
        float next = animate(current, target);
        anim.put(animKey, next);
        return next;
    }

    private static String key(String prefix, String id) {
        return prefix + ":" + id;
    }

    private static float easeInOutCubic(float t) {
        t = Mth.clamp(t, 0f, 1f);
        return t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) / 2f;
    }
}
