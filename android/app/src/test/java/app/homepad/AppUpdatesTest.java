package app.homepad;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.app.NotificationManager;
import android.app.job.JobScheduler;
import android.content.Intent;
import java.io.IOException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AppUpdatesTest {
    @Test public void rejectsMalformedOrRedirectingMetadata() throws Exception {
        assertEquals(42, AppUpdates.Release.parse("42 1.2.3\n").code());
        for (String invalid : new String[]{"", "3", "-1 0.1.0", "3 https://example.org", "4 1.2.3\n5 2.0.0",
                "9876543210 1.0.1", "3 1.0.0 https://example.org"}) {
            assertThrows(IOException.class, () -> AppUpdates.Release.parse(invalid));
        }
    }

    @Test public void dailyJobAndOptionalNotifications() {
        Application app = RuntimeEnvironment.getApplication();
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS);
        AppUpdates.start(activity);
        AppUpdates.start(activity);
        var jobs = app.getSystemService(JobScheduler.class).getAllPendingJobs();
        assertEquals(1, jobs.size());
        assertTrue(jobs.get(0).isPeriodic());
        assertTrue(jobs.get(0).isPersisted());
        assertNotNull(jobs.get(0).getRequiredNetwork());
        assertEquals(86_400_000L, jobs.get(0).getIntervalMillis());

        var current = new AppUpdates.Release(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME);
        var newer = new AppUpdates.Release(BuildConfig.VERSION_CODE + 1, "1.0.1");
        AppUpdates.received(app, current);
        assertNull(AppUpdates.available(app));
        AppUpdates.received(app, newer);
        assertEquals(newer, AppUpdates.available(app)); // visible in-app without permission
        assertEquals(0, shadowOf(notifications).size());
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        AppUpdates.notifyIfAllowed(app);
        assertEquals(1, shadowOf(notifications).size());
        var notification = shadowOf(notifications).getAllNotifications().get(0);
        Intent intent = shadowOf(notification.contentIntent).getSavedIntent();
        assertEquals(Intent.ACTION_VIEW, intent.getAction());
        assertEquals("https://tlonindustries.github.io/homepad/?v=" + newer.code() + "#availability", intent.getDataString());
        notifications.cancelAll();
        AppUpdates.received(app, newer);
        assertEquals(0, shadowOf(notifications).size()); // no reminders for a dismissed release
        AppUpdates.received(app, new AppUpdates.Release(newer.code() + 1, "1.0.2"));
        assertEquals(1, shadowOf(notifications).size());
        AppUpdates.received(app, current);
        assertNull(AppUpdates.available(app));
        assertEquals(0, shadowOf(notifications).size());
    }
}
