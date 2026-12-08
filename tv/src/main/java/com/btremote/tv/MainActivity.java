package com.btremote.tv;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;

/** Shows the QR code and pairing code, plus a few settings. Usable with a TV remote or touch. */
public final class MainActivity extends Activity {
    private Config config;
    private boolean keepStopped;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String shown = "";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        config = Config.get(this);
        if (Build.VERSION.SDK_INT >= 31 && state == null
                && getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE}, 1);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!keepStopped) ReceiverService.start(this);
        render(0);
        handler.postDelayed(refresh, 1000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    /** Wi-Fi may connect (or a port problem show up) after the screen opened. */
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            if (!status().equals(shown)) render(-1);
            handler.postDelayed(this, 2000);
        }
    };

    private static String status() { return address() + " " + ReceiverService.problem; }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        render(-1);
    }

    /** focus: index of the button to focus, or -1 to keep the current one. */
    private void render(int focus) {
        if (isFinishing()) return;
        View focused = getCurrentFocus();
        if (focus < 0) focus = focused != null && focused.getTag() instanceof Integer ? (Integer) focused.getTag() : 0;

        boolean wide = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setPadding(dp(48), dp(27), dp(48), dp(27)); // TV-safe margins

        shown = status();
        String ip = address();
        if (ip != null) {
            ImageView qr = new ImageView(this);
            qr.setImageDrawable(qrCode("http://" + ip + ":" + ReceiverService.WEB_PORT + "/#k=" + config.code()));
            qr.setBackgroundColor(0xFFFFFFFF);
            qr.setPadding(dp(20), dp(20), dp(20), dp(20));
            qr.setContentDescription(getString(R.string.qr));
            page.addView(qr, new LinearLayout.LayoutParams(dp(250), dp(250)));
        }

        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = wide ? new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1)
                : new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(wide ? dp(44) : 0, wide ? 0 : dp(24), 0, 0);
        page.addView(side, lp);

        String problem = ReceiverService.problem;
        text(side, keepStopped ? getString(R.string.stopped) : problem != null ? problem
                : ip == null ? getString(R.string.no_network) : getString(R.string.ready, config.deviceName), 15, R.color.text_secondary);
        String code = config.code();
        TextView big = text(side, code.substring(0, 4) + "-" + code.substring(4), 38, R.color.accent);
        big.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        text(side, ip == null ? getString(R.string.how_android) : getString(R.string.how_browser, ip + ":" + ReceiverService.WEB_PORT) + "\n" + getString(R.string.how_android), 14, R.color.text_primary).setPadding(0, 0, 0, dp(10));

        boolean exact = Player.canSeekExactly(this);
        button(side, 0, focus, getString(exact ? R.string.seek_on : R.string.seek_off), this::seekAccess);
        button(side, 1, focus, getString(config.startOnBoot() ? R.string.boot_on : R.string.boot_off), () -> {
            config.setStartOnBoot(!config.startOnBoot());
            render(1);
        });
        if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH))
            button(side, 2, focus, getString(R.string.pair), this::pair);
        button(side, 3, focus, getString(R.string.new_code), () -> new AlertDialog.Builder(this)
                .setMessage(R.string.new_code_confirm)
                .setPositiveButton(R.string.new_code, (d, w) -> {
                    // Restarting also disconnects phones that used the old code.
                    config.newCode();
                    stopService(new Intent(this, ReceiverService.class));
                    if (!keepStopped) ReceiverService.start(this);
                    render(3);
                })
                .setNegativeButton(android.R.string.cancel, null).show());
        button(side, 4, focus, getString(keepStopped ? R.string.start : R.string.stop), () -> {
            keepStopped = !keepStopped;
            if (keepStopped) stopService(new Intent(this, ReceiverService.class));
            else ReceiverService.start(this);
            render(4);
        });

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(page);
        setContentView(scroll);
        View target = scroll.findViewWithTag(focus);
        if (target != null) target.requestFocus();
    }

    private TextView text(LinearLayout parent, String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(getResources().getColor(color, getTheme()));
        parent.addView(t);
        return t;
    }

    private void button(LinearLayout parent, int index, int focus, String label, Runnable action) {
        Button b = new Button(this, null, 0, R.style.RowButton);
        b.setText(label);
        b.setTag(index);
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(40));
        lp.topMargin = dp(5);
        parent.addView(b, lp);
    }

    private void seekAccess() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.seek_access)
                .setMessage(getString(R.string.seek_help, getPackageName()))
                .setPositiveButton(R.string.open_settings, (d, w) -> open(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void pair() {
        open(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120));
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (ActivityNotFoundException | SecurityException e) {
            new AlertDialog.Builder(this).setMessage(R.string.no_screen).setPositiveButton(android.R.string.ok, null).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (!keepStopped) ReceiverService.start(this); // starts Bluetooth if it was just allowed
    }

    private BitmapDrawable qrCode(String link) {
        boolean[][] dark = Qr.encode(link);
        Bitmap b = Bitmap.createBitmap(Qr.SIZE, Qr.SIZE, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < Qr.SIZE; y++)
            for (int x = 0; x < Qr.SIZE; x++) b.setPixel(x, y, dark[y][x] ? 0xFF000000 : 0xFFFFFFFF);
        BitmapDrawable d = new BitmapDrawable(getResources(), Bitmap.createScaledBitmap(b, Qr.SIZE * 16, Qr.SIZE * 16, false));
        d.setFilterBitmap(false);
        return d;
    }

    /** This device's address on the home network; Wi-Fi or cable before anything else. */
    private static String address() {
        String other = null;
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isPointToPoint()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLinkLocalAddress()) continue;
                    if (n.getName().startsWith("wlan") || n.getName().startsWith("eth")) return a.getHostAddress();
                    other = a.getHostAddress();
                }
            }
        } catch (SocketException ignored) {
        }
        return other;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
