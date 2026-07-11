package dev.evt.module;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

import dev.evt.Config;

/**
 * A module option. All concrete option types live here as nested classes
 * ({@link Bool}, {@link Num}, {@link Text}, {@link Choice}, {@link Color},
 * {@link Group}, {@link Bind}) — E.V.T only has a handful, so one file keeps
 * the whole option system in view at once.
 */
public abstract class Setting<T> {

    private final String name;
    private final String description;
    private final T def;
    protected T value;
    private BooleanSupplier visible = () -> true;
    private Runnable onChanged;

    protected Setting(String name, String description, T def) {
        this.name = name;
        this.description = description == null ? "" : description;
        this.def = def;
        this.value = def;
    }

    public String name() { return name; }
    public String description() { return description; }
    public T defaultValue() { return def; }
    public T get() { return value; }

    public void set(T value) {
        this.value = value;
        if (onChanged != null) onChanged.run();
        Config.markDirty();
    }

    public void reset() { set(def); }

    public Setting<T> visible(BooleanSupplier visible) { this.visible = visible; return this; }
    public boolean isVisible() { return visible.getAsBoolean(); }
    public Setting<T> onChanged(Runnable onChanged) { this.onChanged = onChanged; return this; }

    /* ─── Config (de)serialization — each type maps to one JSON-friendly value ─── */

    public abstract Object save();
    public abstract void load(Object raw);

    /* ═══ Types ═══ */

    public static class Bool extends Setting<Boolean> {
        public Bool(String name, String description, boolean def) { super(name, description, def); }
        public void toggle() { set(!get()); }
        @Override public Bool visible(BooleanSupplier v) { super.visible(v); return this; }
        @Override public Object save() { return get(); }
        @Override public void load(Object raw) { if (raw instanceof Boolean b) this.value = b; }
    }

    public static class Num extends Setting<Double> {
        private final double min, max, step;
        private final String suffix;

        public Num(String name, String description, double def, double min, double max, double step) {
            this(name, description, def, min, max, step, "");
        }

        public Num(String name, String description, double def, double min, double max, double step, String suffix) {
            super(name, description, def);
            this.min = min;
            this.max = max;
            this.step = step;
            this.suffix = suffix;
        }

        public double min() { return min; }
        public double max() { return max; }
        public double step() { return step; }
        public String suffix() { return suffix; }

        public int intValue() { return (int) Math.round(get()); }
        public float floatValue() { return get().floatValue(); }

        @Override
        public void set(Double v) {
            double d = v;
            if (step > 0) d = Math.round(d / step) * step;
            d = Math.clamp(d, min, max);
            super.set(d);
        }

        /** Display string: whole numbers stay whole, fractional steps show 1-2 decimals. */
        public String format() {
            double v = get();
            String s;
            if (step >= 1 || v == Math.rint(v)) {
                s = Long.toString(Math.round(v));
            } else {
                s = String.format(Locale.ROOT, "%.2f", v);
                s = s.replaceAll("0$", "");
            }
            return s + suffix;
        }

        @Override public Num visible(BooleanSupplier v) { super.visible(v); return this; }
        @Override public Object save() { return get(); }
        @Override public void load(Object raw) {
            if (raw instanceof Number n) {
                double d = n.doubleValue();
                if (step > 0) d = Math.round(d / step) * step;
                this.value = Math.clamp(d, min, max);
            }
        }
    }

    public static class Text extends Setting<String> {
        public Text(String name, String description, String def) { super(name, description, def); }
        @Override public Text visible(BooleanSupplier v) { super.visible(v); return this; }
        @Override public Object save() { return get(); }
        @Override public void load(Object raw) { if (raw instanceof String s) this.value = s; }
    }

    public static class Choice<E extends Enum<E>> extends Setting<E> {
        private final List<E> values;

        public Choice(String name, String description, E def) {
            super(name, description, def);
            this.values = List.of(def.getDeclaringClass().getEnumConstants());
        }

        public List<E> values() { return values; }

        public void cycle() {
            set(values.get((values.indexOf(get()) + 1) % values.size()));
        }

        /** "SOME_VALUE" -> "Some Value" */
        public static String label(Enum<?> e) {
            String[] parts = e.name().toLowerCase(Locale.ROOT).split("_");
            StringBuilder sb = new StringBuilder();
            for (String p : parts) {
                if (p.isEmpty()) continue;
                if (!sb.isEmpty()) sb.append(' ');
                sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
            }
            return sb.toString();
        }

        public String label() { return label(get()); }

        @Override public Choice<E> visible(BooleanSupplier v) { super.visible(v); return this; }
        @Override public Choice<E> onChanged(Runnable r) { super.onChanged(r); return this; }
        @Override public Object save() { return get().name(); }
        @Override public void load(Object raw) {
            if (raw instanceof String s) {
                for (E e : values) if (e.name().equalsIgnoreCase(s)) { this.value = e; return; }
            }
        }
    }

    /** An RGB color stored as 0xRRGGBB; rendered opaque unless {@link #alpha} is set. */
    public static class Color extends Setting<Integer> {
        private int alpha = 0xFF;

        public Color(String name, String description, int defRgb) { super(name, description, defRgb & 0xFFFFFF); }

        public Color alpha(int alpha) { this.alpha = alpha & 0xFF; return this; }
        public int toARGB() { return (alpha << 24) | (get() & 0xFFFFFF); }
        public int rgb() { return get() & 0xFFFFFF; }
        public String hex() { return String.format("%06X", get() & 0xFFFFFF); }

        public void setHex(String hex) {
            String h = hex.trim().replace("#", "");
            if (h.length() == 6) {
                try { set(Integer.parseInt(h, 16)); } catch (NumberFormatException ignored) {}
            }
        }

        @Override public Color visible(BooleanSupplier v) { super.visible(v); return this; }
        @Override public Object save() { return hex(); }
        @Override public void load(Object raw) {
            if (raw instanceof String s) {
                try { this.value = Integer.parseInt(s.replace("#", ""), 16) & 0xFFFFFF; } catch (NumberFormatException ignored) {}
            }
        }
    }

    /**
     * A folder of child settings, itself a boolean like hackware's SettingGroup.
     * Toggleable groups act as an on/off switch for their children; plain groups
     * are always "on" and only fold the list.
     */
    public static class Group extends Bool {
        private final boolean toggleable;
        private final List<Setting<?>> children = new ArrayList<>();

        public Group(String name, String description, boolean toggleable, boolean def) {
            super(name, description, !toggleable || def);
            this.toggleable = toggleable;
        }

        public boolean toggleable() { return toggleable; }
        public List<Setting<?>> children() { return children; }

        public <S extends Setting<?>> S add(S child) {
            children.add(child);
            return child;
        }

        public boolean hasVisibleChildren() {
            for (Setting<?> c : children) if (c.isVisible()) return true;
            return false;
        }

        @Override public Group visible(BooleanSupplier v) { super.visible(v); return this; }
    }

    /**
     * A toggle bind: a GLFW key code, a mouse button encoded as
     * {@code -(100 + button)} (hackware's convention), or -1 when unbound.
     */
    public static class Bind extends Setting<Integer> {
        public Bind(String name, String description) { super(name, description, -1); }

        public boolean bound() { return get() >= 0 || isMouse(); }
        public boolean isMouse() { return get() <= -100; }
        public int mouseButton() { return -get() - 100; }

        public static int fromMouse(int button) { return -(100 + button); }

        @Override public Object save() { return get(); }
        @Override public void load(Object raw) { if (raw instanceof Number n) this.value = n.intValue(); }
    }
}
