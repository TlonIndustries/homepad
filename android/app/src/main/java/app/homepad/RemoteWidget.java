package app.homepad;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.SizeF;
import android.view.View;
import android.widget.RemoteViews;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** All instances follow the app's selected room. Rendering never touches the network. */
public final class RemoteWidget extends AppWidgetProvider {
    private static final String NEXT = "app.homepad.NEXT_ROOM";
    static final String PANEL = "app.homepad.REMOTE_PANEL";
    static final String PAIR = "app.homepad.PAIR";
    static final String POWER = "app.homepad.POWER";
    static final String RECONNECT = "reconnect";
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
            return button(c, command.name());
        }

        PendingIntent button(Context c, String action) {
            Intent intent = new Intent(c, RemotePress.class).setAction(action)
                    .setData(key()).putExtra("room", id);
            return PendingIntent.getForegroundService(c, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        }

        PendingIntent dialog(Context c, String action) {
            Intent intent = new Intent(c, MainActivity.class).setAction(action)
                    .setData(key()).putExtra("room", id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            return PendingIntent.getActivity(c, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        }

        PendingIntent next(Context c) {
            return broadcast(c, NEXT);
        }

        PendingIntent broadcast(Context c, String action) {
            Intent intent = new Intent(c, RemoteWidget.class).setAction(action)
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
        if (PANEL.equals(intent.getAction())) {
            Room room = Room.current(c);
            if (room != null && room.matches(intent) && TvHub.vendor(room.id())) {
                widget(c).edit().putBoolean(PANEL, !widget(c).getBoolean(PANEL, false)).apply();
            }
            redraw(c);
            return;
        }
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
        widget(c).edit().putString(GENERATION, UUID.randomUUID().toString()).remove(PANEL).apply();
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
        Room room = Room.current(c);
        if (room != null && TvHub.vendor(room.id())) {
            TvHub.Status status = TvHub.get(c).cached(room.id());
            RemoteViews compact = vendorViews(c, room, status, Layout.COMPACT);
            if (Build.VERSION.SDK_INT >= 31) {
                return new RemoteViews(Map.of(new SizeF(184, 168), compact,
                        new SizeF(184, 400), vendorViews(c, room, status, Layout.TALL),
                        new SizeF(280, 300), vendorViews(c, room, status, Layout.WIDE)));
            }
            return compact;
        }
        RemoteViews v = heading(c, room, R.layout.remote_widget);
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

    private static RemoteViews heading(Context c, Room room, int layout) {
        RemoteViews v = new RemoteViews(c.getPackageName(), layout);
        PendingIntent open = open(c);
        v.setOnClickPendingIntent(R.id.remote_open, open);
        boolean multiple = room != null && orderedRooms(c).size() > 1;
        v.setTextViewText(R.id.remote_room, room == null ? "HomePad" : room.name());
        v.setViewVisibility(R.id.remote_next, multiple ? View.VISIBLE : View.GONE);
        v.setOnClickPendingIntent(R.id.remote_next, multiple ? room.next(c) : null);
        v.setOnClickPendingIntent(R.id.remote_heading, open);
        return v;
    }

    // A stale button must never turn into a toggle. Only known Samsung states allow a direct tap.
    static String powerAction(Room room, TvHub.Status status) {
        String state = status == null ? "" : status.state();
        if ("samsung".equals(TvHub.kind(room.id())) && (status == null || status.powerChoice()
                || !("on".equals(state) || "off".equals(state) || "asleep".equals(state)))) {
            return POWER;
        }
        return "on".equals(state) ? "off" : "on";
    }

    enum Layout { COMPACT, TALL, WIDE }

    static RemoteViews vendorViews(Context c, Room room, TvHub.Status status, Layout layout) {
        boolean compact = layout == Layout.COMPACT;
        boolean more = compact && widget(c).getBoolean(PANEL, false);
        RemoteViews v = heading(c, room, layout == Layout.WIDE
                ? R.layout.remote_widget_wide : R.layout.remote_widget_tv);
        if (layout != Layout.WIDE) {
            v.setViewVisibility(R.id.remote_open, compact ? View.GONE : View.VISIBLE);
            v.setViewVisibility(R.id.remote_panel, compact ? View.VISIBLE : View.GONE);
            v.setTextViewText(R.id.remote_panel, more ? "D-pad" : "More");
            v.setContentDescription(R.id.remote_panel, more ? "Show navigation"
                    : "Show playback, volume, power and connections");
            v.setOnClickPendingIntent(R.id.remote_panel, compact ? room.broadcast(c, PANEL) : null);
            v.setViewVisibility(R.id.remote_pad, more ? View.GONE : View.VISIBLE);
            v.setViewVisibility(R.id.remote_media, compact && !more ? View.GONE : View.VISIBLE);
        }
        String title = RemotePress.vendorMessage(room, status);
        v.setTextViewText(R.id.remote_status, title);
        String detail = status == null ? "Reconnect to check TV status" : status.detail();
        v.setViewVisibility(R.id.remote_detail, compact || detail == null || detail.isEmpty()
                || detail.equals(title) ? View.GONE : View.VISIBLE);
        v.setTextViewText(R.id.remote_detail, detail);
        v.setOnClickPendingIntent(R.id.remote_up, room.button(c, "up"));
        v.setOnClickPendingIntent(R.id.remote_down, room.button(c, "down"));
        v.setOnClickPendingIntent(R.id.remote_left, room.button(c, "left"));
        v.setOnClickPendingIntent(R.id.remote_right, room.button(c, "right"));
        v.setOnClickPendingIntent(R.id.remote_ok, room.button(c, "ok"));
        v.setOnClickPendingIntent(R.id.remote_back, room.button(c, "back"));
        v.setOnClickPendingIntent(R.id.remote_home, room.button(c, "home"));
        v.setOnClickPendingIntent(R.id.remote_menu, room.button(c, "menu"));
        v.setOnClickPendingIntent(R.id.remote_input, room.button(c, "input"));
        v.setOnClickPendingIntent(R.id.remote_play, room.button(c, "play"));
        v.setOnClickPendingIntent(R.id.remote_pause, room.button(c, "pause"));
        v.setOnClickPendingIntent(R.id.remote_lower, room.button(c, "voldn"));
        v.setOnClickPendingIntent(R.id.remote_raise, room.button(c, "volup"));
        v.setOnClickPendingIntent(R.id.remote_mute, room.button(c, "mute"));
        v.setOnClickPendingIntent(R.id.remote_reconnect, room.button(c, RECONNECT));
        v.setOnClickPendingIntent(R.id.remote_pair, room.dialog(c, PAIR));
        String power = powerAction(room, status);
        v.setTextViewText(R.id.remote_power, switch (power) {
            case "on" -> "Turn on";
            case "off" -> "Turn off";
            default -> "Power…";
        });
        v.setOnClickPendingIntent(R.id.remote_power, POWER.equals(power)
                ? room.dialog(c, POWER) : room.button(c, power));
        return v;
    }
}
