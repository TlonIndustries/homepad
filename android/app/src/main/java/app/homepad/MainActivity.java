package app.homepad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static android.graphics.Color.WHITE;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static app.homepad.HomeViews.*;

public final class MainActivity extends Activity {
    private static final String SELECTED = "selected";
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private SharedPreferences rooms;
    private Shortcuts shortcuts;
    private List<Shortcuts.App> favorites;
    private HomeViews ui;
    private LinearLayout page;
    private AlertDialog dialog;
    private boolean busy;
    private boolean checking;
    private String status = "";
    private boolean error;
    private Session session;

    private record Session(WifiRemote wifi, WifiRemote.Results results) {
        Upnp.Renderer find(String id) {
            for (Upnp.Renderer tv : results.devices()) {
                if (tv.ad().id().equals(id)) return tv;
            }
            return null;
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new HomeViews(this);
        rooms = getSharedPreferences("rooms", MODE_PRIVATE);
        shortcuts = new Shortcuts(this);
        session = (Session) getLastNonConfigurationInstance();
        ScrollView scroll = new ScrollView(this);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        page = ui.line(false);
        int width = getResources().getConfiguration().screenWidthDp;
        ui.pad(page, Math.max(18, (width - 660) / 2), 22);
        scroll.addView(page, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        setContentView(scroll);
        AppUpdates.start(this);
    }

    @Override protected void onResume() {
        super.onResume();
        refreshApps();
        AppUpdates.notifyIfAllowed(this);
        checkUpdates(false);
    }

    private void checkUpdates(boolean manual) {
        if (checking) return;
        checking = true;
        if (manual) render();
        AppUpdates.check(this, manual, ok -> {
            checking = false;
            if (isFinishing() || isDestroyed()) return;
            render();
            if (manual && (!ok || AppUpdates.available(this) == null))
                Toast.makeText(this, ok ? "HomePad is up to date" : "Couldn’t check for updates. Try again later.",
                        Toast.LENGTH_SHORT).show();
        });
    }

    private void download(AppUpdates.Release release) {
        try { startActivity(release.downloadPage()); }
        catch (ActivityNotFoundException missing) {
            Toast.makeText(this, "Open tlonindustries.github.io/homepad in your browser.", Toast.LENGTH_LONG).show();
        }
    }

    private void refreshApps() {
        favorites = shortcuts.favorites();
        render();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return session;
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        if (dialog != null) dialog.dismiss();
        super.onDestroy();
    }

    private String selected() {
        return rooms.getString(SELECTED, "");
    }

    private String name(String id) {
        return rooms.getString(id, "");
    }

    private void render() {
        page.removeAllViews();
        String id = selected();
        Upnp.Renderer tv = session == null ? null : session.find(id);
        LinearLayout header = ui.line(true);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.homepad);
        header.addView(logo, ui.dp(36), ui.dp(36));
        ui.flex(header, ui.text("HomePad", 25, 800, ui.ink), 10);
        if (!id.isEmpty()) header.addView(ui.button("Find TVs", ui.spot, ui.signal, busy ? null : this::discover));
        ui.stack(page, header, 0);
        AppUpdates.Release update = AppUpdates.available(this);
        if (update != null) ui.stack(page, ui.button("Get HomePad " + update.name() + " ↗",
                ui.spot, ui.signal, () -> download(update)), 16);
        if (!id.isEmpty()) roomTabs(id);

        LinearLayout deck = ui.line(false);
        deck.setBackground(ui.round(DECK, 28, 0));
        ui.pad(deck, 12, 12);
        ui.stack(deck, screen(id, tv), 0);
        if (id.isEmpty()) {
            TextView hint = ui.text("Turn on your TV and connect to the same home Wi-Fi. "
                    + "Look for a UPnP media renderer, then give it a room name.", 15, 500, 0xffeee2db);
            ui.pad(hint, 8, 6);
            ui.stack(deck, hint, 10);
            ui.stack(deck, ui.button(busy ? "Searching…" : "Find my TV", ORANGE, BROWN,
                    busy ? null : this::discover), 10);
        } else if (tv == null) {
            ui.stack(deck, ui.button("Reconnect on Wi-Fi", ORANGE, BROWN, busy ? null : this::discover), 12);
        } else {
            controls(deck, tv);
        }
        ui.stack(page, deck, id.isEmpty() ? 24 : 12);
        if (!status.isEmpty()) {
            TextView feedback = ui.text(status, 14, 700, error ? ui.signal : ui.muted);
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.stack(page, feedback, 12);
        }
        if (!id.isEmpty()) {
            LinearLayout manage = ui.line(true);
            ui.flex(manage, ui.button("Rename", ui.card, ui.ink, busy ? null : () -> editRoom(id)), 0);
            ui.flex(manage, ui.button("Forget TV", ui.card, ui.signal, busy ? null : () -> forget(id)), 10);
            ui.stack(page, manage, 12);
        }
        apps();
        LinearLayout library = ui.line(true);
        ui.flex(library, ui.text("Library", 24, 800, ui.ink), 0);
        library.addView(ui.button("Open books", ui.spot, ui.signal,
                () -> startActivity(new android.content.Intent(this, LibraryActivity.class))));
        ui.stack(page, library, 24);
        ui.stack(page, ui.text("Read local EPUBs here or add HomePad’s Library widget to your home screen.",
                14, 500, ui.muted), 6);
        LinearLayout version = ui.line(true);
        ui.flex(version, ui.text("HomePad " + BuildConfig.VERSION_NAME, 13, 600, ui.muted), 0);
        version.addView(ui.button(checking ? "Checking…" : "Check for updates", ui.card, ui.ink,
                checking ? null : () -> checkUpdates(true)));
        ui.stack(page, version, 28);
    }

    private FrameLayout screen(String id, Upnp.Renderer tv) {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(ui.round(DECK, 18, 0));
        frame.setClipToOutline(true);
        // Let the text and minimum card height drive the layout, never the bitmap's pixel size.
        ImageView sunset = new ImageView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                setMeasuredDimension(resolveSize(0, widthSpec), resolveSize(0, heightSpec));
            }
        };
        sunset.setImageResource(R.drawable.sunset);
        sunset.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(sunset, MATCH_PARENT, MATCH_PARENT);
        LinearLayout overlay = ui.line(false);
        overlay.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xef090716, 0x50090716, 0x10090716}));
        overlay.setMinimumHeight(ui.dp(getResources().getConfiguration().screenWidthDp >= 600 ? 290 : 208));
        ui.pad(overlay, 18, 18);
        String chip = id.isEmpty() ? "Wi-Fi remote" : tv == null ? "Saved room" : "Found on Wi-Fi";
        TextView badge = ui.text(chip, 12, 800, WHITE);
        badge.setBackground(ui.round(0xd8101014, 20, 0));
        ui.pad(badge, 12, 7);
        overlay.addView(badge, WRAP_CONTENT, WRAP_CONTENT);
        overlay.addView(new Space(this), new LinearLayout.LayoutParams(1, ui.dp(32), 1));
        TextView title = ui.text(id.isEmpty() ? "One remote.\nEvery room." : name(id), 32, 800, WHITE);
        title.setAccessibilityHeading(true);
        ui.stack(overlay, title, 0);
        if (!id.isEmpty()) {
            String caption = tv == null ? "Search again to use this remote." : tv.name();
            ui.stack(overlay, ui.text(caption, 15, 700, 0xffffdfc9), 5);
        }
        frame.addView(overlay, MATCH_PARENT, MATCH_PARENT);
        return frame;
    }

    private void roomTabs(String selected) {
        HorizontalScrollView strip = new HorizontalScrollView(this);
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.line(true);
        List<String> ids = new ArrayList<>(rooms.getAll().keySet());
        ids.remove(SELECTED);
        ids.sort(Comparator.comparing(this::name, String.CASE_INSENSITIVE_ORDER));
        for (String id : ids) {
            boolean active = id.equals(selected);
            Button tab = ui.button(name(id), active ? ORANGE : ui.card, active ? BROWN : ui.ink,
                    busy ? null : () -> select(id));
            tab.setSelected(active);
            tab.setMaxWidth(ui.dp(210));
            tab.setSingleLine();
            tab.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
            params.setMarginEnd(ui.dp(8));
            row.addView(tab, params);
            if (active) strip.post(() -> strip.scrollTo(Math.max(0, tab.getLeft() - ui.dp(8)), 0));
        }
        strip.addView(row);
        ui.stack(page, strip, 18);
    }

    private void controls(LinearLayout deck, Upnp.Renderer tv) {
        if (tv.playback() != null) {
            LinearLayout playback = ui.line(true);
            ui.flex(playback, key(tv, "Play", Upnp.Command.PLAY), 0);
            ui.flex(playback, key(tv, "Pause", Upnp.Command.PAUSE), 8);
            ui.flex(playback, key(tv, "Stop", Upnp.Command.STOP), 8);
            ui.stack(deck, playback, 12);
        }
        if (tv.volume() != null) {
            LinearLayout volume = ui.line(true);
            volume.setBackground(ui.round(KEY, 28, 0));
            ui.flex(volume, key(tv, "−", Upnp.Command.LOWER), 0);
            volume.addView(ui.text("Volume", 15, 700, WHITE));
            ui.flex(volume, key(tv, "+", Upnp.Command.RAISE), 0);
            ui.stack(deck, volume, 10);
        }
    }

    private Button key(Upnp.Renderer tv, String label, Upnp.Command action) {
        boolean play = action == Upnp.Command.PLAY;
        Button key = ui.button(label, play ? ORANGE : KEY, play ? BROWN : WHITE,
                busy ? null : () -> send(tv, action));
        ui.pad(key, 4, 10);
        if (action == Upnp.Command.LOWER || action == Upnp.Command.RAISE) {
            key.setTextSize(22);
            key.setContentDescription(action == Upnp.Command.LOWER ? "Volume down" : "Volume up");
        }
        return key;
    }

    private void apps() {
        LinearLayout header = ui.line(true);
        TextView heading = ui.text("My apps", 24, 800, ui.ink);
        heading.setAccessibilityHeading(true);
        ui.flex(header, heading, 0);
        header.addView(ui.button(favorites.isEmpty() ? "Choose apps" : "Edit apps", ui.spot, ui.signal,
                busy ? null : () -> dialog = shortcuts.picker(this::refreshApps)));
        ui.stack(page, header, 28);
        ui.stack(page, ui.text(favorites.isEmpty() ? "Pick shortcuts to open apps on this device, not the TV."
                : "Opens on this device", 14, 500, ui.muted), 6);
        int columns = Math.max(2, Math.min(6, (getResources().getConfiguration().screenWidthDp - 36) / 94));
        for (int i = 0; i < favorites.size(); i += columns) {
            LinearLayout row = ui.line(true);
            for (int j = 0; j < columns; j++) {
                int gap = j == 0 ? 0 : 8;
                if (i + j >= favorites.size()) {
                    ui.flex(row, new Space(this), gap);
                    continue;
                }
                Shortcuts.App app = favorites.get(i + j);
                Button tile = ui.button(app.label(), ui.card, ui.ink, () -> shortcuts.launch(app));
                tile.setTextSize(13);
                tile.setSingleLine();
                tile.setEllipsize(TextUtils.TruncateAt.END);
                app.icon().setBounds(0, 0, ui.dp(40), ui.dp(40));
                tile.setCompoundDrawables(null, app.icon(), null, null);
                tile.setCompoundDrawablePadding(ui.dp(8));
                ui.pad(tile, 6, 14);
                ui.flex(row, tile, gap);
            }
            ui.stack(page, row, 10);
        }
    }

    private <T> void run(String message, Callable<T> work, Consumer<T> success) {
        if (busy) return;
        busy = true;
        status = message;
        error = false;
        render();
        io.execute(() -> {
            try {
                T result = work.call();
                finishWork(() -> success.accept(result));
            } catch (Exception failure) {
                finishWork(() -> {
                    error = true;
                    if (failure instanceof SocketTimeoutException) status = "TV timed out. Check power and Wi-Fi.";
                    else if (failure.getClass() == IOException.class) status = failure.getMessage();
                    else status = "Couldn’t reach the TV. Check Wi-Fi, TV settings and local network access.";
                });
            }
        });
    }

    private void finishWork(Runnable update) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            busy = false;
            update.run();
            render();
        });
    }

    private void send(Upnp.Renderer tv, Upnp.Command command) {
        WifiRemote wifi = session.wifi();
        run("Sending to " + name(selected()) + "…",
                () -> wifi.send(getSystemService(ConnectivityManager.class), tv, command),
                reply -> status = reply);
    }

    private void discover() {
        session = null;
        run("Looking for compatible TVs on Wi-Fi…", () -> {
            WifiRemote wifi = WifiRemote.current(getSystemService(ConnectivityManager.class));
            return new Session(wifi, wifi.discover());
        }, found -> {
            session = found;
            List<Upnp.Renderer> devices = found.results().devices();
            if (devices.isEmpty()) {
                error = true;
                status = found.results().skipped() > 0
                        ? "Devices replied, but no compatible controls were available."
                        : "No TVs found. Check that UPnP media rendering is enabled and both devices share Wi-Fi.";
                return;
            }
            status = found.results().skipped() == 0 ? "" : "Some devices did not offer compatible controls.";
            String[] labels = new String[devices.size()];
            for (int i = 0; i < labels.length; i++) {
                Upnp.Renderer tv = devices.get(i);
                String room = name(tv.ad().id());
                labels[i] = (room.isEmpty() ? "" : room + " · ") + tv.name() + "\n" + tv.ad().location().getHost();
            }
            dialog = new AlertDialog.Builder(this).setTitle("Choose a TV")
                    .setItems(labels, (d, index) -> {
                        String id = devices.get(index).ad().id();
                        if (rooms.contains(id)) select(id);
                        else editRoom(id);
                    }).setNegativeButton("Cancel", null).show();
        });
    }

    private void select(String id) {
        rooms.edit().putString(SELECTED, id).apply();
        RemoteWidget.refresh(this, session == null ? null : session.wifi(),
                session == null ? null : session.find(id));
        status = "";
        error = false;
        render();
    }

    private void editRoom(String id) {
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(36)});
        input.setHint("Room name");
        input.setText(name(id));
        input.selectAll();
        LinearLayout container = ui.line(false);
        ui.pad(container, 22, 8);
        ui.stack(container, input, 0);
        AlertDialog editor = new AlertDialog.Builder(this).setTitle(rooms.contains(id) ? "Rename room" : "Name this room")
                .setView(container).setNegativeButton("Cancel", null).setPositiveButton("Save", null).show();
        dialog = editor;
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String label = input.getText().toString().trim();
            if (label.isEmpty()) {
                input.setError("Enter a room name.");
                return;
            }
            for (String key : rooms.getAll().keySet()) {
                if (!SELECTED.equals(key) && !key.equals(id) && label.equalsIgnoreCase(name(key))) {
                    input.setError("Choose a different room name.");
                    return;
                }
            }
            rooms.edit().putString(id, label).apply();
            editor.dismiss();
            select(id);
        });
    }

    private void forget(String id) {
        dialog = new AlertDialog.Builder(this).setTitle("Forget " + name(id) + "?")
                .setMessage("Removes this room from HomePad. Your TV settings won’t change.")
                .setNegativeButton("Cancel", null).setPositiveButton("Forget", (d, which) -> {
                    rooms.edit().remove(id).remove(SELECTED).apply();
                    String next = rooms.getAll().keySet().stream().findFirst().orElse("");
                    if (next.isEmpty()) session = null;
                    select(next);
                }).show();
    }
}
