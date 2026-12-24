package app.homepad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static android.graphics.Color.WHITE;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static app.homepad.HomeViews.*;

public class MainActivity extends Activity {
    private static final String SELECTED = "selected";
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    // A slow status endpoint must never queue ahead of a button press.
    private final ExecutorService checks = Executors.newSingleThreadExecutor();
    private final ExecutorService keys = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = () -> checkTv(false);
    private final Runnable redrawWidget = () -> RemoteWidget.redraw(this);
    private ConnectivityManager connectivity;
    private Network wifiNetwork;
    private boolean visible;
    private Future<?> probe;
    private volatile int generation;
    private int command;
    private long retry;
    private boolean reconnecting;
    private String displayedId = "";
    private TvHub hub;
    private TvHub.Status shown;
    private TextView badge, caption, detail;
    private Button power, reconnect, updateCheck;
    private boolean powerPending;
    private Pairing pairing;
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

    private record Retained(Session session, Pairing pairing, Network wifi) {}
    private record Pairing(TvHub.Device device, String id, String label,
                           CompletableFuture<TvHub.Status> result) {}

    record Session(WifiRemote wifi, WifiRemote.Results results) {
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
        connectivity = getSystemService(ConnectivityManager.class);
        hub = TvHub.get(this);
        Retained retained = (Retained) getLastNonConfigurationInstance();
        if (retained != null) {
            session = retained.session();
            wifiNetwork = retained.wifi();
            if (retained.pairing() != null) observePairing(retained.pairing());
        } else wifiNetwork = currentWifi();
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
        if (state != null) setIntent(new Intent(this, MainActivity.class));
    }

    private Network currentWifi() {
        Network active = connectivity.getActiveNetwork();
        return active == null ? null : wifi(active, connectivity.getNetworkCapabilities(active));
    }

    private static Network wifi(Network active, NetworkCapabilities caps) {
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ? active : null;
    }

    private final ConnectivityManager.NetworkCallback networks = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            if (visible) networkUpdate(wifi(network, caps));
        }

        @Override public void onLost(Network network) {
            if (visible && network.equals(wifiNetwork)) networkUpdate(null);
        }
    };

    private void networkUpdate(Network next) {
        if (Objects.equals(next, wifiNetwork)) return;
        wifiNetwork = next;
        session = null;
        hub.networkChanged();
        if (favorites != null) render();
        restartChecks();
    }

    private final SharedPreferences.OnSharedPreferenceChangeListener roomChange = (prefs, key) -> {
        // A home-screen widget can switch rooms while the activity is still visible.
        if (SELECTED.equals(key) && !selected().equals(displayedId)) {
            if (dialog != null) dialog.dismiss();
            if (!busy) status = "";
            render();
            restartChecks();
        }
    };

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        connectivity.registerDefaultNetworkCallback(networks, main);
        rooms.registerOnSharedPreferenceChangeListener(roomChange);
        networkUpdate(currentWifi());
    }

    @Override protected void onResume() {
        super.onResume();
        if (!selected().equals(displayedId) && !busy) status = "";
        refreshApps();
        restartChecks();
        widgetAction();
        AppUpdates.notifyIfAllowed(this);
        checkUpdates(false);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (visible) widgetAction();
    }

    private void widgetAction() {
        Intent intent = getIntent();
        boolean pair = RemoteWidget.PAIR.equals(intent.getAction());
        if (!pair && !RemoteWidget.POWER.equals(intent.getAction())) return;
        setIntent(new Intent(this, MainActivity.class));
        RemoteWidget.Room room = RemoteWidget.Room.current(this);
        if (busy || room == null || !room.matches(intent) || !TvHub.vendor(room.id())) return;
        if (dialog != null) dialog.dismiss();
        if (pair) confirmPair(room);
        else if ("samsung".equals(TvHub.kind(room.id()))) confirmPower(room);
    }

    @Override protected void onStop() {
        visible = false;
        rooms.unregisterOnSharedPreferenceChangeListener(roomChange);
        connectivity.unregisterNetworkCallback(networks);
        stopChecks();
        super.onStop();
    }

    private void checkUpdates(boolean manual) {
        if (checking) return;
        checking = true;
        AppUpdates.Release previous = AppUpdates.available(this);
        updateButton();
        AppUpdates.check(this, manual, ok -> {
            checking = false;
            if (isFinishing() || isDestroyed()) return;
            if (!Objects.equals(previous, AppUpdates.available(this))) render();
            else updateButton();
            if (manual && (!ok || AppUpdates.available(this) == null))
                Toast.makeText(this, ok ? "HomePad is up to date" : "Couldn’t check for updates. Try again later.",
                        Toast.LENGTH_SHORT).show();
        });
    }

    private void updateButton() {
        updateCheck.setText(checking ? "Checking…" : "Check for updates");
        enabled(updateCheck, !checking);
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
        return new Retained(session, pairing, wifiNetwork);
    }

    @Override protected void onDestroy() {
        if (pairing != null && isChangingConfigurations()) io.shutdown();
        else io.shutdownNow();
        checks.shutdownNow();
        keys.shutdownNow();
        main.removeCallbacksAndMessages(null);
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
        displayedId = id;
        boolean vendor = TvHub.vendor(id);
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
        if (!status.isEmpty()) {
            TextView feedback = ui.text(status, 14, 700, error ? ui.signal : ui.muted);
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.stack(page, feedback, 12);
        }

        LinearLayout deck = ui.line(false);
        deck.setBackground(ui.round(DECK, 28, 0));
        ui.pad(deck, 12, 12);
        if (vendor) vendorDeck(deck, id);
        else ui.stack(deck, screen(id, tv), 0);
        if (id.isEmpty()) {
            TextView hint = ui.text("Turn on your TV and connect to the same home Wi-Fi. "
                    + "Find a Samsung TV, LG webOS TV, Fire TV or UPnP media renderer.", 15, 500, 0xffeee2db);
            ui.pad(hint, 8, 6);
            ui.stack(deck, hint, 10);
            ui.stack(deck, ui.button(pairing != null ? "Pairing…" : busy ? "Searching…" : "Find my TV", ORANGE, BROWN,
                    busy ? null : this::discover), 10);
        } else if (!vendor && tv == null) {
            ui.stack(deck, ui.button("Reconnect on Wi-Fi", ORANGE, BROWN, busy ? null : this::discover), 12);
        } else if (!vendor) {
            controls(deck, tv);
        }
        ui.stack(page, deck, id.isEmpty() ? 24 : 12);
        if (vendor) {
            LinearLayout connection = ui.line(true);
            reconnect = ui.button("Reconnect", ui.spot, ui.signal, () -> checkTv(true));
            ui.flex(connection, reconnect, 0);
            ui.flex(connection, ui.button("Pair again", ui.card, ui.ink,
                    busy ? null : () -> confirmPair(RemoteWidget.Room.current(this))), 10);
            ui.stack(page, connection, 12);
            showStatus(hub.cached(id));
        }
        if (!id.isEmpty()) {
            LinearLayout manage = ui.line(true);
            ui.flex(manage, ui.button("Rename", ui.card, ui.ink, busy ? null : () -> editRoom(id)), 0);
            ui.flex(manage, ui.button("Forget TV", ui.card, ui.signal, busy ? null : () -> forget(id)), 10);
            ui.stack(page, manage, 12);
        }
        ui.stack(page, ui.button("Fire TV setup guide", ui.card, ui.ink, busy ? null : this::fireGuide), 12);
        apps();
        LinearLayout library = ui.line(true);
        ui.flex(library, ui.text("Library", 24, 800, ui.ink), 0);
        library.addView(ui.button("Open books", ui.spot, ui.signal,
                () -> startActivity(new Intent(this, LibraryActivity.class))));
        ui.stack(page, library, 24);
        ui.stack(page, ui.text("Read local EPUBs here or add HomePad’s Library widget to your home screen.",
                14, 500, ui.muted), 6);
        LinearLayout version = ui.line(true);
        ui.flex(version, ui.text("HomePad " + BuildConfig.VERSION_NAME, 13, 600, ui.muted), 0);
        updateCheck = ui.button("Check for updates", ui.card, ui.ink, () -> checkUpdates(true));
        updateButton();
        version.addView(updateCheck);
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
        boolean vendor = TvHub.vendor(id);
        overlay.setMinimumHeight(ui.dp(vendor ? 140 :
                getResources().getConfiguration().screenWidthDp >= 600 ? 290 : 208));
        ui.pad(overlay, 16, vendor ? 12 : 18);
        String chip = id.isEmpty() ? "Wi-Fi remote" : tv == null ? "Saved room" : "Found on Wi-Fi";
        badge = ui.text(chip, 12, 800, WHITE);
        badge.setBackground(ui.round(0xd8101014, 20, 0));
        ui.pad(badge, 12, 7);
        overlay.addView(badge, WRAP_CONTENT, WRAP_CONTENT);
        overlay.addView(new Space(this), new LinearLayout.LayoutParams(1, ui.dp(vendor ? 10 : 32), 1));
        TextView title = ui.text(id.isEmpty() ? "One remote.\nEvery room." : name(id), vendor ? 25 : 32, 800, WHITE);
        title.setAccessibilityHeading(true);
        ui.stack(overlay, title, 0);
        if (vendor) {
            caption = ui.text("", 15, 700, 0xffffdfc9);
            caption.setMaxLines(2);
            caption.setEllipsize(TextUtils.TruncateAt.END);
            ui.stack(overlay, caption, 5);
        } else if (!id.isEmpty()) {
            ui.stack(overlay, ui.text(tv == null ? "Search again to use this remote." : tv.name(),
                    15, 700, 0xffffdfc9), 5);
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

    private static String brand(String kind) {
        return switch (kind) {
            case "fire" -> "Fire TV";
            case "lg" -> "LG webOS";
            default -> "Samsung";
        };
    }

    private void vendorDeck(LinearLayout deck, String id) {
        boolean wide = getResources().getConfiguration().screenWidthDp >= 600;
        LinearLayout top = ui.line(wide);
        LinearLayout pad = ui.line(false);
        pad.setBackground(ui.round(0xff1b1c21, 22, 0));
        ui.pad(pad, 6, 6);
        LinearLayout info = ui.line(false);
        ui.stack(info, screen(id, null), 0);
        if (wide) {
            ui.flex(top, info, 0);
            ui.flex(top, pad, 12);
        } else {
            ui.stack(top, info, 0);
            ui.stack(top, pad, 10);
        }
        ui.stack(deck, top, 0);
        keyRow(pad, 0, tvKey(id, "Back", "back"), tvKey(id, "↑", "up"), tvKey(id, "Home", "home"));
        keyRow(pad, 6, tvKey(id, "←", "left"), tvKey(id, "OK", "ok"), tvKey(id, "→", "right"));
        keyRow(pad, 6, tvKey(id, "Menu", "menu"), tvKey(id, "↓", "down"), tvKey(id, "Input", "input"));
        power = ui.button("Power", KEY, ORANGE, () -> {
            RemoteWidget.Room room = RemoteWidget.Room.current(this);
            if (room == null || !id.equals(room.id()) || shown == null) return;
            String action = RemoteWidget.powerAction(room, shown);
            if (shown.powerChoice() || RemoteWidget.POWER.equals(action)) confirmPower(room);
            else send(room, action);
        });
        ui.pad(power, 4, 10);
        keyRow(deck, 10, tvKey(id, "Play", "play"), tvKey(id, "Pause", "pause"), power);
        keyRow(deck, 8, tvKey(id, "Vol −", "voldn"), tvKey(id, "Mute", "mute"), tvKey(id, "Vol +", "volup"));
        detail = ui.text("", 14, 600, 0xffffdfc9);
        detail.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.pad(detail, 6, 2);
        ui.stack(deck, detail, 10);
    }

    private void keyRow(LinearLayout parent, int gap, Button... buttons) {
        LinearLayout row = ui.line(true);
        for (int i = 0; i < buttons.length; i++) ui.flex(row, buttons[i], i == 0 ? 0 : 6);
        ui.stack(parent, row, gap);
    }

    private Button tvKey(String id, String label, String action) {
        boolean ok = action.equals("ok");
        boolean arrow = label.length() == 1;
        Button key = ui.button(label, ok ? ORANGE : arrow ? 0xff3b3c44 : KEY, ok ? BROWN : WHITE, () -> {
            RemoteWidget.Room room = RemoteWidget.Room.current(this);
            if (room != null && id.equals(room.id())) send(room, action);
        });
        ui.pad(key, 4, 8);
        if (arrow) {
            key.setTextSize(23);
            key.setContentDescription(Character.toUpperCase(action.charAt(0)) + action.substring(1));
        }
        if (action.equals("voldn")) key.setContentDescription("Volume down");
        if (action.equals("volup")) key.setContentDescription("Volume up");
        return key;
    }

    private void showStatus(TvHub.Status value) {
        shown = value;
        String state = value == null ? "checking" : value.state();
        String chip = switch (state) {
            case "on" -> value.powerChoice() ? "Connected" : "On";
            case "off" -> "Off";
            case "asleep" -> "Standby";
            case "pair" -> "Pairing needed";
            case "adb" -> "Check ADB";
            case "busy" -> "Connecting";
            case "missing" -> "Not found";
            default -> "Checking";
        };
        badge.setText(brand(TvHub.kind(displayedId)) + "  ·  " + chip);
        caption.setText(value == null ? "Checking connection…" : value.title());
        String note = value == null ? "" : value.detail();
        detail.setText(note);
        detail.setVisibility(TextUtils.isEmpty(note) ? View.GONE : View.VISIBLE);
        RemoteWidget.Room room = RemoteWidget.Room.current(this);
        String action = value == null || value.powerChoice() || room == null ? RemoteWidget.POWER :
                RemoteWidget.powerAction(room, value);
        power.setText(powerPending ? "Wait…" : switch (action) {
            case "on" -> "Turn on";
            case "off" -> "Turn off";
            default -> "Power…";
        });
        enabled(power, !powerPending && value != null && !state.equals("busy")
                && !state.equals("adb") && !state.equals("pair"));
        reconnect.setText(reconnecting ? "Connecting…" : "Reconnect");
        enabled(reconnect, !reconnecting && pairing == null);
    }

    private static void enabled(Button button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.5f);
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

    private void stopChecks() {
        generation++;
        main.removeCallbacks(poll);
        if (probe != null) probe.cancel(true);
        probe = null;
        reconnecting = false;
        powerPending = false;
    }

    private void restartChecks() {
        stopChecks();
        retry = 5000;
        if (visible && TvHub.vendor(displayedId) && pairing == null) {
            showStatus(hub.cached(displayedId));
            checkTv(false);
        }
    }

    private void checkTv(boolean reconnectNow) {
        String id = displayedId;
        if (!visible || pairing != null || !TvHub.vendor(id)) return;
        if (probe != null) {
            if (!reconnectNow || reconnecting) return;
            probe.cancel(true);
        }
        main.removeCallbacks(poll);
        if (reconnectNow) {
            reconnecting = true;
            showStatus(shown);
        }
        int stamp = generation;
        int before = command;
        probe = checks.submit(() -> {
            TvHub.Status result;
            try {
                result = readStatus(id, reconnectNow);
            } catch (IOException | RuntimeException failure) {
                result = new TvHub.Status("missing", "Can’t reach TV", message(failure), false);
            }
            TvHub.Status value = result;
            main.post(() -> {
                if (stamp != generation || reconnecting != reconnectNow || !id.equals(selected())) return;
                probe = null;
                reconnecting = false;
                if (before == command) {
                    if (reconnectNow || !value.equals(shown) || !TextUtils.equals(value.detail(), detail.getText())) {
                        showStatus(value);
                        RemoteWidget.redraw(this);
                    }
                } else if (reconnectNow) showStatus(shown);
                retry = "on".equals(value.state()) ? 7000 : Math.min(60000, 2 * retry);
                main.postDelayed(poll, retry);
            });
        });
    }

    private void send(RemoteWidget.Room room, String action) {
        if (!visible || !room.equals(RemoteWidget.Room.current(this))) return;
        boolean powerAction = switch (action) {
            case "on", "off", "checkedOn", "checkedOff", "alreadyOn" -> true;
            default -> false;
        };
        if (powerAction) {
            if (powerPending) return;
            powerPending = true;
            showStatus(shown);
        }
        int stamp = generation;
        command++;
        long expiry = SystemClock.elapsedRealtime() + 5000;
        keys.execute(() -> {
            BooleanSupplier current = () -> stamp == generation
                    && room.equals(RemoteWidget.Room.current(this));
            if (!current.getAsBoolean()) return;
            try {
                if (SystemClock.elapsedRealtime() >= expiry) throw new IOException("Tap expired. Check the screen.");
                TvHub.Status result = press(room.id(), action, current);
                main.post(() -> {
                    if (stamp != generation || !room.equals(RemoteWidget.Room.current(this))) return;
                    command++;
                    if (powerAction) powerPending = false;
                    if (powerAction || !result.equals(shown) || !TextUtils.equals(result.detail(), detail.getText())) {
                        showStatus(result);
                        main.removeCallbacks(redrawWidget);
                        main.postDelayed(redrawWidget, 250);
                    }
                    main.removeCallbacks(poll);
                    main.postDelayed(poll, 1800);
                });
            } catch (IOException | RuntimeException failure) {
                main.post(() -> {
                    if (stamp != generation || !room.equals(RemoteWidget.Room.current(this))) return;
                    if (powerAction) {
                        powerPending = false;
                        showStatus(shown);
                    }
                    detail.setText(message(failure));
                    detail.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    private void confirmPower(RemoteWidget.Room room) {
        String[] labels = {"Screen is off · Turn on", "Screen is on · Turn off", "Already on · No power key"};
        String[] actions = {"checkedOn", "checkedOff", "alreadyOn"};
        dialog = new AlertDialog.Builder(this).setTitle("Check the screen in " + room.name())
                .setItems(labels, (d, index) -> send(room, actions[index]))
                .setNegativeButton("Cancel", null).show();
    }

    private static String message(Exception failure) {
        if (failure instanceof SocketTimeoutException) return "TV timed out. Check power and Wi-Fi.";
        if (failure.getClass() == IOException.class && !TextUtils.isEmpty(failure.getMessage())) return failure.getMessage();
        return "Couldn’t reach the TV. Check Wi-Fi, TV settings and local network access.";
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
                    status = message(failure);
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
        RemoteWidget.Room room = RemoteWidget.Room.current(this);
        if (room == null || !room.id().equals(tv.ad().id())) return;
        run("Sending to " + name(selected()) + "…",
                () -> wifi.send(connectivity, tv, command, () -> room.equals(RemoteWidget.Room.current(this))),
                reply -> status = room.equals(RemoteWidget.Room.current(this)) ? reply : "");
    }

    private record Choice(String id, String name, String host, TvHub.Device device) {}
    record Scan(Session session, List<TvHub.Device> devices) {}

    // Network operations stay off the UI thread and can be simulated without a live Wi-Fi link.
    TvHub.Status readStatus(String id, boolean reconnectNow) throws IOException {
        return hub.status(id, reconnectNow);
    }

    TvHub.Status press(String id, String action, BooleanSupplier current) throws IOException {
        return hub.send(id, action, current);
    }

    TvHub.Status approve(TvHub.Device device, String id, String label) throws IOException {
        return device == null ? hub.pairAgain(id) : hub.pair(device, label);
    }

    Scan scan() throws Exception {
        Future<List<TvHub.Device>> vendors = io.submit(hub::discover);
        Session found = null;
        IOException problem = null;
        try {
            WifiRemote wifi = WifiRemote.current(connectivity);
            found = new Session(wifi, wifi.discover());
        } catch (IOException offline) {
            problem = offline;
        }
        try {
            List<TvHub.Device> devices = vendors.get();
            if (devices.isEmpty() && problem != null) throw problem;
            return new Scan(found, devices);
        } catch (java.util.concurrent.ExecutionException failure) {
            if (problem != null) throw problem;
            if (found.results().devices().isEmpty() && failure.getCause() instanceof IOException e) throw e;
            return new Scan(found, java.util.Collections.emptyList());
        }
    }

    private void discover() {
        Network start = wifiNetwork;
        run("Looking for compatible TVs on Wi-Fi…", this::scan, scan -> {
            if (!Objects.equals(start, wifiNetwork)) {
                error = true;
                status = "Wi-Fi changed. Find your TV again.";
                return;
            }
            chooseTv(scan);
        });
    }

    private void chooseTv(Scan scan) {
        session = scan.session();
        List<Choice> choices = new ArrayList<>();
        // Never replace a saved renderer with a different control protocol on the same host.
        if (session != null) {
            for (Upnp.Renderer tv : session.results().devices()) {
                choices.add(new Choice(tv.ad().id(), tv.name(), tv.ad().location().getHost(), null));
            }
        }
        for (TvHub.Device tv : scan.devices()) choices.add(new Choice(tv.id(), tv.name(), tv.host(), tv));
        if (choices.isEmpty()) {
            error = true;
            status = session != null && session.results().skipped() > 0
                    ? "Devices replied, but no compatible controls were available."
                    : "No TVs found. Check power and Wi-Fi. For Fire TV, see the setup guide.";
            return;
        }
        status = "";
        choices.sort(Comparator.comparingInt(c -> rooms.contains(c.id()) ? 0 : c.device() != null ? 1 : 2));
        String[] labels = new String[choices.size()];
        for (int i = 0; i < labels.length; i++) {
            Choice c = choices.get(i);
            String kind = c.device() == null ? "UPnP" : brand(c.device().kind());
            String prefix = rooms.contains(c.id()) ? name(c.id()) + " · " : "";
            labels[i] = prefix + c.name() + "\n" + kind + " · " + c.host();
        }
        dialog = new AlertDialog.Builder(this).setTitle("Choose a TV")
                .setItems(labels, (d, index) -> {
                    Choice choice = choices.get(index);
                    if (rooms.contains(choice.id())) select(choice.id());
                    else if (choice.device() != null && choice.device().adbOff()) fireGuide();
                    else editRoom(choice.id(), choice.device());
                }).setNegativeButton("Cancel", null).setNeutralButton("Fire TV guide", (d, w) -> fireGuide()).show();
    }

    private void fireGuide() {
        dialog = new AlertDialog.Builder(this).setTitle("Set up Fire TV")
                .setMessage(TvHub.guide("fire"))
                .setNegativeButton("Close", null).setPositiveButton("Find TVs", (d, w) -> discover()).show();
    }

    private void select(String id) {
        saveSelection(rooms.edit(), id);
    }

    private void saveSelection(SharedPreferences.Editor editor, String id) {
        displayedId = id;
        editor.putString(SELECTED, id).apply();
        RemoteWidget.refresh(this, session == null ? null : session.wifi(),
                session == null ? null : session.find(id));
        status = "";
        error = false;
        render();
        restartChecks();
    }

    private void editRoom(String id) {
        editRoom(id, null);
    }

    private void editRoom(String id, TvHub.Device device) {
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(36)});
        input.setHint("Room name");
        input.setText(name(id));
        input.selectAll();
        LinearLayout container = ui.line(false);
        ui.pad(container, 22, 8);
        ui.stack(container, input, 0);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(rooms.contains(id) ? "Rename room" : "Name this room")
                .setView(container).setNegativeButton("Cancel", null);
        if (device != null) builder.setMessage(TvHub.guide(device.kind()));
        AlertDialog editor = builder.setPositiveButton(device == null ? "Save" : "Pair", null).show();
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
            editor.dismiss();
            if (device == null) saveSelection(rooms.edit().putString(id, label), id);
            else pair(device, id, label);
        });
    }

    private void confirmPair(RemoteWidget.Room room) {
        if (room == null || busy) return;
        dialog = new AlertDialog.Builder(this).setTitle("Pair " + room.name() + " again?")
                .setMessage(TvHub.guide(TvHub.kind(room.id())) + "\n\nYour existing pairing stays until a new one succeeds.")
                .setNegativeButton("Cancel", null).setPositiveButton("Pair again", (d, which) -> {
                    if (room.equals(RemoteWidget.Room.current(this))) pair(null, room.id(), room.name());
                }).show();
    }

    private void pair(TvHub.Device device, String id, String label) {
        if (busy) return;
        stopChecks();
        CompletableFuture<TvHub.Status> result = new CompletableFuture<>();
        observePairing(new Pairing(device, id, label, result));
        render();
        io.execute(() -> {
            try {
                result.complete(approve(device, id, label));
            } catch (IOException | RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        });
    }

    private void observePairing(Pairing request) {
        pairing = request;
        busy = true;
        error = false;
        status = "Approve HomePad on the TV to finish pairing " + request.label() + "…";
        request.result().whenComplete((reply, failure) -> main.post(() -> {
            if (isDestroyed() || isFinishing() || request != pairing) return;
            pairing = null;
            busy = false;
            if (failure == null && "on".equals(reply.state())) {
                saveSelection(rooms.edit().putString(request.id(), request.label()), request.id());
                return;
            }
            error = true;
            status = failure instanceof Exception e ? message(e) : reply.title() + " · " + reply.detail();
            render();
            restartChecks();
            if (!visible) return;
            dialog = new AlertDialog.Builder(this).setTitle("Couldn’t pair " + request.label())
                    .setMessage(status).setNegativeButton("Close", null)
                    .setPositiveButton("Try again", (d, w) -> pair(request.device(), request.id(), request.label()))
                    .show();
        }));
    }

    private void forget(String id) {
        dialog = new AlertDialog.Builder(this).setTitle("Forget " + name(id) + "?")
                .setMessage("Removes this room from HomePad. Your TV settings won’t change.")
                .setNegativeButton("Cancel", null).setPositiveButton("Forget", (d, which) -> {
                    if (!id.equals(selected())) return;
                    stopChecks();
                    if (TvHub.vendor(id)) hub.forget(id);
                    String next = rooms.getAll().keySet().stream().filter(k -> !k.equals(SELECTED) && !k.equals(id))
                            .min(Comparator.comparing(this::name, String.CASE_INSENSITIVE_ORDER)).orElse("");
                    if (next.isEmpty()) session = null;
                    saveSelection(rooms.edit().remove(id), next);
                }).show();
    }
}
