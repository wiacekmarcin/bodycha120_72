package pl.mieszkanie.ekran;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zastępczy serwer gier dla tabletów, gdy nie ma Home Assistant (np. hotspot telefonu).
 *
 * Ten sam protokół co Kiosk Center (ha_kiosk_center, protocol.py), ale tylko gry: odpowiedź na
 * rozgłoszenie "discover" (UDP_PORT) z polem backup=true, powitanie, ping, dobieranie graczy
 * (GameLobby) i przekazywanie ruchów. Tablety wybierają Kiosk Center, gdy odpowiada, a ten
 * serwer tylko w razie jego braku. Wiadomości głosowych i komunikatów ten serwer nie obsługuje.
 */
public class GameService extends Service {
    static final String ACTION_STOP = "pl.mieszkanie.ekran.GRY_STOP";
    static final int TCP_PORT = 47700;
    static final int UDP_PORT = 47701;
    private static final String TAG = "SerwerGier";
    private static final String CHANNEL = "gry";
    private static final int IDLE_MS = 120_000;         // tablet wysyła ping co 45 s
    private static final int MAX_LINE = 256 * 1024;

    static volatile boolean running;
    static volatile String lastError = "";
    private static final Map<String, Conn> CONNS = new ConcurrentHashMap<>();
    private static GameLobby lobby = new GameLobby();

    private ServerSocket server;
    private DatagramSocket udp;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;

    /** Połączenie jednego tabletu. */
    private static final class Conn {
        final String name;
        final Socket socket;
        final OutputStream out;

        Conn(String name, Socket socket) throws IOException {
            this.name = name;
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        synchronized void send(JSONObject frame) throws IOException {
            out.write((frame.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    static String statusText() {
        if (!running) {
            return "Serwer gier wyłączony." + (lastError.isEmpty() ? "" : "\n" + lastError);
        }
        List<String> names = new ArrayList<>(CONNS.keySet());
        java.util.Collections.sort(names);
        StringBuilder sb = new StringBuilder("Serwer gier działa.\nTablety: ");
        sb.append(names.isEmpty() ? "brak" : String.join(", ", names)).append('\n');
        synchronized (GameService.class) {
            sb.append("Trwające partie: ").append(lobby.playing())
                    .append(", oczekujący gracze: ").append(lobby.waitingCount());
        }
        return sb.toString();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) {
            return START_NOT_STICKY;
        }
        lastError = "";
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(2, buildNotification());
        }
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(TCP_PORT));
            udp = new DatagramSocket(null);
            udp.setReuseAddress(true);
            udp.setBroadcast(true);
            udp.bind(new InetSocketAddress(UDP_PORT));
        } catch (IOException e) {
            Log.e(TAG, "porty", e);
            lastError = "Nie udało się uruchomić serwera: " + e.getMessage();
            stopSelf();
            return START_NOT_STICKY;
        }
        synchronized (GameService.class) {
            lobby = new GameLobby();
        }
        running = true;
        new Thread(this::acceptLoop, "gry-tcp").start();
        new Thread(this::discoveryLoop, "gry-udp").start();
        WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
        if (wifi != null) {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "gry");
            wifiLock.acquire();
            multicastLock = wifi.createMulticastLock("gry");    // rozgłoszenia przy wygaszonym ekranie
            multicastLock.acquire();
        }
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ekran:gry");
        wakeLock.acquire(6 * 60 * 60 * 1000L);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        closeQuietly(server);
        if (udp != null) {
            udp.close();
        }
        for (Conn c : CONNS.values()) {
            closeQuietly(c.socket);
        }
        CONNS.clear();
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        if (multicastLock != null && multicastLock.isHeld()) {
            multicastLock.release();
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    // --- odnajdywanie ----------------------------------------------------------------------
    private void discoveryLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                udp.receive(p);
                JSONObject msg = new JSONObject(new String(p.getData(), 0, p.getLength(),
                        StandardCharsets.UTF_8));
                if (!"discover".equals(msg.optString("type"))) {
                    continue;
                }
                byte[] reply = new JSONObject().put("type", "center").put("tcp", TCP_PORT)
                        .put("name", "Telefon " + Build.MODEL).put("backup", true)
                        .toString().getBytes(StandardCharsets.UTF_8);
                udp.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
            } catch (IOException | JSONException e) {
                if (running) {
                    Log.d(TAG, "udp: " + e);
                }
            }
        }
    }

    // --- połączenia ------------------------------------------------------------------------
    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                new Thread(() -> client(s), "gry-tablet").start();
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept", e);
                }
            }
        }
    }

    private void client(Socket s) {
        Conn conn = null;
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(15_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            JSONObject hello = readFrame(in);
            String name = hello == null ? "" : hello.optString("name").trim();
            if (hello == null || !"hello".equals(hello.optString("type")) || name.isEmpty()) {
                return;
            }
            s.setSoTimeout(IDLE_MS);
            conn = new Conn(name, s);
            Conn old = CONNS.put(name, conn);
            if (old != null) {
                closeQuietly(old.socket);
                synchronized (GameService.class) {
                    deliver(lobby.drop(name));
                }
            }
            conn.send(new JSONObject().put("type", "welcome")
                    .put("tablet", new JSONObject().put("id", name).put("name", name))
                    .put("center", new JSONObject().put("backup", true)));
            Log.i(TAG, "Połączony: " + name);
            JSONObject frame;
            while (running && (frame = readFrame(in)) != null) {
                handle(conn, frame);
            }
        } catch (IOException | JSONException e) {
            Log.d(TAG, "tablet: " + e);
        } finally {
            closeQuietly(s);
            if (conn != null && CONNS.remove(conn.name, conn)) {
                Log.i(TAG, "Rozłączony: " + conn.name);
                try {
                    synchronized (GameService.class) {
                        deliver(lobby.drop(conn.name));
                    }
                } catch (JSONException e) {
                    Log.w(TAG, "rozłączenie", e);
                }
            }
        }
    }

    private void handle(Conn conn, JSONObject f) throws JSONException, IOException {
        String game = f.optString("game");
        switch (f.optString("type")) {
            case "ping":
                conn.send(new JSONObject().put("type", "pong"));
                break;
            case "game_request":
                synchronized (GameService.class) {
                    deliver(lobby.request(conn.name, game, f.optString("nick")));
                }
                break;
            case "game_side":
                synchronized (GameService.class) {
                    deliver(lobby.side(conn.name, game, f.optInt("side", -1)));
                }
                break;
            case "game_cancel":
                synchronized (GameService.class) {
                    deliver(lobby.cancel(conn.name, game));
                }
                break;
            case "game":
                JSONObject msg = f.optJSONObject("msg");
                if (msg == null) {
                    break;
                }
                if ("leave".equals(msg.optString("type"))) {
                    synchronized (GameService.class) {
                        lobby.left(msg.optString("session"));
                    }
                }
                f.put("from", conn.name);
                sendTo(f.optString("to"), f);
                break;
            default:                        // status i inne ramki dla Kiosk Center
                break;
        }
    }

    private static void deliver(List<GameLobby.Out> frames) {
        for (GameLobby.Out o : frames) {
            sendTo(o.to, o.frame);
        }
    }

    private static void sendTo(String name, JSONObject frame) {
        Conn c = CONNS.get(name);
        if (c == null) {
            return;
        }
        try {
            c.send(frame);
        } catch (IOException e) {
            closeQuietly(c.socket);         // wątek tego tabletu posprząta
        }
    }

    /** Linia JSON i ewentualne dane (pole size) - dane są pomijane. Null - koniec połączenia. */
    private static JSONObject readFrame(InputStream in) throws IOException, JSONException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(256);
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) {
                return null;
            }
            line.write(c);
            if (line.size() > MAX_LINE) {
                throw new IOException("za długi nagłówek");
            }
        }
        JSONObject f = new JSONObject(new String(line.toByteArray(), StandardCharsets.UTF_8));
        for (long left = f.optLong("size", 0); left > 0; left--) {
            if (in.read() < 0) {
                return null;
            }
        }
        return f;
    }

    // --- powiadomienie ---------------------------------------------------------------------
    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Serwer gier",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, GameService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("Serwer gier dla tabletów")
                .setContentText("Działa, gdy tablety nie widzą Home Assistant.")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        "Zatrzymaj", stop).build())
                .build();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException e) {
                // nic
            }
        }
    }
}
