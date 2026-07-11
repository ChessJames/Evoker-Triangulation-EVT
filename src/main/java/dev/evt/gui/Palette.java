package dev.evt.gui;

/**
 * The E.V.T look — hackware's default theme values with the category accent
 * fixed to grey (single "EVT" panel, no tabs, no theme system).
 */
public final class Palette {

    private Palette() {}

    /** The one category color: grey. */
    public static final int CATEGORY = 0xFF808080;

    // Surfaces
    public static final int SCREEN_DIM = 0x66000000;
    public static final int PANEL_BG = 0xE0111111;
    public static final int MODULE_BG = 0xE00D0D0D;
    public static final int SETTING_BG = 0x400D0D0D;
    public static final int HOVER = 0x30FFFFFF;
    public static final int EDIT_BG = 0xFF0A0A0A;
    public static final int TOOLTIP_BG = 0xF2111111;
    public static final int TOOLTIP_BORDER = 0xFF333333;

    // Text
    public static final int TEXT = 0xFFFFFFFF;
    public static final int TEXT_DIM = 0xFFAAAAAA;
    public static final int TEXT_MUTED = 0xFF555555;

    // Enabled-state accents
    public static final int MODULE_ACTIVE_ALPHA = 0x38;
    public static final int SETTING_ACTIVE_ALPHA = 0x40;
    public static final int EDIT_SELECTION_ALPHA = 0x60;

    // Scrollbar
    public static final int SCROLL_TRACK = 0x40FFFFFF;
    public static final int SCROLL_THUMB = 0xA0FFFFFF;

    // Dimensions
    public static final int HEADER_HEIGHT = 16;
    public static final int ROW_HEIGHT = 14;
    public static final int SETTING_HEIGHT = 14;
    public static final int INDENT = 5;
    public static final int PANEL_MIN_WIDTH = 128;
    public static final int PANEL_MAX_WIDTH = 240;
    public static final int SCREEN_MARGIN = 10;

    // Behavior
    public static final int ANIM_MS = 180;
    public static final long TOOLTIP_DELAY_MS = 500;
    public static final int TOOLTIP_WRAP = 150;

    /** Panel zoom on top of the video-settings GUI scale (0.5 = half size). */
    public static final float GUI_SCALE = 0.5f;
}
