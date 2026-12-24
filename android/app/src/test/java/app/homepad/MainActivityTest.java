package app.homepad;

import android.app.AlertDialog;
import android.app.Application;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w320dp-h640dp-mdpi")
public class MainActivityTest {
    private static final String TV = "samsung:demo";
    private static final String OLD = "uuid:renderer";
    private static final TvHub.Status ON = new TvHub.Status("on", "Cinema · Playing", "Sunrise", true);
    private final Application app = RuntimeEnvironment.getApplication();
    private final SharedPreferences rooms = app.getSharedPreferences("rooms", 0);
    private ActivityController<SimulatedActivity> controller;
    private SimulatedActivity activity;

    public static final class SimulatedActivity extends MainActivity {
        final List<String> actions = new CopyOnWriteArrayList<>();
        final List<Boolean> checks = new CopyOnWriteArrayList<>();
        volatile int approvals;
        volatile boolean refuse;
        volatile CountDownLatch hold;

        @Override Scan scan() {
            return new Scan(null, List.of(new TvHub.Device(TV, "samsung", "Demo display", "192.0.2.45", false)));
        }

        @Override TvHub.Status approve(TvHub.Device device, String id, String label) throws IOException {
            approvals++;
            if (refuse) throw new IOException("Request declined on TV.");
            return ON;
        }

        @Override TvHub.Status readStatus(String id, boolean reconnect) throws IOException {
            checks.add(reconnect);
            CountDownLatch gate = hold;
            if (gate != null) {
                try {
                    if (!gate.await(5, TimeUnit.SECONDS)) throw new IOException("Simulated timeout");
                } catch (InterruptedException cancelled) {
                    throw new IOException(cancelled);
                }
            }
            return ON;
        }

        @Override TvHub.Status press(String id, String action, BooleanSupplier current) {
            if (current.getAsBoolean()) actions.add(action);
            return ON;
        }
    }

    @Before public void offline() {
        app.getSharedPreferences("updates", 0).edit().putBoolean("asked", true)
                .putLong("checked", System.currentTimeMillis()).apply();
    }

    private void start(Intent intent) {
        controller = Robolectric.buildActivity(SimulatedActivity.class, intent).setup();
        activity = controller.get();
    }

    @After public void close() {
        if (controller != null) controller.pause().stop().destroy();
    }

    private static void await(BooleanSupplier ready) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            shadowOf(Looper.getMainLooper()).idle();
            if (ready.getAsBoolean()) return;
            Thread.yield();
        } while (System.nanoTime() < deadline);
        fail("Activity did not finish the simulated operation");
    }

    private static <T extends View> T find(View root, Class<T> type, String label) {
        if (type.isInstance(root) && (label == null || root instanceof TextView text
                && label.contentEquals(text.getText()))) return type.cast(root);
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T match = find(group.getChildAt(i), type, label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private Button button(String label) {
        return find(activity.findViewById(android.R.id.content), Button.class, label);
    }

    private static AlertDialog dialog() {
        return ShadowAlertDialog.getLatestAlertDialog();
    }

    private static void choose(int index) {
        dialog().getListView().performItemClick(null, index, index);
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void firstStartRefusalRetryAndForgetNeverSaveAnUnapprovedRoom() {
        start(new Intent());
        assertNotNull(button("Open books"));
        assertNotNull(button("Choose apps"));
        assertNotNull(button("Fire TV setup guide"));
        button("Find my TV").performClick();
        await(() -> dialog() != null && dialog().isShowing());
        choose(0);
        assertEquals(0, activity.approvals);
        EditText input = find(dialog().getWindow().getDecorView(), EditText.class, null);
        input.setText("Atrium");
        activity.refuse = true;
        AlertDialog editor = dialog();
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        await(() -> dialog() != null && dialog() != editor && dialog().isShowing());
        assertTrue(rooms.getAll().isEmpty());
        activity.refuse = false;
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        await(() -> button("OK") != null);
        assertEquals(2, activity.approvals);
        assertEquals("Atrium", rooms.getString(TV, ""));
        assertEquals(TV, rooms.getString("selected", ""));
        button("Forget TV").performClick();
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        await(() -> button("Find my TV") != null);
        assertFalse(rooms.contains(TV));
        assertNull(RemoteWidget.Room.current(app));
    }

    @Test @Config(qualifiers = "w800dp-h1024dp-mdpi")
    public void slowReconnectDoesNotBlockOrderedKeysOrRebuildThePad() {
        rooms.edit().putString(OLD, "Solarium").putString(TV, "Atrium").putString("selected", OLD).apply();
        start(new Intent());
        assertNotNull(button("Reconnect on Wi-Fi"));
        button("Atrium").performClick();
        await(() -> button("Power…").isEnabled());
        assertTrue(activity.checks.contains(false));
        activity.hold = new CountDownLatch(1);
        button("Reconnect").performClick();
        await(() -> activity.checks.contains(true));
        Button ok = button("OK");
        button("↑").performClick();
        ok.performClick();
        ok.performClick();
        await(() -> activity.actions.size() == 3);
        assertEquals(List.of("up", "ok", "ok"), activity.actions);
        assertSame(ok, button("OK"));
        activity.hold.countDown();
        await(() -> button("Reconnect") != null);
        button("Solarium").performClick();
        assertEquals(OLD, rooms.getString("selected", ""));
        assertNull(button("OK"));
        assertEquals(0, activity.approvals);
    }

    @Test public void widgetPowerAndPairRequireExplicitConfirmationAndCurrentGeneration() {
        rooms.edit().putString(TV, "Atrium").putString("selected", TV).apply();
        RemoteWidget.Room room = RemoteWidget.Room.current(app);
        Intent power = shadowOf(room.dialog(app, RemoteWidget.POWER)).getSavedIntent();
        Intent pair = shadowOf(room.dialog(app, RemoteWidget.PAIR)).getSavedIntent();
        start(new Intent(power).setClass(app, SimulatedActivity.class));
        assertTrue(dialog().isShowing());
        assertTrue(activity.actions.isEmpty());
        choose(2);
        await(() -> activity.actions.size() == 1);
        assertEquals(List.of("alreadyOn"), activity.actions);
        activity.onNewIntent(pair);
        AlertDialog confirm = dialog();
        assertTrue(confirm.isShowing());
        assertEquals(0, activity.approvals);
        RemoteWidget.refresh(app);
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        activity.onNewIntent(power);
        assertFalse(confirm.isShowing());
        assertTrue(dialog() == null || !dialog().isShowing());
        assertEquals(0, activity.approvals);
    }
}
