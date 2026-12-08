package com.btremote.app;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Sends player commands to the PC over one of three links:
 * <ul>
 * <li>{@link Link#BT_KEYBOARD}: the phone poses as a Bluetooth keyboard (HID). Nothing to install on the PC.
 * Needs a phone whose firmware enables the HID-device profile ({@link Mode#KEYBOARD}).</li>
 * <li>{@link Link#BT_RECEIVER}: Bluetooth serial link to the "Player Remote" app on the PC.</li>
 * <li>{@link Link#WIFI}: TCP to the same receiver app, found by UDP broadcast, protected by a pairing code.</li>
 * </ul>
 * All links speak in HID usage codes, so callers don't care which one is active.
 */
@SuppressLint("MissingPermission") // permissions are checked by MainActivity before start()
public final class Remote {

    public interface Listener {
        void onStateChanged();

        /** A connection the user asked for failed. */
        default void onConnectFailed() { }

        /** The PC refused the Wi-Fi pairing code. */
        default void onCodeRejected(WifiPc pc) { }
    }

    public enum State { OFF, IDLE, CONNECTING, CONNECTED }

    /** How this phone talks Bluetooth, decided once from the firmware. */
    public enum Mode { KEYBOARD, RECEIVER }

    public enum Link { NONE, BT_KEYBOARD, BT_RECEIVER, WIFI }

    /** A PC running the receiver, found on the local network. */
    public static final class WifiPc {
        public final String name, address;
        public final int port;

        WifiPc(String name, String address, int port) {
            this.name = name;
            this.address = address;
            this.port = port;
        }
    }

    // Keyboard modifiers
    public static final int MOD_CTRL = 0x01, MOD_SHIFT = 0x02, MOD_ALT = 0x04;

    // Keyboard usages (HID usage page 0x07)
    public static final int KEY_F = 0x09, KEY_M = 0x10, KEY_N = 0x11, KEY_P = 0x13,
            KEY_ENTER = 0x28, KEY_SPACE = 0x2C, KEY_PAGE_UP = 0x4B, KEY_PAGE_DOWN = 0x4E,
            KEY_RIGHT = 0x4F, KEY_LEFT = 0x50, KEY_DOWN = 0x51, KEY_UP = 0x52;

    // Consumer usages (HID usage page 0x0C)
    public static final int MEDIA_NEXT = 0xB5, MEDIA_PREV = 0xB6, MEDIA_PLAY_PAUSE = 0xCD,
            MEDIA_MUTE = 0xE2, MEDIA_VOL_UP = 0xE9, MEDIA_VOL_DOWN = 0xEA;

    /** Must match the UUID the PC receiver registers. */
    static final UUID RECEIVER_UUID = UUID.fromString("6b9f1a2e-4c3d-4e8a-9b7c-2f5d8e1a0c47");

    /** Must match Discovery.Port in the PC receiver. */
    private static final int DISCOVERY_PORT = 8767;

    private static final int ID_KEYBOARD = 1, ID_CONSUMER = 2;

    private static final byte[] DESCRIPTOR = {
            // Keyboard, report ID 1: [modifiers, reserved, key x6]
            0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01, (byte) 0x85, ID_KEYBOARD,
            0x05, 0x07, 0x19, (byte) 0xE0, 0x29, (byte) 0xE7, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, (byte) 0x95, 0x08, (byte) 0x81, 0x02,
            (byte) 0x95, 0x01, 0x75, 0x08, (byte) 0x81, 0x01,
            (byte) 0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, (byte) 0x81, 0x00,
            (byte) 0xC0,
            // Consumer control, report ID 2: one 16-bit usage
            0x05, 0x0C, 0x09, 0x01, (byte) 0xA1, 0x01, (byte) 0x85, ID_CONSUMER,
            0x15, 0x00, 0x26, (byte) 0xFF, 0x03, 0x19, 0x00, 0x2A, (byte) 0xFF, 0x03,
            0x75, 0x10, (byte) 0x95, 0x01, (byte) 0x81, 0x00,
            (byte) 0xC0
    };

    private static final String PREF_LAST_HOST = "last_host", PREF_LAST_LINK = "last_link",
            PREF_LAST_WIFI = "last_wifi", PREF_CODE = "code_";

    private static Remote instance;

    public static synchronized Remote get(Context context) {
        if (instance == null) instance = new Remote(context.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final BluetoothAdapter adapter;
    private final SharedPreferences prefs;
    private final Mode mode;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private volatile BluetoothDevice host;
    private volatile String hostLabel;
    private volatile Link link = Link.NONE;
    private volatile State state = State.OFF;
    private Listener listener;

    // BT_KEYBOARD
    private BluetoothHidDevice hid;
    private boolean binding;
    private boolean registered;

    // BT_RECEIVER and WIFI: a byte stream to the receiver
    private Closeable stream;
    private OutputStream out;

    private Remote(Context app) {
        this.app = app;
        BluetoothManager bm = app.getSystemService(BluetoothManager.class);
        this.adapter = bm != null ? bm.getAdapter() : null;
        this.prefs = app.getSharedPreferences("remote", Context.MODE_PRIVATE);
        this.mode = keyboardSupported(app) ? Mode.KEYBOARD : Mode.RECEIVER;
    }

    /** Some vendors ship the HID-device service disabled; then nothing answers this intent. */
    private static boolean keyboardSupported(Context c) {
        Intent i = new Intent("android.bluetooth.IBluetoothHidDevice");
        return !c.getPackageManager().queryIntentServices(i, 0).isEmpty();
    }

    public BluetoothAdapter adapter() { return adapter; }
    public Mode mode() { return mode; }
    public State state() { return state; }
    public Link link() { return link; }
    public BluetoothDevice host() { return host; }
    public boolean isConnected() { return state == State.CONNECTED; }
    public String hostName() { return hostLabel; }
    public void setListener(Listener l) { listener = l; }
    public boolean lastWasWifi() { return "wifi".equals(prefs.getString(PREF_LAST_LINK, "")); }

    private boolean bluetoothOn() { return adapter != null && adapter.isEnabled(); }

    private static String nameOf(BluetoothDevice d) {
        String n = d.getName();
        return n != null ? n : d.getAddress();
    }

    /** Gets ready to connect and reconnects to the last PC. Safe to call repeatedly. */
    public void start() {
        if (state == State.OFF) setState(State.IDLE);
        if (mode == Mode.KEYBOARD && bluetoothOn() && hid == null && !binding) {
            binding = true;
            adapter.getProfileProxy(app, serviceListener, BluetoothProfile.HID_DEVICE);
        }
        if (state != State.IDLE) return;
        if (lastWasWifi()) reconnectWifi();
        else if (mode == Mode.RECEIVER) reconnectBluetooth();
        // KEYBOARD mode reconnects from onAppStatusChanged once the HID app is registered.
    }

    public void stop() {
        if (hid != null) {
            hid.unregisterApp();
            adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid);
        }
        hid = null;
        binding = false;
        registered = false;
        io.execute(this::closeStream);
        clearLink();
        setState(State.OFF);
    }

    // ---- Connecting ------------------------------------------------------

    public void connect(BluetoothDevice device) {
        connect(device, true);
    }

    private void connect(BluetoothDevice device, boolean userAsked) {
        if (mode == Mode.KEYBOARD) {
            if (hid == null || !registered) {
                if (userAsked) main.post(() -> { if (listener != null) listener.onConnectFailed(); });
                return;
            }
            io.execute(this::closeStream);
            BluetoothDevice current = host;
            if (link == Link.BT_KEYBOARD && current != null && !current.equals(device)) hid.disconnect(current);
            setState(State.CONNECTING);
            if (!hid.connect(device)) setState(State.IDLE);
            return;
        }
        if (state == State.CONNECTING) return;
        setState(State.CONNECTING);
        io.execute(() -> {
            closeStream();
            BluetoothSocket s = null;
            try {
                s = device.createRfcommSocketToServiceRecord(RECEIVER_UUID);
                s.connect();
                synchronized (this) {
                    stream = s;
                    out = s.getOutputStream();
                }
                sendLine("NAME " + deviceName());
                host = device;
                hostLabel = nameOf(device);
                link = Link.BT_RECEIVER;
                prefs.edit().putString(PREF_LAST_HOST, device.getAddress()).putString(PREF_LAST_LINK, "bt").apply();
                setState(State.CONNECTED);
                watch(s.getInputStream(), s);
            } catch (IOException e) {
                if (s != null) try { s.close(); } catch (IOException ignored) { }
                setState(State.IDLE);
                if (userAsked) main.post(() -> { if (listener != null) listener.onConnectFailed(); });
            }
        });
    }

    public void connectWifi(WifiPc pc, String code) {
        connectWifi(pc, code, true);
    }

    private void connectWifi(WifiPc pc, String code, boolean userAsked) {
        if (state == State.CONNECTING) return;
        setState(State.CONNECTING);
        io.execute(() -> {
            closeStream();
            if (link == Link.BT_KEYBOARD && hid != null && host != null) hid.disconnect(host);
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(pc.address, pc.port), 4000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(5000);
                OutputStream o = s.getOutputStream();
                o.write(("HELLO " + code + "\n").getBytes(StandardCharsets.US_ASCII));
                o.flush();
                String reply = readLine(s.getInputStream());
                if (reply == null || !reply.startsWith("OK")) {
                    s.close();
                    setState(State.IDLE);
                    if (userAsked) main.post(() -> {
                        if (listener == null) return;
                        if ("DENIED".equals(reply)) listener.onCodeRejected(pc);
                        else listener.onConnectFailed();
                    });
                    return;
                }
                s.setSoTimeout(0);
                synchronized (this) {
                    stream = s;
                    out = o;
                }
                sendLine("NAME " + deviceName());
                host = null;
                hostLabel = pc.name;
                link = Link.WIFI;
                prefs.edit().putString(PREF_CODE + pc.name, code)
                        .putString(PREF_LAST_WIFI, pc.name).putString(PREF_LAST_LINK, "wifi").apply();
                setState(State.CONNECTED);
                main.postDelayed(pinger, 15000);
                watch(s.getInputStream(), s);
            } catch (IOException e) {
                try { s.close(); } catch (IOException ignored) { }
                setState(State.IDLE);
                if (userAsked) main.post(() -> { if (listener != null) listener.onConnectFailed(); });
            }
        });
    }

    /** The PC drops Wi-Fi clients after 45 s of silence. */
    private final Runnable pinger = new Runnable() {
        @Override
        public void run() {
            if (link != Link.WIFI) return;
            sendLine("PING");
            main.postDelayed(this, 15000);
        }
    };

    public String savedCode(WifiPc pc) {
        return prefs.getString(PREF_CODE + pc.name, null);
    }

    public void forgetCode(WifiPc pc) {
        prefs.edit().remove(PREF_CODE + pc.name).apply();
    }

    public void disconnect() {
        if (link == Link.BT_KEYBOARD) {
            BluetoothDevice d = host;
            if (hid != null && d != null) hid.disconnect(d);
        } else {
            io.execute(() -> {
                closeStream();
                clearLink();
                setState(State.IDLE);
            });
        }
    }

    private void reconnectBluetooth() {
        String addr = prefs.getString(PREF_LAST_HOST, null);
        if (!bluetoothOn() || addr == null || !BluetoothAdapter.checkBluetoothAddress(addr)) return;
        BluetoothDevice d = adapter.getRemoteDevice(addr);
        if (d.getBondState() == BluetoothDevice.BOND_BONDED) connect(d, false);
    }

    private void reconnectWifi() {
        String name = prefs.getString(PREF_LAST_WIFI, null);
        if (name == null) return;
        String code = prefs.getString(PREF_CODE + name, null);
        if (code == null) return;
        discoverWifi(pcs -> {
            if (state != State.IDLE) return;
            for (WifiPc pc : pcs) if (pc.name.equals(name)) { connectWifi(pc, code, false); return; }
        });
    }

    // ---- Wi-Fi discovery -------------------------------------------------

    /** Broadcasts "BTREMOTE?" and collects answers for ~1.5 s. Result is delivered on the main thread. */
    public void discoverWifi(Consumer<List<WifiPc>> result) {
        new Thread(() -> {
            List<WifiPc> found = new ArrayList<>();
            Set<String> names = new LinkedHashSet<>();
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setBroadcast(true);
                socket.setSoTimeout(250);
                byte[] query = "BTREMOTE?".getBytes(StandardCharsets.US_ASCII);
                byte[] buf = new byte[512];
                long end = System.currentTimeMillis() + 1500;
                int sends = 0;
                while (System.currentTimeMillis() < end) {
                    if (sends < 3) { // a few tries: UDP broadcasts get lost on busy Wi-Fi
                        for (InetAddress b : broadcastAddresses())
                            socket.send(new DatagramPacket(query, query.length, b, DISCOVERY_PORT));
                        sends++;
                    }
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        socket.receive(p);
                        // "BTREMOTE 1 <line port> <web port> <pc name>"
                        String[] f = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim().split(" ", 5);
                        if (f.length == 5 && f[0].equals("BTREMOTE") && names.add(f[4]))
                            found.add(new WifiPc(f[4], p.getAddress().getHostAddress(), Integer.parseInt(f[2])));
                    } catch (SocketTimeoutException ignored) {
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
            main.post(() -> result.accept(found));
        }, "discovery").start();
    }

    private static List<InetAddress> broadcastAddresses() {
        List<InetAddress> list = new ArrayList<>();
        try {
            list.add(InetAddress.getByName("255.255.255.255"));
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses())
                    if (a.getBroadcast() != null) list.add(a.getBroadcast());
            }
        } catch (IOException ignored) {
        }
        return list;
    }

    // ---- Sending ---------------------------------------------------------

    /** Press and release a key (with optional modifiers). */
    public void key(int modifiers, int keyCode) {
        if (link == Link.BT_KEYBOARD) {
            sendReports(ID_KEYBOARD, new byte[]{(byte) modifiers, 0, (byte) keyCode, 0, 0, 0, 0, 0}, new byte[8]);
        } else {
            sendLine("K " + modifiers + " " + keyCode);
        }
    }

    /** Press and release a media key (volume, play/pause, ...). */
    public void media(int usage) {
        if (link == Link.BT_KEYBOARD) {
            sendReports(ID_CONSUMER, new byte[]{(byte) usage, (byte) (usage >> 8)}, new byte[2]);
        } else {
            sendLine("M " + usage);
        }
    }

    private void sendReports(int id, byte[] down, byte[] up) {
        final BluetoothHidDevice h = hid;
        final BluetoothDevice d = host;
        if (h == null || d == null) return;
        io.execute(() -> {
            h.sendReport(d, id, down);
            try { Thread.sleep(12); } catch (InterruptedException ignored) { }
            h.sendReport(d, id, up);
        });
    }

    /**
     * The phone's user-visible name ("My Phone"), shown in the PC's tray. Not the Bluetooth name,
     * which apps sometimes overwrite with junk.
     */
    private String deviceName() {
        String n = android.provider.Settings.Global.getString(app.getContentResolver(), android.provider.Settings.Global.DEVICE_NAME);
        if (n == null || n.trim().isEmpty()) n = android.os.Build.MODEL;
        n = n.replaceAll("[\\r\\n]", " ").trim();
        return n.length() > 40 ? n.substring(0, 40) : n;
    }

    private void sendLine(String line) {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        io.execute(() -> {
            OutputStream o;
            synchronized (this) { o = out; }
            if (o == null) return;
            try {
                o.write(bytes);
                o.flush();
            } catch (IOException e) {
                lostConnection();
            }
        });
    }

    /** Blocks on the link's input so we notice right away when the PC goes away. */
    private void watch(InputStream in, Closeable s) {
        new Thread(() -> {
            try {
                byte[] buf = new byte[64];
                while (in.read(buf) >= 0) { /* receiver sends nothing after the handshake; just wait */ }
            } catch (IOException ignored) {
            }
            synchronized (this) { if (stream != s) return; }
            lostConnection();
        }, "link-watch").start();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') if (c != '\r') sb.append((char) c);
        return c < 0 && sb.length() == 0 ? null : sb.toString();
    }

    private void lostConnection() {
        closeStream();
        clearLink();
        setState(State.IDLE);
    }

    private void clearLink() {
        host = null;
        hostLabel = null;
        link = Link.NONE;
        main.removeCallbacks(pinger);
    }

    private synchronized void closeStream() {
        if (stream != null) try { stream.close(); } catch (IOException ignored) { }
        stream = null;
        out = null;
    }

    private void setState(State s) {
        state = s;
        main.post(() -> { if (listener != null) listener.onStateChanged(); });
    }

    // ---- Bluetooth keyboard (HID) ----------------------------------------

    private final BluetoothProfile.ServiceListener serviceListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            binding = false;
            hid = (BluetoothHidDevice) proxy;
            BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                    "Player Remote", "Media remote", "Player Remote",
                    BluetoothHidDevice.SUBCLASS1_KEYBOARD, DESCRIPTOR);
            hid.registerApp(sdp, null, null, app.getMainExecutor(), callback);
        }

        @Override
        public void onServiceDisconnected(int profile) {
            hid = null;
            binding = false;
            registered = false;
            if (link == Link.BT_KEYBOARD) {
                clearLink();
                setState(State.IDLE);
            }
        }
    };

    private final BluetoothHidDevice.Callback callback = new BluetoothHidDevice.Callback() {
        @Override
        public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean reg) {
            registered = reg;
            if (!reg) {
                if (link == Link.BT_KEYBOARD) {
                    clearLink();
                    setState(State.IDLE);
                }
                return;
            }
            if (state != State.IDLE) return;
            if (pluggedDevice != null) connect(pluggedDevice, false);
            else if (!lastWasWifi()) reconnectBluetooth();
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice device, int s) {
            if (s == BluetoothProfile.STATE_CONNECTED) {
                io.execute(Remote.this::closeStream);
                host = device;
                hostLabel = nameOf(device);
                link = Link.BT_KEYBOARD;
                prefs.edit().putString(PREF_LAST_HOST, device.getAddress()).putString(PREF_LAST_LINK, "bt").apply();
                setState(State.CONNECTED);
            } else if (s == BluetoothProfile.STATE_CONNECTING) {
                if (link == Link.NONE) setState(State.CONNECTING);
            } else if (s == BluetoothProfile.STATE_DISCONNECTED) {
                if (link == Link.BT_KEYBOARD && device.equals(host)) {
                    clearLink();
                    setState(State.IDLE);
                } else if (link == Link.NONE && state == State.CONNECTING) {
                    setState(State.IDLE);
                }
            }
        }

        @Override
        public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            if (hid == null) return;
            if (id == ID_KEYBOARD) hid.replyReport(device, type, id, new byte[8]);
            else if (id == ID_CONSUMER) hid.replyReport(device, type, id, new byte[2]);
            else hid.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID);
        }

        @Override
        public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
            // Keyboard LED state etc. – nothing to do, just acknowledge.
            if (hid != null) hid.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS);
        }
    };
}
