package app.nefgpstrack;

import static android.Manifest.permission.ACCESS_BACKGROUND_LOCATION;
import static android.Manifest.permission.ACCESS_COARSE_LOCATION;
import static android.Manifest.permission.ACCESS_FINE_LOCATION;
import static android.Manifest.permission.POST_NOTIFICATIONS;
import static android.location.LocationManager.GPS_PROVIDER;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLocationManager;
import org.robolectric.util.ReflectionHelpers;

/** Recreate the persistent state left by a reboot, with no resident service. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@LooperMode(LooperMode.Mode.PAUSED)
public class ResumeRecordingTest {
    private Application app;
    private TrackDb db;
    private SharedPreferences prefs;
    private long route, started;
    private ServiceController<TrackService> service;
    private ActivityController<MainActivity> activity;

    @Before public void interruptedRoute() {
        // Each Robolectric test owns a new Application and preference store.
        ReflectionHelpers.setStaticField(CameraLink.class, "instance", null);
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION, POST_NOTIFICATIONS);
        shadowOf(app).denyPermissions(ACCESS_BACKGROUND_LOCATION);
        app.deleteDatabase("track.db");
        db = new TrackDb(app);
        route = db.begin();
        started = db.activeStarted();
        Location original = fix(started, 31.0);
        assertTrue(db.add(original, AltitudeResolver.resolve(app, original)));
        prefs = app.getSharedPreferences(TrackService.PREFS, Context.MODE_PRIVATE);
        prefs.edit().clear().putBoolean(TrackService.KEY_ACTIVE, true)
                .putInt(TrackService.KEY_MODE, 1).putLong("recordStarted", started).commit();
        shadowOf(Looper.getMainLooper()).idleFor(11, TimeUnit.SECONDS);
        assertFalse(TrackService.recovery(app).isEmpty());
        shadowOf(app).clearStartedServices();
    }

    private static Location fix(long time, double latitude) {
        Location fix = new Location(GPS_PROVIDER);
        fix.setTime(time);
        fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        fix.setLatitude(latitude);
        fix.setLongitude(121.0);
        fix.setAccuracy(3f);
        return fix;
    }

    private void boot() {
        new BootReceiver().onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
    }

    @Test public void foregroundOnlyWaitsForActivityThenContinuesSameRoute() throws Exception {
        boot();
        assertNull(shadowOf(app).getNextStartedService());
        assertNotNull(shadowOf(app.getSystemService(NotificationManager.class)).getNotification(1002));
        assertTrue(prefs.getBoolean(TrackService.KEY_ACTIVE, false));
        assertEquals(route, db.active());
        activity = Robolectric.buildActivity(MainActivity.class).setup();
        verifyResumeAndStop();
    }

    @Test public void backgroundPermissionAllowsBootResumeWithoutActivity() throws Exception {
        shadowOf(app).grantPermissions(ACCESS_BACKGROUND_LOCATION);
        boot();
        verifyResumeAndStop();
    }

    @Test public void missingFinePermissionLeavesRouteAvailableForRecovery() {
        shadowOf(app).denyPermissions(ACCESS_FINE_LOCATION);
        boot();
        activity = Robolectric.buildActivity(MainActivity.class).setup();
        assertNull(shadowOf(app).getNextStartedService());
        assertTrue(TrackService.recovery(app).contains("权限"));
        assertEquals(route, db.active());
        assertEquals(1, db.count());
    }

    private void verifyResumeAndStop() throws Exception {
        // Robolectric records startForegroundService. Dispatch the actual queued intent.
        Intent request = shadowOf(app).getNextStartedService();
        assertNotNull(request);
        assertEquals(new ComponentName(app, TrackService.class), request.getComponent());
        assertEquals(TrackService.ACTION_RESUME, request.getAction());
        service = Robolectric.buildService(TrackService.class).create();
        TrackService recorder = service.get();
        ShadowLocationManager gps = shadowOf(recorder.getSystemService(LocationManager.class));
        gps.setProviderEnabled(GPS_PROVIDER, true);
        assertEquals(Service.START_STICKY, recorder.onStartCommand(request, 0, 1));
        assertNotNull(shadowOf(recorder).getLastForegroundNotification());
        assertNull(shadowOf(app.getSystemService(NotificationManager.class)).getNotification(1002));
        assertFalse(TrackService.recovery(app).isEmpty());
        TrackService.resumeIfNeeded(app);
        assertNull("No duplicate start when running", shadowOf(app).getNextStartedService());
        assertFalse(gps.getLocationUpdateListeners(GPS_PROVIDER).isEmpty());

        Location next = fix(Math.max(started + 1, System.currentTimeMillis()), 31.0001);
        gps.simulateLocation(next);
        drainWorker(recorder);
        assertEquals(route, db.active());
        assertEquals(started, db.activeStarted());
        assertEquals(1, db.list().length());
        assertEquals(2, db.count());
        assertEquals(next.getTime(), db.lastTime());
        assertEquals("", TrackService.recovery(app));

        Intent stop = new Intent(app, TrackService.class).setAction(TrackService.ACTION_STOP);
        assertEquals(Service.START_NOT_STICKY, recorder.onStartCommand(stop, 0, 2));
        drainWorker(recorder);
        assertTrue(shadowOf(recorder).isStoppedBySelf());
        destroyService();
        assertTrue(gps.getLocationUpdateListeners(GPS_PROVIDER).isEmpty());
        assertFalse(prefs.getBoolean(TrackService.KEY_ACTIVE, true));
        assertEquals(0, db.active());
        JSONArray points = db.payload(route).getJSONArray("rawPoints");
        assertEquals(2, points.length());
        assertEquals(started, points.getJSONObject(0).getLong("t"));
        assertEquals(next.getLatitude(), points.getJSONObject(1).getDouble("lat"), 1e-8);
        boot();
        TrackService.resumeIfNeeded(app);
        assertNull("A stopped route must stay stopped", shadowOf(app).getNextStartedService());
    }

    private static void drainWorker(TrackService recorder) throws InterruptedException {
        // Only synchronize with the GPS worker. All fixes enter through LocationManager.
        Handler handler = ReflectionHelpers.getField(recorder, "locationHandler");
        CountDownLatch drained = new CountDownLatch(1);
        assertTrue(handler.post(drained::countDown));
        assertTrue("GPS worker did not drain", drained.await(10, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void destroyService() throws InterruptedException {
        if (service == null) return;
        HandlerThread thread = ReflectionHelpers.getField(service.get(), "locationThread");
        service.destroy();
        service = null;
        thread.join(5000);
        assertFalse("Recorder thread still running", thread.isAlive());
    }

    @After public void release() throws InterruptedException {
        ReflectionHelpers.setStaticField(CameraLink.class, "instance", null);
        if (activity != null) activity.pause().stop().destroy();
        destroyService();
        if (db != null) db.close();
        if (prefs != null) prefs.edit().clear().commit();
        app.deleteDatabase("track.db");
    }
}
