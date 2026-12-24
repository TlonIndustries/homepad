package app.homepad;

import android.app.Application;
import android.app.PendingIntent;
import android.app.Service;
import android.appwidget.AppWidgetHostView;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import app.homepad.RemoteWidget.Layout;
import app.homepad.RemoteWidget.Room;

import static app.homepad.Upnp.Command.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class RemoteWidgetTest {
    private Application app;
    private SharedPreferences rooms;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        rooms = app.getSharedPreferences("rooms", 0);
        rooms.edit().putString("uuid:1", "study").putString("uuid:2", "Kitchen")
                .putString("uuid:3", "attic").putString("selected", "uuid:2").apply();
        RemoteWidget.refresh(app);
    }

    private Intent tap(Upnp.Command key) {
        return shadowOf(Room.current(app).button(app, key)).getSavedIntent();
    }

    private void next() {
        Intent intent = shadowOf(Room.current(app).next(app)).getSavedIntent();
        new RemoteWidget().onReceive(app, intent);
    }

    private View inflate() {
        return RemoteWidget.views(app).apply(app, new FrameLayout(app));
    }

    private Room selectVendor(String kind) {
        String id = kind + ":simulated";
        rooms.edit().putString(id, "Solarium").putString("selected", id).apply();
        RemoteWidget.refresh(app);
        return Room.current(app);
    }

    private Intent tap(String action) {
        PendingIntent pi = Room.current(app).button(app, action);
        assertTrue(pi.isForegroundService());
        assertTrue(pi.isImmutable());
        return shadowOf(pi).getSavedIntent();
    }

    @Test public void vendorControlsAreAccessibleAndSendOnlyTheirOwnKeys() {
        Room room = selectVendor("fire");
        TvHub.Status playing = new TvHub.Status("on", "Cinema · Playing", "Orbit", false);
        int[] ids = {R.id.remote_up, R.id.remote_down, R.id.remote_left, R.id.remote_right,
                R.id.remote_ok, R.id.remote_back, R.id.remote_home, R.id.remote_menu,
                R.id.remote_input, R.id.remote_play, R.id.remote_pause, R.id.remote_lower,
                R.id.remote_raise, R.id.remote_mute, R.id.remote_power, R.id.remote_reconnect};
        String[] actions = {"up", "down", "left", "right", "ok", "back", "home", "menu",
                "input", "play", "pause", "voldn", "volup", "mute", "off", "reconnect"};
        for (int[] size : new int[][]{{184, 400}, {280, 300}, {400, 360}}) {
            View root = RemoteWidget.vendorViews(app, room, playing,
                    size[0] >= 280 ? Layout.WIDE : Layout.TALL)
                    .apply(app, new AppWidgetHostView(app));
            root.measure(View.MeasureSpec.makeMeasureSpec(size[0], View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(size[1], View.MeasureSpec.EXACTLY));
            root.layout(0, 0, size[0], size[1]);
            assertEquals("Solarium", root.<TextView>findViewById(R.id.remote_room).getText().toString());
            assertEquals("Cinema · Playing", root.<TextView>findViewById(R.id.remote_status).getText().toString());
            assertEquals("Orbit", root.<TextView>findViewById(R.id.remote_detail).getText().toString());
            assertNull(shadowOf(app).getNextStartedService());
            for (int i = 0; i < ids.length; i++) {
                View key = root.findViewById(ids[i]);
                assertTrue(actions[i], key.getWidth() >= 48 && key.getHeight() >= 48);
                assertTrue(key instanceof TextView || key.getContentDescription() != null);
                assertTrue(key.performClick());
                Intent intent = shadowOf(app).getNextStartedService();
                assertEquals(new ComponentName(app, RemotePress.class), intent.getComponent());
                assertEquals(actions[i], RemotePress.vendorCommand(intent, 0, room));
                assertNull(RemotePress.command(intent, 0, room));
            }
        }
        assertNull(shadowOf(app).getNextStartedActivity());
    }

    @Test public void compactPanelKeepsTheRoomAndNeverStartsACommand() {
        Room room = selectVendor("fire");
        Intent change = shadowOf(room.broadcast(app, RemoteWidget.PANEL)).getSavedIntent();
        View root = inflate();
        assertTrue(root.findViewById(R.id.remote_panel).hasOnClickListeners());
        assertEquals(View.VISIBLE, root.findViewById(R.id.remote_pad).getVisibility());
        assertEquals(View.GONE, root.findViewById(R.id.remote_media).getVisibility());
        new RemoteWidget().onReceive(app, change);
        root = inflate();
        assertEquals(room, Room.current(app));
        assertEquals(View.GONE, root.findViewById(R.id.remote_pad).getVisibility());
        assertEquals(View.VISIBLE, root.findViewById(R.id.remote_media).getVisibility());
        root.measure(View.MeasureSpec.makeMeasureSpec(184, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(168, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 184, 168);
        assertTrue(root.findViewById(R.id.remote_pair).getHeight() > 0);
        RemoteWidget.refresh(app);
        new RemoteWidget().onReceive(app, change);
        assertEquals(View.VISIBLE, inflate().findViewById(R.id.remote_pad).getVisibility());
        assertNull(shadowOf(app).getNextStartedService());
    }

    @Test public void uncertainSamsungPowerAndPairingOnlyOpenRoomBoundDialogs() {
        Room room = selectVendor("samsung");
        new RemoteWidget().onReceive(app, shadowOf(room.broadcast(app, RemoteWidget.PANEL)).getSavedIntent());
        View root = inflate();
        assertEquals("Power…", root.<TextView>findViewById(R.id.remote_power).getText().toString());
        assertTrue(root.findViewById(R.id.remote_power).performClick());
        Intent power = shadowOf(app).getNextStartedActivity();
        assertEquals("app.homepad.POWER", power.getAction());
        assertTrue(root.findViewById(R.id.remote_pair).performClick());
        Intent pair = shadowOf(app).getNextStartedActivity();
        assertEquals("app.homepad.PAIR", pair.getAction());
        for (Intent intent : List.of(power, pair)) {
            assertEquals(new ComponentName(app, MainActivity.class), intent.getComponent());
            assertTrue(room.matches(intent));
            assertNull(RemotePress.vendorCommand(intent, 0, room));
        }
        TvHub.Status ambiguous = new TvHub.Status("on", "Connected", "", true);
        root = RemoteWidget.vendorViews(app, room, ambiguous, Layout.WIDE).apply(app, new AppWidgetHostView(app));
        assertTrue(root.findViewById(R.id.remote_power).performClick());
        assertEquals("app.homepad.POWER", shadowOf(app).getNextStartedActivity().getAction());
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals("off", RemoteWidget.powerAction(room, new TvHub.Status("on", "", "", false)));
        assertEquals("on", RemoteWidget.powerAction(room, new TvHub.Status("off", "", "", false)));
        RemoteWidget.refresh(app);
        assertFalse(Room.current(app).matches(power));
        assertFalse(Room.current(app).matches(pair));
    }

    @Test public void vendorTapsRejectOtherProtocolsRetriesAndStaleGenerations() {
        assertNull(RemotePress.vendorCommand(tap("ok"), 0, Room.current(app)));
        Room room = selectVendor("lg");
        Intent ok = tap("ok");
        assertNull(RemotePress.command(tap(PLAY), 0, room));
        assertNull(RemotePress.vendorCommand(tap("pair"), 0, room));
        assertNull(RemotePress.vendorCommand(tap("toggle"), 0, room));
        assertNull(RemotePress.vendorCommand(ok, Service.START_FLAG_RETRY, room));
        assertNull(RemotePress.vendorCommand(ok, Service.START_FLAG_REDELIVERY, room));
        assertNull(RemotePress.vendorCommand(new Intent(ok).putExtra("room", "uuid:2"), 0, room));
        next();
        Room again = selectVendor("lg");
        assertNull(RemotePress.vendorCommand(ok, 0, again));
        assertEquals("ok", RemotePress.vendorCommand(tap("ok"), 0, again));
    }

    @Test public void rendersAtBothSizesWithoutStartingServiceAndClearsForgottenControls() {
        View root = inflate();
        assertEquals("Kitchen", root.<TextView>findViewById(R.id.remote_room).getText().toString());
        for (int[] size : new int[][]{{184, 168}, {400, 320}}) {
            root.measure(View.MeasureSpec.makeMeasureSpec(size[0], View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(size[1], View.MeasureSpec.EXACTLY));
            root.layout(0, 0, size[0], size[1]);
            for (int id : new int[]{R.id.remote_play, R.id.remote_pause, R.id.remote_stop,
                    R.id.remote_lower, R.id.remote_raise, R.id.remote_open, R.id.remote_next}) {
                View key = root.findViewById(id);
                assertTrue(key.hasOnClickListeners());
                assertTrue(key.getWidth() >= 48 && key.getHeight() >= 48);
                assertNotNull(key.getContentDescription());
            }
        }
        rooms.edit().remove("uuid:2").apply();
        RemoteWidget.views(app).reapply(app, root);
        assertEquals(View.GONE, root.findViewById(R.id.remote_playback).getVisibility());
        assertEquals(View.GONE, root.findViewById(R.id.remote_volume).getVisibility());
        assertEquals(View.GONE, root.findViewById(R.id.remote_next).getVisibility());
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(new ComponentName(app, MainActivity.class),
                shadowOf(RemoteWidget.open(app)).getSavedIntent().getComponent());
    }

    @Test public void cycleUsesTheAppSelectionAndOrderAndNeverRetargetsOldButtons() {
        Room initial = Room.current(app);
        Intent play = tap(PLAY);
        Intent oldNext = shadowOf(initial.next(app)).getSavedIntent();
        next();
        assertEquals("uuid:1", rooms.getString("selected", ""));
        new RemoteWidget().onReceive(app, oldNext);
        assertEquals("study", Room.current(app).name());
        assertNull(RemotePress.command(play, 0, Room.current(app)));
        next();
        assertEquals("attic", Room.current(app).name());
        next();
        assertEquals(initial.id(), Room.current(app).id());
        assertNull(RemotePress.command(play, 0, Room.current(app)));
        assertEquals(PLAY, RemotePress.command(tap(PLAY), 0, Room.current(app)));
        assertNull(shadowOf(app).getNextStartedService());
    }

    @Test public void onlyOriginalExplicitForegroundTapsCanSend() {
        Room room = Room.current(app);
        for (Upnp.Command key : Upnp.Command.values()) {
            PendingIntent pi = room.button(app, key);
            assertTrue(pi.isForegroundService());
            assertTrue(pi.isImmutable());
            Intent intent = shadowOf(pi).getSavedIntent();
            assertEquals(new ComponentName(app, RemotePress.class), intent.getComponent());
            assertEquals(key, RemotePress.command(intent, 0, room));
            assertNull(RemotePress.command(intent, Service.START_FLAG_RETRY, room));
            assertNull(RemotePress.command(intent, Service.START_FLAG_REDELIVERY, room));
        }
        assertNull(RemotePress.command(null, 0, room));
        assertNull(RemotePress.command(new Intent(tap(STOP)).setAction("OTHER"), 0, room));
        assertNull(RemotePress.command(new Intent(tap(STOP)).putExtra("room", "uuid:1"), 0, room));
        assertNull(RemotePress.command(tap(STOP), 0, null));
    }

    @Test public void freshlySelectedRoomShowsOnlyKnownControlsBeforeAnyTap() throws Exception {
        var ctor = WifiRemote.class.getDeclaredConstructor(android.net.Network.class, android.net.LinkAddress.class);
        ctor.setAccessible(true);
        WifiRemote wifi = ctor.newInstance(null, null); // no network needed for display
        var url = java.net.URI.create("http://192.0.2.1/control");
        var tv = new Upnp.Renderer(new Ssdp.Advertisement("uuid:2", url), "Speaker",
                null, new Upnp.Service("RenderingControl", url));
        RemoteWidget.refresh(app, wifi, tv);
        View view = inflate();
        assertEquals(View.GONE, view.findViewById(R.id.remote_playback).getVisibility());
        assertEquals(View.VISIBLE, view.findViewById(R.id.remote_volume).getVisibility());
        next();
        RemoteWidget.refresh(app, wifi, tv); // the old speaker cannot restrict a new room
        RemoteWidget.views(app).reapply(app, view);
        assertEquals(View.VISIBLE, view.findViewById(R.id.remote_playback).getVisibility());
        assertNull(shadowOf(app).getNextStartedService());
    }

    public static final class SimulatedPress extends RemotePress {
        final CountDownLatch searching = new CountDownLatch(1);
        final CountDownLatch discovery = new CountDownLatch(1);
        final List<Upnp.Command> sent = new ArrayList<>();
        final List<String> keys = new ArrayList<>();
        int reconnects;
        int searches;
        boolean fail;
        boolean playback = true;

        @Override TvHub.Status reconnect(Room room) {
            reconnects++;
            return new TvHub.Status("pair", "Needs pairing", "Pair again", false);
        }

        @Override TvHub.Status send(Room room, String action, BooleanSupplier current) throws IOException {
            searching.countDown();
            try {
                if (!discovery.await(5, TimeUnit.SECONDS)) throw new AssertionError("Send blocked");
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            if (current.getAsBoolean()) keys.add(action);
            if (fail) throw new IOException("Unknown outcome");
            return new TvHub.Status("on", "Connected", "", false);
        }

        @Override Link connect(Room room) throws InterruptedException {
            searches++;
            searching.countDown();
            if (!discovery.await(5, TimeUnit.SECONDS)) throw new AssertionError("Discovery blocked");
            return new Link(room, playback, true, (key, current) -> {
                sent.add(key);
                if (fail) throw new IOException("Unknown outcome");
                return "Accepted";
            });
        }

        void complete() throws Exception {
            discovery.countDown();
            serial.submit(() -> {}).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    @Test public void vendorReconnectIsStatusOnlyAndStaleSamsungPowerIsNotSent() throws Exception {
        Room room = selectVendor("samsung");
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            service.onStartCommand(tap("on"), 0, 1);
            service.onStartCommand(tap("off"), 0, 2);
            service.onStartCommand(tap("reconnect"), 0, 3);
            service.complete();
            assertEquals(1, service.reconnects);
            assertTrue(service.keys.isEmpty());
            assertEquals(0, service.searches);
            assertEquals("Needs pairing", RemotePress.feedback(room).message());
            assertNull(shadowOf(app).getNextStartedActivity());
        } finally {
            controller.destroy();
        }
    }

    @Test public void vendorQueueDoesNotSendAcrossAnAwayAndBackRoomSwitch() throws Exception {
        selectVendor("fire");
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            service.onStartCommand(tap("down"), 0, 1);
            service.onStartCommand(tap("ok"), 0, 2);
            service.onStartCommand(tap("reconnect"), 0, 3);
            assertTrue(service.searching.await(5, TimeUnit.SECONDS));
            next();
            selectVendor("fire");
            service.complete();
            assertTrue(service.keys.isEmpty());
            assertEquals(0, service.reconnects);
            assertEquals("Tap Reconnect", RemotePress.vendorMessage(Room.current(app), null));
        } finally {
            controller.destroy();
        }
    }

    @Test public void vendorKeysStayOrderedAndUncertainResultsAreNotRetried() throws Exception {
        Room room = selectVendor("lg");
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            service.fail = true;
            service.onStartCommand(tap("right"), 0, 1);
            service.onStartCommand(tap("ok"), 0, 2);
            service.complete();
            assertEquals(List.of("right", "ok"), service.keys);
            assertEquals(0, service.reconnects);
            assertEquals("Check TV and Wi-Fi", RemotePress.feedback(room).message());
            assertTrue(shadowOf(service).isForegroundStopped());
        } finally {
            controller.destroy();
        }
    }

    @Test public void closedAppPressIsForegroundSerialAndStopsAfterLatestStart() throws Exception {
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(tap(RAISE), 0, 1));
            assertNotNull(shadowOf(service).getLastForegroundNotification());
            service.onStartCommand(tap(RAISE), 0, 2);
            service.onStartCommand(tap(LOWER), 0, 3);
            service.onStartCommand(tap(PLAY), Service.START_FLAG_REDELIVERY, 4);
            assertFalse(shadowOf(service).isStoppedBySelf());
            service.complete();
            assertEquals(List.of(RAISE, RAISE, LOWER), service.sent);
            assertEquals(1, service.searches);
            assertEquals(4, shadowOf(service).getStopSelfResultId());
            assertTrue(shadowOf(service).isForegroundStopped());
        } finally {
            controller.destroy();
        }
    }

    @Test public void switchingDuringDiscoveryDropsInFlightAndQueuedCommands() throws Exception {
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            service.onStartCommand(tap(PLAY), 0, 1);
            service.onStartCommand(tap(STOP), 0, 2);
            assertTrue(service.searching.await(5, TimeUnit.SECONDS));
            next();
            service.complete();
            assertTrue(service.sent.isEmpty());
            assertEquals("Open app", RemotePress.feedback(Room.current(app)).message());
        } finally {
            controller.destroy();
        }
    }

    @Test public void expiredTapsNeverRunAfterDelayedDiscovery() throws Exception {
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            service.onStartCommand(tap(PLAY), 0, 1);
            service.onStartCommand(tap(RAISE), 0, 2);
            assertTrue(service.searching.await(5, TimeUnit.SECONDS));
            shadowOf(Looper.getMainLooper()).idleFor(26, TimeUnit.SECONDS);
            service.complete();
            assertTrue(service.sent.isEmpty());
            assertEquals(1, service.searches);
            assertEquals("Tap expired", RemotePress.feedback(Room.current(app)).message());
        } finally {
            controller.destroy();
        }
    }

    @Test public void uncertainResultIsNotRetried() throws Exception {
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            service.fail = true;
            service.onStartCommand(tap(RAISE), 0, 1);
            service.complete();
            assertEquals(List.of(RAISE), service.sent);
            assertEquals("Check TV and Wi-Fi", RemotePress.feedback(Room.current(app)).message());
        } finally {
            controller.destroy();
        }
    }

    @Test public void missingPlaybackHidesOnlyThatRowAndSendsNothing() throws Exception {
        var controller = Robolectric.buildService(SimulatedPress.class).create();
        SimulatedPress service = controller.get();
        try {
            service.playback = false;
            service.onStartCommand(tap(PAUSE), 0, 1);
            service.complete();
            assertTrue(service.sent.isEmpty());
            View root = inflate();
            assertEquals(View.GONE, root.findViewById(R.id.remote_playback).getVisibility());
            assertEquals(View.VISIBLE, root.findViewById(R.id.remote_volume).getVisibility());
        } finally {
            controller.destroy();
        }
    }
}
