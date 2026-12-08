package com.btremote.tv;

import android.content.ComponentName;
import android.content.Context;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import java.util.List;

/**
 * Controls whatever app is playing. Android doesn't let apps press keys in other apps, so the
 * phone's keyboard shortcuts (VLC and KMPlayer defaults) are translated to media controls.
 */
final class Player {
    private static final int CTRL = 1, ALT = 4;

    private final Context context;
    private final AudioManager audio;

    Player(Context c) {
        context = c;
        audio = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    }

    /** Whether the user gave the optional access that makes exact seeking possible. */
    static boolean canSeekExactly(Context c) {
        String enabled = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        if (enabled != null)
            for (String s : enabled.split(":")) {
                ComponentName n = ComponentName.unflattenFromString(s);
                if (n != null && n.getPackageName().equals(c.getPackageName())) return true;
            }
        return false;
    }

    /** Runs "K modifiers usage" or "M usage" (HID usage codes); ignores anything else. */
    void execute(String line) {
        String[] p = line.trim().split(" ");
        try {
            if (p.length == 3 && p[0].equals("K")) key(Integer.parseInt(p[1]), Integer.parseInt(p[2]));
            else if (p.length == 2 && p[0].equals("M")) media(Integer.parseInt(p[1]));
        } catch (NumberFormatException ignored) {
        } catch (SecurityException ignored) { // e.g. volume while Do Not Disturb is on
        }
    }

    private void key(int mods, int usage) {
        switch (usage) {
            case 0x2C: press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); break;                 // Space
            case 0x50: seek(-step(mods)); break;                                        // Left
            case 0x4F: seek(step(mods)); break;                                         // Right
            case 0x13: case 0x4B: press(KeyEvent.KEYCODE_MEDIA_PREVIOUS); break;        // P, Page Up
            case 0x11: case 0x4E: press(KeyEvent.KEYCODE_MEDIA_NEXT); break;            // N, Page Down
            case 0x16: if (mods == 0) press(KeyEvent.KEYCODE_MEDIA_STOP); break;        // S
            case 0x10: volume(AudioManager.ADJUST_TOGGLE_MUTE); break;                  // M
            case 0x52: volume(AudioManager.ADJUST_RAISE); break;                        // Up
            case 0x51: volume(AudioManager.ADJUST_LOWER); break;                        // Down
            default: break; // subtitles, aspect ratio etc. can't be controlled from outside the player
        }
    }

    private static int step(int mods) {
        return (mods & CTRL) != 0 ? 60 : (mods & ALT) != 0 ? 10 : 5;
    }

    private void media(int usage) {
        switch (usage) {
            case 0xCD: press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); break;
            case 0xB5: press(KeyEvent.KEYCODE_MEDIA_NEXT); break;
            case 0xB6: press(KeyEvent.KEYCODE_MEDIA_PREVIOUS); break;
            case 0xB7: press(KeyEvent.KEYCODE_MEDIA_STOP); break;
            case 0xE2: volume(AudioManager.ADJUST_TOGGLE_MUTE); break;
            case 0xE9: volume(AudioManager.ADJUST_RAISE); break;
            case 0xEA: volume(AudioManager.ADJUST_LOWER); break;
            default: break;
        }
    }

    private void volume(int direction) {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
    }

    private void press(int keyCode) {
        long now = SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    private void seek(int seconds) {
        MediaController c = activePlayer();
        PlaybackState s = c == null ? null : c.getPlaybackState();
        if (s == null || (s.getActions() & PlaybackState.ACTION_SEEK_TO) == 0) {
            // The player decides how far these jump, usually 10 to 30 seconds.
            press(seconds > 0 ? KeyEvent.KEYCODE_MEDIA_FAST_FORWARD : KeyEvent.KEYCODE_MEDIA_REWIND);
            return;
        }
        long position = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING && s.getLastPositionUpdateTime() > 0)
            position += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
        long target = Math.max(0, position + seconds * 1000L);
        MediaMetadata m = c.getMetadata();
        long duration = m == null ? 0 : m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        if (duration > 0) target = Math.min(target, Math.max(0, duration - 1000));
        c.getTransportControls().seekTo(target);
    }

    /** The app that is playing, or the most recent one. Null without {@link SeekAccess}. */
    private MediaController activePlayer() {
        if (!canSeekExactly(context)) return null;
        MediaSessionManager sessions = (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
        List<MediaController> all = sessions.getActiveSessions(new ComponentName(context, SeekAccess.class));
        for (MediaController c : all) {
            PlaybackState s = c.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PLAYING) return c;
        }
        return all.isEmpty() ? null : all.get(0);
    }
}
