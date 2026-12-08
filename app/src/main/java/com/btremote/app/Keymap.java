package com.btremote.app;

import android.content.SharedPreferences;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Advanced-mode buttons, their default shortcut per player, and the user's overrides. */
final class Keymap {

    /** A key with modifiers, written like "Ctrl+Shift+S", "]" or "Left". */
    static final class Shortcut {
        final int mods, usage;

        Shortcut(int mods, int usage) {
            this.mods = mods;
            this.usage = usage;
        }

        /** Returns null if the text isn't a valid shortcut. */
        static Shortcut parse(String text) {
            if (text == null) return null;
            String s = text.trim();
            if (s.isEmpty()) return null;
            int mods = 0;
            // Split on '+' but keep a trailing '+' as the key itself ("Ctrl++" isn't supported; use "Shift+=").
            String[] parts = s.split("\\+");
            for (int i = 0; i < parts.length - 1; i++) {
                String m = parts[i].trim().toLowerCase(Locale.US);
                if (m.equals("ctrl") || m.equals("control")) mods |= Remote.MOD_CTRL;
                else if (m.equals("shift")) mods |= Remote.MOD_SHIFT;
                else if (m.equals("alt")) mods |= Remote.MOD_ALT;
                else return null;
            }
            Integer usage = KEYS.get(parts[parts.length - 1].trim().toLowerCase(Locale.US));
            return usage == null ? null : new Shortcut(mods, usage);
        }

        @Override
        public String toString() {
            StringBuilder b = new StringBuilder();
            if ((mods & Remote.MOD_CTRL) != 0) b.append("Ctrl+");
            if ((mods & Remote.MOD_SHIFT) != 0) b.append("Shift+");
            if ((mods & Remote.MOD_ALT) != 0) b.append("Alt+");
            for (Map.Entry<String, Integer> e : KEYS.entrySet()) {
                if (e.getValue() == usage) {
                    String k = e.getKey();
                    b.append(k.length() == 1 ? k.toUpperCase(Locale.US) : NAMES.containsKey(k) ? NAMES.get(k) : k);
                    break;
                }
            }
            return b.toString();
        }
    }

    /** Key name → HID keyboard usage. First name listed for a usage is the one shown. */
    private static final Map<String, Integer> KEYS = new LinkedHashMap<>();
    /** Pretty spelling for multi-letter key names. */
    private static final Map<String, String> NAMES = new LinkedHashMap<>();

    private static void key(String name, String pretty, int usage) {
        KEYS.put(name, usage);
        if (pretty != null) NAMES.put(name, pretty);
    }

    static {
        for (char c = 'a'; c <= 'z'; c++) key(String.valueOf(c), null, 0x04 + (c - 'a'));
        for (char c = '1'; c <= '9'; c++) key(String.valueOf(c), null, 0x1E + (c - '1'));
        key("0", null, 0x27);
        key("-", null, 0x2D);
        key("=", null, 0x2E);
        key("[", null, 0x2F);
        key("]", null, 0x30);
        key("\\", null, 0x31);
        key(";", null, 0x33);
        key("'", null, 0x34);
        key("`", null, 0x35);
        key(",", null, 0x36);
        key(".", null, 0x37);
        key("/", null, 0x38);
        key("space", "Space", 0x2C);
        key("enter", "Enter", 0x28);
        key("esc", "Esc", 0x29);
        key("backspace", "Backspace", 0x2A);
        key("tab", "Tab", 0x2B);
        for (int i = 1; i <= 12; i++) key("f" + i, "F" + i, 0x3A + i - 1);
        key("insert", "Insert", 0x49);
        key("home", "Home", 0x4A);
        key("pgup", "PgUp", 0x4B);
        key("pageup", null, 0x4B);
        key("delete", "Delete", 0x4C);
        key("del", null, 0x4C);
        key("end", "End", 0x4D);
        key("pgdn", "PgDn", 0x4E);
        key("pagedown", null, 0x4E);
        key("right", "Right", 0x4F);
        key("left", "Left", 0x50);
        key("down", "Down", 0x51);
        key("up", "Up", 0x52);
    }

    /** One advanced button. Empty default = the player has no default key for it. */
    static final class Action {
        final String id;
        final int label;
        final String vlc, kmp;
        final boolean repeat;

        Action(String id, int label, String vlc, String kmp, boolean repeat) {
            this.id = id;
            this.label = label;
            this.vlc = vlc;
            this.kmp = kmp;
            this.repeat = repeat;
        }

        String defaultFor(int profile) { return profile == 0 ? vlc : kmp; }
    }

    static final class Section {
        final int title;
        final Action[] actions;
        /** Only listed while editing keys (its buttons live elsewhere on screen). */
        final boolean editOnly;

        Section(int title, Action... actions) {
            this(title, false, actions);
        }

        Section(int title, boolean editOnly, Action... actions) {
            this.title = title;
            this.editOnly = editOnly;
            this.actions = actions;
        }
    }

    static Action find(String id) {
        for (Section s : SECTIONS) for (Action a : s.actions) if (a.id.equals(id)) return a;
        throw new IllegalArgumentException(id);
    }

    static final Section[] SECTIONS = {
            // The "Player" volume row at the bottom of the screen
            new Section(R.string.sec_player_volume, true,
                    new Action("pvol_down", R.string.act_vol_down, "Ctrl+Down", "Down", true),
                    new Action("pvol_mute", R.string.act_mute, "M", "M", false),
                    new Action("pvol_up", R.string.act_vol_up, "Ctrl+Up", "Up", true)),
            new Section(R.string.sec_subtitles,
                    new Action("sub_minus", R.string.act_delay_minus, "G", "[", true),
                    new Action("sub_plus", R.string.act_delay_plus, "H", "]", true),
                    new Action("sub_track", R.string.act_track, "V", "", false),
                    new Action("sub_toggle", R.string.act_on_off, "", "Alt+X", false)),
            new Section(R.string.sec_audio,
                    new Action("audio_minus", R.string.act_delay_minus, "J", "", true),
                    new Action("audio_plus", R.string.act_delay_plus, "K", "", true),
                    new Action("audio_track", R.string.act_track, "B", "", false)),
            new Section(R.string.sec_speed,
                    new Action("speed_down", R.string.act_slower, "[", "X", false),
                    new Action("speed_reset", R.string.act_normal, "=", "Z", false),
                    new Action("speed_up", R.string.act_faster, "]", "C", false)),
            new Section(R.string.sec_jump,
                    new Action("jump_back", R.string.act_jump_back, "Ctrl+Left", "Ctrl+Left", true),
                    new Action("jump_fwd", R.string.act_jump_fwd, "Ctrl+Right", "Ctrl+Right", true)),
            new Section(R.string.sec_playback,
                    new Action("prev", R.string.previous, "P", "PgUp", false),
                    new Action("stop", R.string.act_stop, "S", "", false),
                    new Action("next", R.string.next, "N", "PgDn", false),
                    new Action("fullscreen", R.string.fullscreen, "F", "Enter", false)),
            new Section(R.string.sec_video,
                    new Action("aspect", R.string.act_aspect, "A", "", false),
                    new Action("snapshot", R.string.act_snapshot, "Shift+S", "Ctrl+E", false)),
    };

    private final SharedPreferences prefs;

    Keymap(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    private static String prefKey(int profile, Action a) { return "key_" + profile + "_" + a.id; }

    /** The shortcut text in effect (user's or default); empty = unassigned. */
    String text(int profile, Action a) {
        return prefs.getString(prefKey(profile, a), a.defaultFor(profile));
    }

    Shortcut get(int profile, Action a) {
        return Shortcut.parse(text(profile, a));
    }

    void set(int profile, Action a, String text) {
        prefs.edit().putString(prefKey(profile, a), text).apply();
    }

    void reset(int profile, Action a) {
        prefs.edit().remove(prefKey(profile, a)).apply();
    }
}
