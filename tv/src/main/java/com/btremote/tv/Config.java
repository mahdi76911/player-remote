package com.btremote.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Pairing code, settings, and the block on guessing codes. */
final class Config {
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O, 1/I
    private static Config instance;

    static synchronized Config get(Context c) {
        if (instance == null) instance = new Config(c.getApplicationContext());
        return instance;
    }

    private final SharedPreferences prefs;
    final String deviceName;
    private final Map<String, Integer> failures = new HashMap<>();
    private final Map<String, Long> blockedUntil = new HashMap<>();

    private Config(Context c) {
        prefs = c.getSharedPreferences("receiver", Context.MODE_PRIVATE);
        String n = Settings.Global.getString(c.getContentResolver(), "device_name");
        if (n == null || n.trim().isEmpty()) n = Build.MODEL;
        deviceName = n.replaceAll("\\p{Cntrl}", " ").trim();
        if (code().length() != 8) newCode();
    }

    String code() { return prefs.getString("code", ""); }

    void newCode() {
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        prefs.edit().putString("code", sb.toString()).apply();
    }

    boolean startOnBoot() { return prefs.getBoolean("boot", true); }
    void setStartOnBoot(boolean on) { prefs.edit().putBoolean("boot", on).apply(); }

    /** Checks a pairing code. 10 wrong codes block that address for a minute. */
    synchronized boolean allow(String ip, String candidate) {
        if (isBlocked(ip)) return false;
        String c = candidate == null ? "" : candidate.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        if (MessageDigest.isEqual(c.getBytes(StandardCharsets.UTF_8), code().getBytes(StandardCharsets.UTF_8))) return true;
        Integer before = failures.get(ip);
        int n = before == null ? 1 : before + 1;
        if (n >= 10) {
            blockedUntil.put(ip, SystemClock.elapsedRealtime() + 60000);
            n = 0;
        }
        failures.put(ip, n);
        return false;
    }

    synchronized boolean isBlocked(String ip) {
        Long until = blockedUntil.get(ip);
        return until != null && until > SystemClock.elapsedRealtime();
    }
}
