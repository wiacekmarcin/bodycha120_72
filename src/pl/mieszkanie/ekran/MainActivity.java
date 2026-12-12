package pl.mieszkanie.ekran;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Ekran aplikacji: wybór jakości obrazu, przycisk "Udostępniaj" / "Zatrzymaj" i stan
 * (rozdzielczość, klatki na sekundę, liczba odbierających tabletów, adresy telefonu).
 * Zgodę na przechwytywanie ekranu Android pyta przy każdym starcie udostępniania.
 * Niżej osobny włącznik serwera gier (GameService) - zastępstwo Kiosk Center bez HA.
 */
public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1;
    private static final int REQ_NOTIFICATIONS = 2;
    private static final String[] QUALITY_NAMES = {"Niska", "Średnia", "Wysoka"};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private Button toggle;
    private TextView gameStatus;
    private Button gameToggle;
    private final Button[] qualityButtons = new Button[QUALITY_NAMES.length];
    private SharedPreferences prefs;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            update();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("ekran", MODE_PRIVATE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Ekran na tablety");
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        TextView info = new TextView(this);
        info.setText("Udostępnia obraz ekranu telefonu tabletom w tej samej sieci Wi-Fi, "
                + "także w hotspocie telefonu. Dźwięk zostaje w telefonie, np. na słuchawkach "
                + "albo głośniku Bluetooth.\n\nNa tablecie wybierz w menu „Odbiór obrazu” "
                + "(ikona przesyłania). Kilka tabletów może odbierać naraz.");
        info.setTextSize(16);
        info.setPadding(0, dp(12), 0, dp(20));
        box.addView(info);

        TextView qLabel = new TextView(this);
        qLabel.setText("Jakość obrazu");
        qLabel.setTextSize(18);
        qLabel.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(qLabel);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < QUALITY_NAMES.length; i++) {
            Button b = new Button(this);
            final int q = i;
            b.setOnClickListener(v -> {
                prefs.edit().putInt("quality", q).apply();
                if (ScreenService.running) {
                    ScreenService.requestQuality(q);
                }
                update();
            });
            row.addView(b, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            qualityButtons[i] = b;
        }
        box.addView(row);

        TextView qInfo = new TextView(this);
        qInfo.setText("Niska oszczędza baterię i sieć, wysoka daje płynniejszy obraz.");
        qInfo.setTextSize(14);
        qInfo.setPadding(0, dp(4), 0, dp(20));
        box.addView(qInfo);

        toggle = new Button(this);
        toggle.setTextSize(22);
        toggle.setPadding(0, dp(18), 0, dp(18));
        toggle.setOnClickListener(v -> onToggle());
        box.addView(toggle);

        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, dp(20), 0, 0);
        status.setGravity(Gravity.START);
        box.addView(status);

        TextView gTitle = new TextView(this);
        gTitle.setText("Serwer gier");
        gTitle.setTextSize(28);
        gTitle.setTypeface(Typeface.DEFAULT_BOLD);
        gTitle.setPadding(0, dp(36), 0, 0);
        box.addView(gTitle);

        TextView gInfo = new TextView(this);
        gInfo.setText("Zastępuje Home Assistant w grach na dwa tablety, np. w hotspocie telefonu "
                + "poza domem. Gdy Home Assistant działa, tablety i tak wybierają jego.");
        gInfo.setTextSize(16);
        gInfo.setPadding(0, dp(12), 0, dp(20));
        box.addView(gInfo);

        gameToggle = new Button(this);
        gameToggle.setTextSize(22);
        gameToggle.setPadding(0, dp(18), 0, dp(18));
        gameToggle.setOnClickListener(v -> onGameToggle());
        box.addView(gameToggle);

        gameStatus = new TextView(this);
        gameStatus.setTextSize(16);
        gameStatus.setPadding(0, dp(20), 0, 0);
        box.addView(gameStatus);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresh);
    }

    private void onToggle() {
        if (ScreenService.running) {
            startService(new Intent(this, ScreenService.class).setAction(ScreenService.ACTION_STOP));
        } else {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        }
        ui.postDelayed(this::update, 300);
    }

    private void onGameToggle() {
        Intent service = new Intent(this, GameService.class);
        if (GameService.running) {
            startService(service.setAction(GameService.ACTION_STOP));
        } else {
            startForegroundService(service);
        }
        ui.postDelayed(this::update, 300);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) {
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            ScreenService.lastError = "Nie udzielono zgody na udostępnianie ekranu.";
            update();
            return;
        }
        Intent service = new Intent(this, ScreenService.class);
        service.putExtra(ScreenService.EXTRA_CODE, resultCode);
        service.putExtra(ScreenService.EXTRA_DATA, data);
        service.putExtra(ScreenService.EXTRA_QUALITY, prefs.getInt("quality", 1));
        startForegroundService(service);
    }

    private void update() {
        int q = prefs.getInt("quality", 1);
        for (int i = 0; i < qualityButtons.length; i++) {
            qualityButtons[i].setText(i == q ? "● " + QUALITY_NAMES[i] : QUALITY_NAMES[i]);
        }
        boolean running = ScreenService.running;
        toggle.setText(running ? "Zatrzymaj udostępnianie" : "Udostępniaj");
        toggle.setBackgroundColor(running ? Color.rgb(200, 60, 50) : Color.rgb(50, 150, 70));
        toggle.setTextColor(Color.WHITE);
        status.setText(ScreenService.statusText());
        boolean games = GameService.running;
        gameToggle.setText(games ? "Zatrzymaj serwer gier" : "Włącz serwer gier");
        gameToggle.setBackgroundColor(games ? Color.rgb(200, 60, 50) : Color.rgb(50, 150, 70));
        gameToggle.setTextColor(Color.WHITE);
        gameStatus.setText(GameService.statusText());
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
