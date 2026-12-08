package com.btremote.tv;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Same protocol as the PC receivers:
 * TCP 8765 web remote, TCP 8766 Android app over Wi-Fi, UDP 8767 discovery, and Bluetooth RFCOMM.
 */
public final class ReceiverService extends Service {
    static final int WEB_PORT = 8765;
    private static final int LINE_PORT = 8766, DISCOVERY_PORT = 8767;
    /** Must match Remote.RECEIVER_UUID in the phone app. */
    private static final UUID SERVICE_ID = UUID.fromString("6b9f1a2e-4c3d-4e8a-9b7c-2f5d8e1a0c47");
    private static final String TAG = "PlayerRemoteTV", CHANNEL = "receiver";

    /** Null until something goes wrong; shown on the main screen. */
    static volatile String problem;

    static void start(Context c) {
        Intent i = new Intent(c, ReceiverService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    private interface Task { void run() throws IOException; }

    private final List<Closeable> open = new ArrayList<>();
    // A fixed ceiling, so nobody on the network can exhaust the TV with idle connections.
    private final ExecutorService clients = new ThreadPoolExecutor(0, 32, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
    private Config config;
    private Player player;
    private WifiManager.MulticastLock multicast;
    private volatile boolean running; // per instance: a stopped service's threads must not see its successor
    private boolean bluetoothStarted;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        problem = null;
        config = Config.get(this);
        player = new Player(this);
        startForeground(1, notification());

        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) { // without this, many devices drop the phone's search broadcast
            multicast = wifi.createMulticastLock(TAG);
            multicast.acquire();
        }
        thread("web", () -> accept(WEB_PORT, this::serveWeb));
        thread("lines", () -> accept(LINE_PORT, this::serveLines));
        thread("discovery", this::discovery);
    }

    /** Also called each time the app opens, so Bluetooth starts once its permission is granted. */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!bluetoothStarted && (Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)) {
            bluetoothStarted = true;
            new Thread(this::bluetooth, "bluetooth").start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        synchronized (open) {
            for (Closeable c : open) close(c);
            open.clear();
        }
        clients.shutdownNow();
        if (multicast != null) multicast.release();
        super.onDestroy();
    }

    private Notification notification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_MIN));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this).setPriority(Notification.PRIORITY_MIN);
        }
        return b.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notification))
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true).build();
    }

    private void thread(String name, Task task) {
        new Thread(() -> {
            try {
                task.run();
            } catch (IOException e) {
                if (!running) return;
                Log.w(TAG, name, e);
                problem = getString(R.string.problem, e.getMessage());
            }
        }, name).start();
    }

    /** Remembers a socket so onDestroy can close it. False if we're already stopping. */
    private boolean track(Closeable c) {
        synchronized (open) {
            if (running) return open.add(c);
        }
        close(c);
        return false;
    }

    private void untrack(Closeable c) {
        synchronized (open) { open.remove(c); }
        close(c);
    }

    private static void close(Closeable c) {
        try { c.close(); } catch (IOException ignored) { }
    }

    // ---- Wi-Fi -----------------------------------------------------------

    private interface Handler { void serve(Socket s, InputStream in, OutputStream out) throws IOException; }

    private void accept(int port, Handler handler) throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        if (!track(server)) return;
        while (running) {
            Socket s = server.accept();
            try {
                clients.execute(() -> {
                    if (!track(s)) return;
                    try {
                        s.setTcpNoDelay(true);
                        handler.serve(s, new BufferedInputStream(s.getInputStream()), s.getOutputStream());
                    } catch (IOException ignored) { // phones drop connections all the time
                    } finally {
                        untrack(s);
                    }
                });
            } catch (RejectedExecutionException tooMany) {
                close(s);
            }
        }
    }

    private static String ip(Socket s) { return s.getInetAddress().getHostAddress(); }

    /** Phone app: "HELLO code", then command lines. */
    private void serveLines(Socket s, InputStream in, OutputStream out) throws IOException {
        s.setSoTimeout(5000);
        String hello = readLine(in);
        if (hello == null) return;
        boolean ok = hello.startsWith("HELLO ") && config.allow(ip(s), hello.substring(6));
        out.write((ok ? "OK " + config.deviceName + "\n" : "DENIED\n").getBytes(StandardCharsets.UTF_8));
        if (!ok) return;
        s.setSoTimeout(45000); // the app pings every 15 s; silence means it's gone
        runLines(in);
    }

    private void runLines(InputStream in) throws IOException {
        for (String line; (line = readLine(in)) != null; ) player.execute(line); // ignores NAME and PING
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) >= 0; ) {
            if (c == '\n') {
                String line = b.toString("UTF-8");
                return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            }
            if (b.size() >= 4096) throw new IOException("line too long");
            b.write(c);
        }
        return null;
    }

    private void discovery() throws IOException {
        DatagramSocket socket = new DatagramSocket(null);
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(DISCOVERY_PORT));
        if (!track(socket)) return;
        byte[] reply = ("BTREMOTE 1 " + LINE_PORT + " " + WEB_PORT + " " + config.deviceName).getBytes(StandardCharsets.UTF_8);
        byte[] buf = new byte[64];
        while (running) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            socket.receive(p);
            if (!new String(buf, 0, p.getLength(), StandardCharsets.US_ASCII).trim().equals("BTREMOTE?")) continue;
            try {
                socket.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
            } catch (IOException ignored) { // that phone isn't reachable; keep answering others
            }
        }
    }

    // ---- Web remote ------------------------------------------------------

    private void serveWeb(Socket s, InputStream in, OutputStream out) throws IOException {
        s.setSoTimeout(30000);
        for (String request; (request = readLine(in)) != null; ) {
            String[] first = request.split(" ");
            if (first.length != 3) return;
            Map<String, String> headers = new HashMap<>();
            for (String h; (h = readLine(in)) != null && !h.isEmpty(); ) {
                int colon = h.indexOf(':');
                if (colon > 0) headers.put(h.substring(0, colon).trim().toLowerCase(Locale.ROOT), h.substring(colon + 1).trim());
                if (headers.size() > 64) return;
            }
            int length;
            try {
                length = headers.containsKey("content-length") ? Integer.parseInt(headers.get("content-length")) : 0;
            } catch (NumberFormatException e) {
                return;
            }
            if (length < 0 || length > 4096 || headers.containsKey("transfer-encoding")) return;
            byte[] body = new byte[length];
            for (int n = 0, r; n < length; n += r) if ((r = in.read(body, n, length - n)) < 0) return;

            String path = first[1].split("\\?")[0];
            if (first[0].equals("GET")) get(out, path);
            else if (first[0].equals("POST")) post(out, path, ip(s), headers.get("x-key"), new String(body, StandardCharsets.UTF_8));
            else return;
            if ("close".equalsIgnoreCase(headers.get("connection")) || !first[2].equals("HTTP/1.1")) return;
        }
    }

    private void get(OutputStream out, String path) throws IOException {
        if (path.equals("/") || path.equals("/index.html")) reply(out, "200 OK", "text/html; charset=utf-8", asset("remote.html"));
        else if (path.equals("/icon.png")) reply(out, "200 OK", "image/png", asset("icon.png"));
        else reply(out, "404 Not Found", "text/plain", new byte[0]);
    }

    private void post(OutputStream out, String path, String ip, String key, String body) throws IOException {
        if (config.isBlocked(ip)) {
            reply(out, "429 Too Many Requests", "text/plain", new byte[0]);
        } else if (!config.allow(ip, key)) {
            reply(out, "401 Unauthorized", "text/plain", new byte[0]);
        } else if (path.equals("/api/hello")) {
            try {
                String json = new JSONObject().put("name", config.deviceName).put("keys", new JSONObject()).put("tv", true).toString();
                reply(out, "200 OK", "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
            } catch (JSONException e) {
                throw new IOException(e);
            }
        } else if (path.equals("/api/cmd")) {
            for (String line : body.split("\n")) player.execute(line);
            reply(out, "200 OK", "text/plain", new byte[0]);
        } else {
            reply(out, "404 Not Found", "text/plain", new byte[0]);
        }
    }

    private static void reply(OutputStream out, String status, String type, byte[] body) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        b.write(body);
        b.writeTo(out);
        out.flush();
    }

    private byte[] asset(String name) throws IOException {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return b.toByteArray();
        }
    }

    // ---- Bluetooth -------------------------------------------------------

    @SuppressLint("MissingPermission") // checked in onStartCommand
    private void bluetooth() {
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        while (running && adapter != null) {
            BluetoothServerSocket server = null;
            try {
                if (adapter.isEnabled()) {
                    server = adapter.listenUsingRfcommWithServiceRecord("Player Remote", SERVICE_ID);
                    if (!track(server)) return;
                    while (running) serveBluetooth(server.accept());
                }
            } catch (IOException | SecurityException e) { // Bluetooth was turned off, or the permission removed
                if (running) Log.w(TAG, "bluetooth", e);
            } finally {
                if (server != null) untrack(server);
            }
            try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
        }
    }

    @SuppressLint("MissingPermission")
    private void serveBluetooth(BluetoothSocket s) {
        if (s.getRemoteDevice().getBondState() != BluetoothDevice.BOND_BONDED) {
            close(s);
            return;
        }
        try {
            clients.execute(() -> {
                if (!track(s)) return;
                try {
                    runLines(new BufferedInputStream(s.getInputStream()));
                } catch (IOException ignored) { // phone went away
                } finally {
                    untrack(s);
                }
            });
        } catch (RejectedExecutionException tooMany) {
            close(s);
        }
    }
}
