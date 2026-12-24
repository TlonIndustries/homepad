package app.homepad;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;

/** Only fetch public release metadata. The browser and Android handle downloads and installation. */
public final class AppUpdates extends JobService {
    private static final String SITE = "https://tlonindustries.github.io/homepad/";
    private static final String CHANNEL = "updates";
    private static final int ID = 701;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private Future<?> running;

    record Release(int code, String name) {
        static Release parse(String line) throws IOException {
            String[] parts = line.trim().split(" ");
            if (parts.length != 2 || !parts[0].matches("[1-9][0-9]{0,8}")
                    || !parts[1].matches("[0-9]{1,6}(\\.[0-9]{1,6}){2}"))
                throw new IOException("Invalid release");
            return new Release(Integer.parseInt(parts[0]), parts[1]);
        }

        Intent downloadPage() {
            return new Intent(Intent.ACTION_VIEW, Uri.parse(SITE + "?v=" + code + "#availability"));
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(CHANNEL, MODE_PRIVATE);
    }

    static void start(Activity activity) {
        NotificationManager notifications = activity.getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "App updates",
                NotificationManager.IMPORTANCE_DEFAULT));
        if (available(activity) == null) notifications.cancel(ID);
        SharedPreferences p = prefs(activity);
        if (Build.VERSION.SDK_INT >= 33 && !p.getBoolean("asked", false)
                && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            p.edit().putBoolean("asked", true).apply();
            activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, ID);
        }
        JobScheduler scheduler = activity.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(ID) == null) {
            scheduler.schedule(new JobInfo.Builder(ID, new ComponentName(activity, AppUpdates.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(TimeUnit.DAYS.toMillis(1)).setPersisted(true).build());
        }
    }

    static Release available(Context c) {
        SharedPreferences p = prefs(c);
        int code = p.getInt("code", 0);
        return code > BuildConfig.VERSION_CODE ? new Release(code, p.getString("name", "")) : null;
    }

    static void received(Context c, Release release) {
        prefs(c).edit().putInt("code", release.code()).putString("name", release.name())
                .putLong("checked", System.currentTimeMillis()).apply();
        if (available(c) == null) c.getSystemService(NotificationManager.class).cancel(ID);
        else notifyIfAllowed(c);
    }

    static void notifyIfAllowed(Context c) {
        Release release = available(c);
        if (release == null || prefs(c).getInt("notified", 0) >= release.code()) return;
        if (Build.VERSION.SDK_INT >= 33
                && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        if (!manager.areNotificationsEnabled() || channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) return;
        PendingIntent open = PendingIntent.getActivity(c, ID, release.downloadPage(), PendingIntent.FLAG_IMMUTABLE);
        manager.notify(ID, new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.update_icon)
                .setContentTitle("HomePad " + release.name() + " is available")
                .setContentText("Tap to download the update from HomePad.")
                .setContentIntent(open).setAutoCancel(true).build());
        prefs(c).edit().putInt("notified", release.code()).apply();
    }

    private static Release fetch() throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(SITE + "version.txt").openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("Release unavailable");
            try (var input = connection.getInputStream()) {
                byte[] bytes = new byte[64];
                int used = 0;
                while (used < bytes.length) {
                    int n = input.read(bytes, used, bytes.length - used);
                    if (n < 0) return Release.parse(new String(bytes, 0, used, StandardCharsets.US_ASCII));
                    used += n;
                }
                throw new IOException("Oversized release metadata");
            }
        } finally { connection.disconnect(); }
    }

    static Future<?> check(Context context, boolean manual, Consumer<Boolean> done) {
        Context c = context.getApplicationContext();
        return IO.submit(() -> {
            long elapsed = System.currentTimeMillis() - prefs(c).getLong("checked", 0);
            if (!manual && elapsed >= 0 && elapsed < TimeUnit.HOURS.toMillis(6)) {
                MAIN.post(() -> done.accept(true));
                return;
            }
            try {
                Release release = fetch();
                MAIN.post(() -> {
                    received(c, release);
                    done.accept(true);
                });
            } catch (IOException | SecurityException offline) {
                MAIN.post(() -> done.accept(false));
            }
        });
    }

    @Override public boolean onStartJob(JobParameters params) {
        running = check(this, false, ok -> {
            if (running != null) jobFinished(params, !ok);
            running = null;
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (running != null) running.cancel(true);
        running = null;
        return true;
    }
}
