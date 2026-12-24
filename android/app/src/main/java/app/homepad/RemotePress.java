package app.homepad;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import app.homepad.RemoteWidget.Room;

/** Started directly by an immutable widget tap, including when the app process was gone. */
public class RemotePress extends Service {
    private static final int NOTIFICATION = 702;
    private static final String CHANNEL = "remote";
    private static final int MAX_PENDING = 16;
    private static final long TAP_LIFETIME_MS = 25_000;
    private final Handler main = new Handler(Looper.getMainLooper());
    final ExecutorService serial = Executors.newSingleThreadExecutor();
    private int pending;
    private int lastStart;
    private volatile boolean stopped;

    record Feedback(Room room, String message, boolean playback, boolean volume) {}
    private static Feedback last;

    static Feedback feedback(Room room) {
        if (room != null && last != null && room.equals(last.room())) return last;
        Link link = cached;
        boolean known = link != null && link.room().equals(room);
        return new Feedback(room, "Open app", !known || link.playback(), !known || link.volume());
    }

    interface Send {
        String run(Upnp.Command command, BooleanSupplier current) throws IOException;
    }

    // Never persist an address. WifiRemote checks the network and re-reads the device ID on every send.
    record Link(Room room, boolean playback, boolean volume, Send send) {}
    private static volatile Link cached;

    static void selected(Context c, WifiRemote wifi, Upnp.Renderer tv) {
        last = null;
        Room room = Room.current(c);
        cached = room != null && wifi != null && tv != null && room.id().equals(tv.ad().id())
                ? link(c, room, wifi, tv) : null;
    }

    private static Link link(Context c, Room room, WifiRemote wifi, Upnp.Renderer tv) {
        ConnectivityManager manager = c.getApplicationContext().getSystemService(ConnectivityManager.class);
        return new Link(room, tv.playback() != null, tv.volume() != null,
                (command, current) -> wifi.send(manager, tv, command, current));
    }

    Link connect(Room room) throws IOException, InterruptedException {
        WifiRemote wifi = WifiRemote.current(getSystemService(ConnectivityManager.class));
        for (Upnp.Renderer tv : wifi.discover().devices()) {
            if (room.id().equals(tv.ad().id())) return link(this, room, wifi, tv);
        }
        throw new IOException("Room not found");
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void foreground() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "TV remote",
                NotificationManager.IMPORTANCE_LOW));
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.remote_notification)
                .setContentTitle("HomePad").setContentText("Sending TV controls…")
                .setContentIntent(RemoteWidget.open(this)).setOngoing(true)
                .setOnlyAlertOnce(true).setShowWhen(false).build();
        startForeground(NOTIFICATION, notification);
        main.postDelayed(this::abort, 60_000);
    }

    static Upnp.Command command(Intent intent, int flags, Room room) {
        if (intent == null || (flags & (START_FLAG_REDELIVERY | START_FLAG_RETRY)) != 0
                || room == null || !room.matches(intent)) return null;
        for (Upnp.Command key : Upnp.Command.values()) {
            if (key.name().equals(intent.getAction())) return key;
        }
        return null;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStart = startId;
        if (pending == 0) {
            try {
                foreground();
            } catch (IllegalStateException | SecurityException denied) {
                abort();
                return START_NOT_STICKY;
            }
        }
        Room room = Room.current(this);
        Upnp.Command key = command(intent, flags, room);
        if (stopped || key == null || pending >= MAX_PENDING) {
            RemoteWidget.redraw(this);
            if (pending == 0) finish();
            return START_NOT_STICKY;
        }
        long until = SystemClock.elapsedRealtime() + TAP_LIFETIME_MS;
        pending++;
        Feedback prior = feedback(room);
        last = new Feedback(room, "Sending…", prior.playback(), prior.volume());
        RemoteWidget.redraw(this);
        serial.execute(() -> {
            Feedback result = execute(room, key, () -> !stopped && SystemClock.elapsedRealtime() < until
                    && room.equals(Room.current(this)));
            main.post(() -> {
                if (stopped) return;
                if (--pending == 0) {
                    if (room.equals(Room.current(this))) last = result;
                    RemoteWidget.redraw(this);
                    finish();
                }
            });
        });
        return START_NOT_STICKY;
    }

    private Feedback execute(Room room, Upnp.Command command, BooleanSupplier current) {
        try {
            if (current.getAsBoolean()) {
                Link link = cached;
                if (link == null || !link.room().equals(room)) link = connect(room);
                if (current.getAsBoolean()) {
                    cached = link;
                    boolean supported = switch (command) {
                        case PLAY, PAUSE, STOP -> link.playback();
                        case LOWER, RAISE -> link.volume();
                    };
                    String message = supported ? link.send().run(command, current) : "Control unavailable";
                    return new Feedback(room, message, link.playback(), link.volume());
                }
            }
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failed) {
            // The TV may already have acted. Forget the link, never retry this press.
            if (room.equals(Room.current(this))) cached = null;
            return new Feedback(room, "Check TV and Wi-Fi", true, true);
        }
        return new Feedback(room, "Tap expired", true, true);
    }

    private void finish() {
        main.removeCallbacksAndMessages(null);
        if (stopSelfResult(lastStart)) stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private void abort() {
        stopped = true;
        serial.shutdownNow();
        if (pending > 0) {
            last = new Feedback(Room.current(this), "Tap expired", true, true);
            RemoteWidget.redraw(this);
        }
        finish();
    }

    @Override public void onTimeout(int startId) { abort(); }

    @Override public void onDestroy() {
        stopped = true;
        serial.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
