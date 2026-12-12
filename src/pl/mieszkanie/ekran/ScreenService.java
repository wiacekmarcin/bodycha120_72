package pl.mieszkanie.ekran;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Udostępnianie ekranu jako wideo H.264 (usługa pierwszoplanowa typu mediaProjection).
 *
 * Przechwytywanie: MediaProjection -> ekran wirtualny rysujący wprost na powierzchnię
 * sprzętowego kodera H.264 (bez kopiowania klatek, bez dźwięku). Profil Baseline, żeby
 * odtworzyły go też stare tablety (Galaxy Tab 3, Android 7).
 *
 * Strumień: tablet łączy się z PORT i wysyła "GET /h264 ...". Odpowiedź to "EKRAN264 1\n",
 * potem wiadomości [typ:1 bajt][czas_us:8][długość:4][dane]:
 *   1 - konfiguracja kodera (SPS+PPS) poprzedzona szerokością i wysokością (2 x int),
 *   2 - klatka kluczowa, 3 - zwykła klatka,
 *   4 - znak życia bez danych, gdy od 2 s nie ma nowych klatek (obraz stoi).
 * Nowy tablet dostaje konfigurację i najbliższą klatkę kluczową (koder dostaje prośbę
 * o klatkę kluczową). Tablet, który nie nadąża, gubi klatki do następnej kluczowej.
 * Gdy ekran stoi, koder powtarza ostatnią klatkę (KEY_REPEAT_PREVIOUS_FRAME_AFTER) tylko
 * kilka razy; tablet dołączający w takiej chwili dostaje klatkę z nowo uruchomionego kodera.
 *
 * Rozgłoszenie UDP co sekundę na BEACON_PORT (JSON app/name/port/codec) - tablety
 * w trybie "Odbiór obrazu" znajdują telefon same, także w hotspocie telefonu.
 * Obrót telefonu albo zmiana jakości: nowy koder w nowym rozmiarze.
 */
public class ScreenService extends Service {
    static final String ACTION_STOP = "pl.mieszkanie.ekran.STOP";
    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    static final String EXTRA_QUALITY = "quality";
    static final int PORT = 8090;
    static final int BEACON_PORT = 47800;
    static final byte MSG_CONFIG = 1, MSG_KEY = 2, MSG_FRAME = 3, MSG_ALIVE = 4;
    private static final String TAG = "EkranNaTablety";
    private static final String CHANNEL = "ekran";
    // jakość: najdłuższy bok (px), bitrate (bit/s), klatki na sekundę
    private static final int[][] QUALITY = {{960, 1_500_000, 24}, {1280, 3_000_000, 30},
            {1280, 5_000_000, 30}};
    private static final int CLIENT_QUEUE = 45;     // ok. 1,5 s wideo w kolejce tabletu

    static volatile boolean running;
    static volatile int width;
    static volatile int height;
    static volatile float fps;
    static volatile String lastError = "";
    private static volatile int requestedQuality = -1;
    private static final List<Client> CLIENTS = new CopyOnWriteArrayList<>();

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay display;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private HandlerThread controlThread;
    private Handler control;
    private Thread drainThread;
    private ServerSocket server;
    private DatagramSocket beaconSocket;
    private WifiManager.WifiLock wifiLock;
    private volatile long lastFrameAt;         // ostatnia klatka z kodera (uptime, ms)
    private volatile byte[] config;            // SPS+PPS bieżącego kodera
    private int quality = 1;
    private boolean landscape;
    private int framesInWindow;
    private long windowStart;

    /** Jeden tablet: kolejka wiadomości i wątek wysyłający. */
    private static final class Client {
        final Socket socket;
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(CLIENT_QUEUE);
        volatile boolean waitKey = true;        // po starcie albo zgubieniu - czekaj na kluczową
        volatile boolean closed;

        Client(Socket s) {
            socket = s;
        }
    }

    static void requestQuality(int q) {
        requestedQuality = q;
    }

    static int clients() {
        return CLIENTS.size();
    }

    static String statusText() {
        if (!running) {
            String err = lastError == null || lastError.isEmpty() ? "" : "\n" + lastError;
            return "Udostępnianie wyłączone." + err;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "Udostępniam wideo %dx%d, %.0f kl./s%n", width, height, fps));
        sb.append("Odbierające tablety: ").append(clients()).append('\n');
        List<String> ips = localAddresses();
        sb.append(ips.isEmpty() ? "Brak sieci Wi-Fi!" : "Adres telefonu: " + String.join(", ", ips));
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
        quality = Math.max(0, Math.min(QUALITY.length - 1, intent.getIntExtra(EXTRA_QUALITY, 1)));
        // Android 14+: najpierw usługa pierwszoplanowa, dopiero potem MediaProjection
        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        @SuppressWarnings("deprecation")
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        int code = intent.getIntExtra(EXTRA_CODE, 0);
        try {
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
        } catch (Exception e) {
            Log.e(TAG, "getMediaProjection", e);
            projection = null;
        }
        if (projection == null) {
            lastError = "Nie udało się uruchomić przechwytywania ekranu.";
            stopSelf();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(ScreenService.this::stopSelf);   // zatrzymanie z paska systemu
            }
        }, main);
        controlThread = new HandlerThread("sterowanie");
        controlThread.start();
        control = new Handler(controlThread.getLooper());
        running = true;
        control.post(this::startEncoder);
        control.postDelayed(watchdog, 1000);
        startServer();
        startBeacon();
        WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
        if (wifi != null) {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "ekran");
            wifiLock.acquire();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        fps = 0;
        closeQuietly(server);
        if (beaconSocket != null) {
            beaconSocket.close();
        }
        for (Client c : CLIENTS) {
            dropClient(c);
        }
        if (control != null) {
            control.removeCallbacksAndMessages(null);
            control.post(() -> {
                stopEncoder();
                if (display != null) {
                    display.release();
                    display = null;
                }
            });
            controlThread.quitSafely();
        }
        if (projection != null) {
            projection.stop();
            projection = null;
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    // --- koder ---------------------------------------------------------------------------------
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            int q = requestedQuality;
            boolean restart = false;
            if (q >= 0) {
                requestedQuality = -1;
                if (q != quality) {
                    quality = q;
                    restart = true;
                }
            }
            DisplayMetrics m = realMetrics();
            if ((m.widthPixels > m.heightPixels) != landscape) {
                restart = true;                 // telefon obrócony
            }
            if (restart) {
                stopEncoder();
                startEncoder();
            }
            control.postDelayed(this, 700);
        }
    };

    private DisplayMetrics realMetrics() {
        DisplayMetrics m = new DisplayMetrics();
        //noinspection deprecation
        getSystemService(WindowManager.class).getDefaultDisplay().getRealMetrics(m);
        return m;
    }

    /** Koder H.264 w rozmiarze ekranu pomniejszonym do jakości, ekran wirtualny na jego wejście. */
    private void startEncoder() {
        if (!running || projection == null) {
            return;
        }
        DisplayMetrics m = realMetrics();
        landscape = m.widthPixels > m.heightPixels;
        int maxSide = QUALITY[quality][0];
        float scale = Math.min(1f, maxSide / (float) Math.max(m.widthPixels, m.heightPixels));
        int w = Math.max(16, Math.round(m.widthPixels * scale) & ~15);    // wielokrotność 16
        int h = Math.max(16, Math.round(m.heightPixels * scale) & ~15);
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, QUALITY[quality][1]);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, QUALITY[quality][2]);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);
            f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);  // nieruchomy ekran
            if (Build.VERSION.SDK_INT >= 30) {
                f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            encoder.start();
            if (display == null) {
                display = projection.createVirtualDisplay("ekran-na-tablety", w, h, m.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoderSurface, null, control);
            } else {
                display.resize(w, h, m.densityDpi);
                display.setSurface(encoderSurface);
            }
        } catch (Exception e) {
            Log.e(TAG, "koder", e);
            lastError = "Błąd kodera wideo: " + e.getMessage();
            main.post(this::stopSelf);
            return;
        }
        width = w;
        height = h;
        final MediaCodec enc = encoder;
        drainThread = new Thread(() -> drain(enc), "koder");
        drainThread.start();
        Log.i(TAG, "Wideo " + w + "x" + h + ", jakość " + quality);
    }

    private void stopEncoder() {
        MediaCodec enc = encoder;
        encoder = null;
        config = null;
        if (display != null) {
            display.setSurface(null);
        }
        if (enc != null) {
            try {
                enc.signalEndOfInputStream();
            } catch (Exception e) {
                // koder już zatrzymany
            }
            if (drainThread != null) {
                try {
                    drainThread.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                enc.stop();
            } catch (Exception e) {
                // nic
            }
            enc.release();
        }
        if (encoderSurface != null) {
            encoderSurface.release();
            encoderSurface = null;
        }
    }

    /** Odbiór zakodowanych klatek z kodera i rozsyłanie do tabletów (osobny wątek). */
    private void drain(MediaCodec enc) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            int idx;
            try {
                idx = enc.dequeueOutputBuffer(info, 100_000);
            } catch (IllegalStateException e) {
                return;
            }
            if (idx < 0) {
                continue;
            }
            ByteBuffer buf = enc.getOutputBuffer(idx);
            byte[] data = new byte[info.size];
            if (buf != null) {
                buf.position(info.offset);
                buf.get(data, 0, info.size);
            }
            boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            boolean cfg = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            enc.releaseOutputBuffer(idx, false);
            if (eos) {
                return;
            }
            if (cfg) {
                config = configMessage(data);
                for (Client c : CLIENTS) {
                    c.waitKey = true;           // nowy rozmiar: od konfiguracji i kluczowej
                    offer(c, config, true);
                }
                continue;
            }
            lastFrameAt = SystemClock.uptimeMillis();
            byte[] msg = message(key ? MSG_KEY : MSG_FRAME, info.presentationTimeUs, data);
            for (Client c : CLIENTS) {
                if (c.waitKey && !key) {
                    continue;
                }
                if (offer(c, msg, false)) {
                    c.waitKey = false;
                } else {
                    c.waitKey = true;           // tablet nie nadąża - od następnej kluczowej
                    requestKeyFrame();
                }
            }
            countFps();
        }
    }

    private byte[] configMessage(byte[] csd) {
        ByteBuffer b = ByteBuffer.allocate(8 + csd.length);
        b.putInt(width).putInt(height).put(csd);
        return message(MSG_CONFIG, 0, b.array());
    }

    private static byte[] message(byte type, long ptsUs, byte[] payload) {
        ByteBuffer b = ByteBuffer.allocate(13 + payload.length);
        b.put(type).putLong(ptsUs).putInt(payload.length).put(payload);
        return b.array();
    }

    private static boolean offer(Client c, byte[] msg, boolean force) {
        if (c.queue.offer(msg)) {
            return true;
        }
        if (force) {
            c.queue.clear();
            return c.queue.offer(msg);
        }
        c.queue.clear();
        return false;
    }

    private void requestKeyFrame() {
        MediaCodec enc = encoder;
        if (enc != null) {
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                enc.setParameters(b);
            } catch (Exception e) {
                // koder w trakcie zmiany
            }
        }
    }

    private void countFps() {
        long now = SystemClock.uptimeMillis();
        if (windowStart == 0) {
            windowStart = now;
        }
        framesInWindow++;
        if (now - windowStart >= 2000) {
            fps = framesInWindow * 1000f / (now - windowStart);
            framesInWindow = 0;
            windowStart = now;
        }
    }

    // --- serwer ----------------------------------------------------------------------------
    private void startServer() {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(PORT));
        } catch (IOException e) {
            Log.e(TAG, "port " + PORT, e);
            lastError = "Port " + PORT + " jest zajęty.";
            return;
        }
        new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    new Thread(() -> handle(s), "tablet").start();
                } catch (IOException e) {
                    if (running) {
                        Log.w(TAG, "accept", e);
                    }
                }
            }
        }, "serwer").start();
    }

    private void handle(Socket s) {
        Client c = null;
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(15000);
            s.setSendBufferSize(512 * 1024);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String request = readLine(in);
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                // nagłówki żądania - pomijane
            }
            OutputStream raw = new BufferedOutputStream(s.getOutputStream(), 256 * 1024);
            if (request == null || !request.contains("/h264")) {
                page(raw);
                return;
            }
            DataOutputStream out = new DataOutputStream(raw);
            out.write("EKRAN264 1\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            c = new Client(s);
            byte[] cfg = config;
            if (cfg != null) {
                c.queue.offer(cfg);
            }
            CLIENTS.add(c);
            if (SystemClock.uptimeMillis() - lastFrameAt > 500) {
                control.post(() -> {            // obraz stoi - bez nowej klatki nie byłoby kluczowej
                    stopEncoder();
                    startEncoder();
                });
            } else {
                requestKeyFrame();
            }
            Log.i(TAG, "Tablet " + s.getInetAddress().getHostAddress() + " odbiera");
            while (running && !c.closed) {
                byte[] msg = c.queue.poll(2, java.util.concurrent.TimeUnit.SECONDS);
                if (msg != null) {
                    out.write(msg);
                    if (c.queue.isEmpty()) {
                        out.flush();
                    }
                } else {
                    out.write(message(MSG_ALIVE, 0, new byte[0]));
                    out.flush();
                }
            }
        } catch (IOException | InterruptedException e) {
            // tablet się rozłączył
        } finally {
            if (c != null) {
                dropClient(c);
            }
            closeQuietly(s);
        }
    }

    private static void dropClient(Client c) {
        c.closed = true;
        CLIENTS.remove(c);
        closeQuietly(c.socket);
    }

    private void page(OutputStream out) throws IOException {
        byte[] body = ("Ekran na tablety: strumień H.264 dla kiosków (GET /h264). "
                + "Odbiór: menu tabletu, ikona przesyłania.\n").getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.0 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            if (c != '\r' && sb.length() < 4096) {
                sb.append((char) c);
            }
        }
        return c == -1 && sb.length() == 0 ? null : sb.toString();
    }

    // --- rozgłoszenie w sieci lokalnej -----------------------------------------------------
    private void startBeacon() {
        new Thread(() -> {
            try {
                beaconSocket = new DatagramSocket();
                beaconSocket.setBroadcast(true);
            } catch (IOException e) {
                Log.e(TAG, "rozgłoszenie", e);
                return;
            }
            String name = (Build.MANUFACTURER + " " + Build.MODEL).replace("\"", "");
            byte[] msg = ("{\"app\": \"ekran\", \"name\": \"" + name + "\", \"port\": " + PORT
                    + ", \"codec\": \"h264\"}").getBytes(StandardCharsets.UTF_8);
            while (running) {
                for (InetAddress target : broadcastTargets()) {
                    try {
                        beaconSocket.send(new DatagramPacket(msg, msg.length, target, BEACON_PORT));
                    } catch (IOException e) {
                        // sieć bez rozgłoszeń albo właśnie znikła
                    }
                }
                SystemClock.sleep(1000);
            }
        }, "rozgloszenie").start();
    }

    private static List<InetAddress> broadcastTargets() {
        List<InetAddress> out = new ArrayList<>();
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null && !out.contains(b)) {
                        out.add(b);
                    }
                }
            }
        } catch (Exception e) {
            // zostaje rozgłoszenie ogólne
        }
        return out;
    }

    static List<String> localAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception e) {
            // brak sieci
        }
        return out;
    }

    // --- powiadomienie ---------------------------------------------------------------------
    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Udostępnianie obrazu",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ScreenService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("Udostępniam obraz tabletom")
                .setContentText("Dźwięk zostaje w telefonie. Dotknij, aby otworzyć.")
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
