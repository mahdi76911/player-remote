package com.btremote.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

@SuppressLint("MissingPermission")
public class MainActivity extends Activity implements Remote.Listener {

    private static final int REQ_PERMS = 1, REQ_ENABLE = 2, REQ_DISCOVERABLE = 3;
    private static final int PROFILE_VLC = 0, PROFILE_KMP = 1;

    private Remote remote;
    private SharedPreferences prefs;
    private int profile;
    private boolean askingEnable, askedEnable;
    private Keymap keymap;
    private boolean advanced, editingKeys;

    private View statusDot, controls, volumeRow, secondaryRow, advancedScroll;
    private TextView statusText, profileVlc, profileKmp;
    private ImageButton btnAdvanced;
    private ImageView statusIcon;
    private LinearLayout advancedList;

    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        remote = Remote.get(this);
        prefs = getSharedPreferences("remote", MODE_PRIVATE);
        profile = prefs.getInt("profile", PROFILE_VLC);

        statusDot = findViewById(R.id.statusDot);
        statusText = findViewById(R.id.statusText);
        statusIcon = findViewById(R.id.statusIcon);
        profileVlc = findViewById(R.id.profileVlc);
        profileKmp = findViewById(R.id.profileKmp);
        controls = findViewById(R.id.controls);
        volumeRow = findViewById(R.id.volumeRow);
        secondaryRow = findViewById(R.id.secondaryRow);
        advancedScroll = findViewById(R.id.advancedScroll);
        advancedList = findViewById(R.id.advancedList);
        btnAdvanced = findViewById(R.id.btnAdvanced);

        keymap = new Keymap(prefs);
        advanced = prefs.getBoolean("advanced", false);

        findViewById(R.id.status).setOnClickListener(v -> showConnectDialog());
        profileVlc.setOnClickListener(v -> setProfile(PROFILE_VLC));
        profileKmp.setOnClickListener(v -> setProfile(PROFILE_KMP));
        btnAdvanced.setOnClickListener(v -> setAdvanced(!advanced));

        tap(R.id.btnPlay, () -> remote.key(0, Remote.KEY_SPACE));
        tap(R.id.btnFullscreen, () -> remote.key(0, vlc() ? Remote.KEY_F : Remote.KEY_ENTER));
        tap(R.id.btnPrev, () -> remote.key(0, vlc() ? Remote.KEY_P : Remote.KEY_PAGE_UP));
        tap(R.id.btnNext, () -> remote.key(0, vlc() ? Remote.KEY_N : Remote.KEY_PAGE_DOWN));
        tap(R.id.btnMute, () -> remote.media(Remote.MEDIA_MUTE));
        hold(R.id.btnRewind, 300, () -> seek(false));
        hold(R.id.btnForward, 300, () -> seek(true));
        hold(R.id.btnVolDown, 110, () -> remote.media(Remote.MEDIA_VOL_DOWN));
        hold(R.id.btnVolUp, 110, () -> remote.media(Remote.MEDIA_VOL_UP));
        hold(R.id.btnPVolDown, 150, () -> sendAction(Keymap.find("pvol_down")));
        hold(R.id.btnPVolUp, 150, () -> sendAction(Keymap.find("pvol_up")));
        tap(R.id.btnPMute, () -> sendAction(Keymap.find("pvol_mute")));

        renderProfile();
        applyAdvanced();
    }

    @Override
    protected void onResume() {
        super.onResume();
        remote.setListener(this);
        ensureReady();
        onStateChanged();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (isFinishing()) remote.stop();
    }

    // ---- Player profiles -------------------------------------------------

    private boolean vlc() { return profile == PROFILE_VLC; }

    private void seek(boolean forward) {
        int key = forward ? Remote.KEY_RIGHT : Remote.KEY_LEFT;
        // VLC: Alt+Arrow = 10 s jump.  KMPlayer: Arrow = 5 s jump.
        remote.key(vlc() ? Remote.MOD_ALT : 0, key);
    }

    private void setProfile(int p) {
        profile = p;
        prefs.edit().putInt("profile", p).apply();
        profileVlc.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        renderProfile();
        buildAdvanced();
    }

    private void renderProfile() {
        styleSegment(profileVlc, profile == PROFILE_VLC);
        styleSegment(profileKmp, profile == PROFILE_KMP);
    }

    private void styleSegment(TextView v, boolean selected) {
        v.setBackgroundResource(selected ? R.drawable.bg_segment_selected : 0);
        v.setTextColor(getColor(selected ? R.color.text_primary : R.color.text_secondary));
    }

    // ---- Advanced mode ---------------------------------------------------

    private void setAdvanced(boolean on) {
        advanced = on;
        editingKeys = false;
        prefs.edit().putBoolean("advanced", on).apply();
        btnAdvanced.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        applyAdvanced();
    }

    /** Advanced: compact transport row on top, scrollable button groups below. */
    private void applyAdvanced() {
        secondaryRow.setVisibility(advanced ? View.GONE : View.VISIBLE);
        advancedScroll.setVisibility(advanced ? View.VISIBLE : View.GONE);
        ((LinearLayout) controls).setGravity(advanced ? Gravity.CENTER_HORIZONTAL | Gravity.TOP : Gravity.CENTER);
        ((ViewGroup.MarginLayoutParams) findViewById(R.id.transportRow).getLayoutParams()).topMargin = advanced ? dp(20) : 0;
        resize(R.id.btnPlay, advanced ? 92 : 124, advanced ? 27 : 36);
        resize(R.id.btnRewind, advanced ? 64 : 76, advanced ? 19 : 22);
        resize(R.id.btnForward, advanced ? 64 : 76, advanced ? 19 : 22);
        btnAdvanced.setImageTintList(ColorStateList.valueOf(getColor(advanced ? R.color.accent : R.color.text_secondary)));
        buildAdvanced();
    }

    private void resize(int id, int sizeDp, int paddingDp) {
        View v = findViewById(id);
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        lp.width = lp.height = dp(sizeDp);
        v.setLayoutParams(lp);
        int p = dp(paddingDp);
        v.setPadding(p, p, p, p);
    }

    private void buildAdvanced() {
        advancedList.removeAllViews();
        if (!advanced) return;

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView hint = label(getString(editingKeys ? R.string.edit_hint : R.string.advanced_title), 13, R.color.text_secondary);
        hint.setGravity(Gravity.START);
        hint.setPadding(dp(4), 0, 0, 0);
        header.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView edit = label(getString(editingKeys ? R.string.done : R.string.edit_keys), 14, R.color.accent);
        edit.setPadding(dp(12), dp(8), dp(12), dp(8));
        edit.setBackgroundResource(R.drawable.bg_volume);
        edit.setOnClickListener(v -> {
            editingKeys = !editingKeys;
            buildAdvanced();
        });
        header.addView(edit);
        advancedList.addView(header);

        for (Keymap.Section section : Keymap.SECTIONS) {
            if (section.editOnly && !editingKeys) continue;
            TextView title = label(getString(section.title).toUpperCase(), 11, R.color.text_secondary);
            title.setLetterSpacing(0.1f);
            title.setGravity(Gravity.START);
            title.setPadding(dp(4), dp(14), 0, dp(6));
            advancedList.addView(title);

            LinearLayout row = new LinearLayout(this);
            for (Keymap.Action action : section.actions) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(58), 1f);
                lp.setMargins(dp(3), 0, dp(3), 0);
                row.addView(keyButton(section, action), lp);
            }
            advancedList.addView(row);
        }
    }

    private View keyButton(Keymap.Section section, Keymap.Action action) {
        Keymap.Shortcut shortcut = keymap.get(profile, action);
        String name = getString(action.label);

        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundResource(editingKeys ? R.drawable.bg_key_edit : R.drawable.bg_key);
        b.setClickable(true);
        b.setFocusable(true);
        TextView top = label(name, 14, R.color.text_primary);
        top.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        b.addView(top);
        String keyText = shortcut != null ? shortcut.toString() : getString(R.string.not_set);
        b.addView(label(keyText, 11, editingKeys ? R.color.accent : R.color.text_secondary));
        b.setContentDescription(getString(section.title) + " " + name + ", " + keyText);

        if (editingKeys || shortcut == null) {
            if (shortcut == null && !editingKeys) b.setAlpha(0.5f);
            b.setOnClickListener(v -> editKey(section, action));
        } else if (action.repeat) {
            holdDeferred(b, 250, () -> sendAction(action));
        } else {
            b.setOnClickListener(v -> {
                if (!guardConnected()) return;
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                sendAction(action);
            });
        }
        return b;
    }

    private void sendAction(Keymap.Action action) {
        Keymap.Shortcut s = keymap.get(profile, action);
        if (s != null) remote.key(s.mods, s.usage);
    }

    private void editKey(Keymap.Section section, Keymap.Action action) {
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setText(keymap.text(profile, action));
        input.setHint(R.string.key_hint);
        input.setSelectAllOnFocus(true);
        TextView help = label(getString(R.string.key_help), 12, R.color.text_secondary);
        help.setSingleLine(false);
        help.setGravity(Gravity.START);
        help.setPadding(dp(4), dp(10), dp(4), 0);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input);
        box.addView(help);

        String player = getString(vlc() ? R.string.vlc : R.string.kmplayer);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.key_dialog_title, getString(section.title), getString(action.label), player))
                .setView(box)
                .setPositiveButton(R.string.save, null)
                .setNeutralButton(R.string.reset_default, (d, w) -> {
                    keymap.reset(profile, action);
                    buildAdvanced();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            Keymap.Shortcut s = Keymap.Shortcut.parse(text);
            if (!text.isEmpty() && s == null) {
                input.setError(getString(R.string.key_invalid));
                return;
            }
            keymap.set(profile, action, s == null ? "" : s.toString());
            dialog.dismiss();
            buildAdvanced();
        }));
        dialog.show();
    }

    private TextView label(String text, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(getColor(color));
        t.setSingleLine();
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---- Buttons ---------------------------------------------------------

    private void tap(int id, Runnable action) {
        findViewById(id).setOnClickListener(v -> {
            if (!guardConnected()) return;
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            action.run();
        });
    }

    /** Fires once on press, then repeats while held. */
    @SuppressLint("ClickableViewAccessibility")
    private void hold(int id, long repeatMs, Runnable action) {
        View v = findViewById(id);
        Runnable[] repeater = new Runnable[1];
        repeater[0] = () -> {
            action.run();
            handler.postDelayed(repeater[0], repeatMs);
        };
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.setPressed(true);
                    if (!guardConnected()) return true;
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    action.run();
                    handler.postDelayed(repeater[0], 450);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    view.setPressed(false);
                    handler.removeCallbacks(repeater[0]);
                    return true;
            }
            return false;
        });
    }

    /**
     * Like {@link #hold} but scroll-friendly: a tap fires on release, holding starts repeating,
     * and a scroll (ACTION_CANCEL) fires nothing.
     */
    @SuppressLint("ClickableViewAccessibility")
    private void holdDeferred(View v, long repeatMs, Runnable action) {
        boolean[] fired = new boolean[1];
        Runnable[] repeater = new Runnable[1];
        repeater[0] = () -> {
            if (!remote.isConnected()) return;
            if (!fired[0]) v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            fired[0] = true;
            action.run();
            handler.postDelayed(repeater[0], repeatMs);
        };
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.setPressed(true);
                    fired[0] = false;
                    handler.postDelayed(repeater[0], 400);
                    return true;
                case MotionEvent.ACTION_UP:
                    view.setPressed(false);
                    handler.removeCallbacks(repeater[0]);
                    if (!fired[0] && guardConnected()) {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        action.run();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    view.setPressed(false);
                    handler.removeCallbacks(repeater[0]);
                    return true;
            }
            return false;
        });
    }

    private boolean guardConnected() {
        if (remote.isConnected()) return true;
        showConnectDialog();
        return false;
    }

    /** Phone volume keys control the PC volume while connected. */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (remote.isConnected()) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) { remote.media(Remote.MEDIA_VOL_UP); return true; }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { remote.media(Remote.MEDIA_VOL_DOWN); return true; }
        }
        return super.onKeyDown(keyCode, event);
    }


    // ---- Connection ------------------------------------------------------

    @Override
    public void onStateChanged() {
        int dot;
        String text;
        switch (remote.state()) {
            case CONNECTED:
                dot = R.color.dot_on; text = remote.hostName(); break;
            case CONNECTING:
                dot = R.color.dot_wait; text = getString(R.string.connecting); break;
            default:
                dot = R.color.dot_off; text = getString(R.string.tap_to_connect); break;
        }
        statusDot.setBackgroundTintList(ColorStateList.valueOf(getColor(dot)));
        statusText.setText(text);
        boolean wifi = remote.link() == Remote.Link.WIFI || (!remote.isConnected() && remote.lastWasWifi());
        statusIcon.setImageResource(wifi ? R.drawable.ic_wifi : R.drawable.ic_bluetooth);
        float alpha = remote.isConnected() ? 1f : 0.35f;
        controls.animate().alpha(alpha).setDuration(200);
        volumeRow.animate().alpha(alpha).setDuration(200);
    }

    private void ensureReady() {
        if (Build.VERSION.SDK_INT >= 31) {
            String[] perms = {Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE};
            for (String p : perms) {
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(perms, REQ_PERMS);
                    return;
                }
            }
        }
        BluetoothAdapter a = remote.adapter();
        // Wi-Fi works without Bluetooth, so only ask once, and not at all for Wi-Fi users.
        if (a != null && !a.isEnabled() && !remote.lastWasWifi() && !askingEnable && !askedEnable) {
            askingEnable = askedEnable = true;
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
        }
        remote.start();
    }

    private void enableBluetooth() {
        askingEnable = true;
        startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
    }

    @Override
    public void onConnectFailed() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.receiver_missing_title)
                .setMessage(remote.mode() == Remote.Mode.KEYBOARD && remote.link() != Remote.Link.WIFI
                        ? R.string.connect_failed : R.string.receiver_missing)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    @Override
    public void onCodeRejected(Remote.WifiPc pc) {
        remote.forgetCode(pc);
        askCode(pc, true);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode != REQ_PERMS) return;
        for (int r : results) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, R.string.need_permission, Toast.LENGTH_LONG).show();
                remote.start(); // Wi-Fi still works
                return;
            }
        }
        ensureReady();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_ENABLE) {
            askingEnable = false;
            if (resultCode == RESULT_OK) remote.start();
        } else if (requestCode == REQ_DISCOVERABLE && resultCode != RESULT_CANCELED) {
            String name = remote.adapter().getName();
            int steps = remote.mode() == Remote.Mode.KEYBOARD ? R.string.pair_steps : R.string.pair_steps_receiver;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.pair_title)
                    .setMessage(getString(steps, name))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        }
    }

    /** A row in the connect dialog; rows without an action are greyed-out notes. */
    private static final class Entry {
        final String label;
        final Runnable action;

        Entry(String label, Runnable action) {
            this.label = label;
            this.action = action;
        }

        @Override
        public String toString() { return label; }
    }

    private void showConnectDialog() {
        List<Entry> entries = new ArrayList<>();
        if (remote.isConnected()) entries.add(new Entry(getString(R.string.disconnect, remote.hostName()), remote::disconnect));
        Entry searching = new Entry(getString(R.string.wifi_searching), null);
        entries.add(searching);

        BluetoothAdapter a = remote.adapter();
        if (a != null && !a.isEnabled()) {
            entries.add(new Entry(getString(R.string.turn_on_bt), this::enableBluetooth));
        } else if (a != null) {
            // Computers first, then everything else that is paired.
            List<Entry> others = new ArrayList<>();
            for (BluetoothDevice d : a.getBondedDevices()) {
                if (remote.link() != Remote.Link.WIFI && d.equals(remote.host())) continue;
                BluetoothClass c = d.getBluetoothClass();
                boolean computer = c != null && c.getMajorDeviceClass() == BluetoothClass.Device.Major.COMPUTER;
                String n = d.getName() != null ? d.getName() : d.getAddress();
                if (computer) entries.add(new Entry(getString(R.string.pc_bluetooth, n), () -> remote.connect(d)));
                else others.add(new Entry(n, () -> remote.connect(d)));
            }
            entries.add(new Entry(getString(R.string.pair_new), () -> {
                Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120);
                startActivityForResult(i, REQ_DISCOVERABLE);
            }));
            entries.addAll(others);
        }

        ArrayAdapter<Entry> adapter = new ArrayAdapter<Entry>(this, android.R.layout.select_dialog_item, entries) {
            @Override
            public boolean areAllItemsEnabled() { return false; }

            @Override
            public boolean isEnabled(int position) { return getItem(position).action != null; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                v.setAlpha(isEnabled(position) ? 1f : 0.5f);
                return v;
            }
        };
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.connect_title)
                .setAdapter(adapter, (d, which) -> {
                    Runnable action = entries.get(which).action;
                    if (action != null) action.run();
                })
                .show();

        remote.discoverWifi(pcs -> {
            if (!dialog.isShowing()) return;
            int at = entries.indexOf(searching);
            entries.remove(searching);
            if (pcs.isEmpty()) entries.add(at, new Entry(getString(R.string.wifi_none), null));
            for (Remote.WifiPc pc : pcs) {
                boolean current = remote.link() == Remote.Link.WIFI && pc.name.equals(remote.hostName());
                if (!current) entries.add(at++, new Entry(getString(R.string.pc_wifi, pc.name), () -> connectWifi(pc)));
            }
            adapter.notifyDataSetChanged();
        });
    }

    private void connectWifi(Remote.WifiPc pc) {
        String code = remote.savedCode(pc);
        if (code == null) askCode(pc, false);
        else remote.connectWifi(pc, code);
    }

    private void askCode(Remote.WifiPc pc, boolean rejected) {
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setHint("XXXX-XXXX");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.code_title, pc.name))
                .setMessage(getString(rejected ? R.string.code_rejected : R.string.code_prompt, pc.name))
                .setView(box)
                .setPositiveButton(R.string.connect, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String code = input.getText().toString().replaceAll("[\\s-]", "").toUpperCase(java.util.Locale.US);
            if (code.length() != 8) {
                input.setError(getString(R.string.code_invalid));
                return;
            }
            dialog.dismiss();
            remote.connectWifi(pc, code);
        }));
        dialog.show();
    }
}
