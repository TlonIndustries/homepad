package app.homepad;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.RemoteViews;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** All instances follow the app's selected room. Rendering never touches the network. */
public final class RemoteWidget extends AppWidgetProvider {
    private static final String NEXT = "app.homepad.NEXT_ROOM";
    private static final String SELECTED = "selected";
    private static final String GENERATION = "generation";

    private static SharedPreferences rooms(Context c) {
        return c.getSharedPreferences("rooms", Context.MODE_PRIVATE);
    }

    private static SharedPreferences widget(Context c) {
        return c.getSharedPreferences("widget", Context.MODE_PRIVATE);
    }

    record Room(String id, String name, String generation) {
        static Room current(Context c) {
            SharedPreferences prefs = rooms(c);
            String id = prefs.getString(SELECTED, "");
            if (id.isEmpty() || SELECTED.equals(id)) return null;
            String name = prefs.getString(id, "");
            if (name.isEmpty()) return null;
            return new Room(id, name, widget(c).getString(GENERATION, "initial"));
        }

        private Uri key() {
            // PendingIntent identity ignores extras. Never retarget a button still on an old screen.
            return Uri.parse("homepad://remote/" + generation);
        }

        boolean matches(Intent intent) {
            return key().equals(intent.getData()) && id.equals(intent.getStringExtra("room"));
        }

        PendingIntent button(Context c, Upnp.Command command) {
            Intent intent = new Intent(c, RemotePress.class).setAction(command.name())
                    .setData(key()).putExtra("room", id);
            return PendingIntent.getForegroundService(c, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        }

        PendingIntent next(Context c) {
            Intent intent = new Intent(c, RemoteWidget.class).setAction(NEXT)
                    .setData(key()).putExtra("room", id);
            return PendingIntent.getBroadcast(c, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        }
    }

    static PendingIntent open(Context c) {
        Intent intent = new Intent(c, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, 0, intent, PendingIntent.FLAG_IMMUTABLE);
    }

    private static List<String> orderedRooms(Context c) {
        SharedPreferences prefs = rooms(c);
        List<String> ids = new ArrayList<>(prefs.getAll().keySet());
        ids.removeIf(id -> SELECTED.equals(id) || id.isEmpty() || prefs.getString(id, "").isEmpty());
        ids.sort(Comparator.comparing(id -> prefs.getString(id, ""), String.CASE_INSENSITIVE_ORDER));
        return ids;
    }

    @Override public void onReceive(Context c, Intent intent) {
        if (!NEXT.equals(intent.getAction())) {
            super.onReceive(c, intent);
            return;
        }
        Room room = Room.current(c);
        List<String> ids = orderedRooms(c);
        if (room != null && room.matches(intent) && ids.size() > 1 && ids.contains(room.id())) {
            int next = (ids.indexOf(room.id()) + 1) % ids.size();
            rooms(c).edit().putString(SELECTED, ids.get(next)).apply();
            refresh(c);
        } else {
            redraw(c);
        }
    }

    /** Call after the app saves, switches, renames or forgets a room. Even A → B → A expires A's taps. */
    static void refresh(Context c) {
        refresh(c, null, null);
    }

    static void refresh(Context c, WifiRemote wifi, Upnp.Renderer tv) {
        widget(c).edit().putString(GENERATION, UUID.randomUUID().toString()).apply();
        RemotePress.selected(c, wifi, tv);
        redraw(c);
    }

    static void redraw(Context c) {
        AppWidgetManager manager = AppWidgetManager.getInstance(c);
        int[] ids = manager.getAppWidgetIds(new ComponentName(c, RemoteWidget.class));
        if (ids.length > 0) manager.updateAppWidget(ids, views(c));
    }

    @Override public void onUpdate(Context c, AppWidgetManager manager, int[] ids) {
        manager.updateAppWidget(ids, views(c));
    }

    @Override public void onAppWidgetOptionsChanged(Context c, AppWidgetManager manager, int id, Bundle options) {
        manager.updateAppWidget(id, views(c));
    }

    static RemoteViews views(Context c) {
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.remote_widget);
        PendingIntent open = open(c);
        v.setOnClickPendingIntent(R.id.remote_open, open);
        Room room = Room.current(c);
        boolean multiple = room != null && orderedRooms(c).size() > 1;
        v.setTextViewText(R.id.remote_room, room == null ? "HomePad" : room.name());
        v.setViewVisibility(R.id.remote_next, multiple ? View.VISIBLE : View.GONE);
        v.setOnClickPendingIntent(R.id.remote_next, multiple ? room.next(c) : null);
        v.setOnClickPendingIntent(R.id.remote_heading, open);
        RemotePress.Feedback feedback = RemotePress.feedback(room);
        v.setTextViewText(R.id.remote_status, room == null ? "Open to add a TV" : feedback.message());
        boolean playback = room != null && feedback.playback();
        boolean volume = room != null && feedback.volume();
        v.setViewVisibility(R.id.remote_playback, playback ? View.VISIBLE : View.GONE);
        v.setViewVisibility(R.id.remote_volume, volume ? View.VISIBLE : View.GONE);
        v.setOnClickPendingIntent(R.id.remote_play, playback ? room.button(c, Upnp.Command.PLAY) : null);
        v.setOnClickPendingIntent(R.id.remote_pause, playback ? room.button(c, Upnp.Command.PAUSE) : null);
        v.setOnClickPendingIntent(R.id.remote_stop, playback ? room.button(c, Upnp.Command.STOP) : null);
        v.setOnClickPendingIntent(R.id.remote_lower, volume ? room.button(c, Upnp.Command.LOWER) : null);
        v.setOnClickPendingIntent(R.id.remote_raise, volume ? room.button(c, Upnp.Command.RAISE) : null);
        return v;
    }
}
