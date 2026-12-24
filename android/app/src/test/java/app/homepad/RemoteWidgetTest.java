package app.homepad;

import android.app.Application;
import android.app.PendingIntent;
import android.app.Service;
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
        int searches;
        boolean fail;
        boolean playback = true;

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
