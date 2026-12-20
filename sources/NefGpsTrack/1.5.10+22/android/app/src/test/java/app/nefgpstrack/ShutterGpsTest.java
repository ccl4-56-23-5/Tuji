package app.nefgpstrack;

import static android.location.LocationManager.GPS_PROVIDER;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.location.LocationCompat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLocationManager;

/** Exercise the actual listener, timer and SQLite writes using a controllable looper. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@LooperMode(LooperMode.Mode.PAUSED)
public class ShutterGpsTest {
    private Application app;
    private TrackDb db;
    private long route;
    private ShadowLocationManager gps;
    private ShutterGps captures;
    private final List<Long> saves = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();

    private static void advance(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS);
    }

    @Before public void start() {
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION);
        gps = shadowOf(app.getSystemService(LocationManager.class));
        gps.setProviderEnabled(GPS_PROVIDER, true);
        app.deleteDatabase("track.db");
        db = new TrackDb(app);
        route = db.begin(false, true);
        captures = new ShutterGps(app, db, new Handler(Looper.getMainLooper()), new ShutterGps.Sink() {
            @Override public void saved(long time) { saves.add(time); }
            @Override public void trouble(String message) { errors.add(message); }
        });
        captures.set(route);
        advance(0);
        assertTrue("First fix requested immediately", listening());
        advance(50);
        deliver(fix(3));
        assertEquals(1, db.count());
        assertFalse(listening());
        advance(5000);
    }

    private boolean listening() {
        return gps.getLocationUpdateListeners(GPS_PROVIDER).contains(captures);
    }

    private static Location fix(float accuracy) {
        Location fix = new Location(GPS_PROVIDER);
        fix.setTime(System.currentTimeMillis());
        fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        fix.setLatitude(31.001);
        fix.setLongitude(121.002);
        fix.setAccuracy(accuracy);
        return fix;
    }

    private void deliver(Location fix) {
        gps.simulateLocation(fix);
        advance(0);
    }

    private long prepare() {
        long received = System.currentTimeMillis();
        captures.prepare(route, received);
        advance(0);
        assertTrue("ObjectAdded must start GPS before metadata", listening());
        return received;
    }

    private void verify(String name, long received) {
        long row = ShutterMarks.live(db.getWritableDatabase(), route, received, name, "event", received);
        assertTrue(row > 0);
        captures.verified(route, row, received);
        advance(0);
    }

    private JSONObject shot(int i) throws Exception {
        return db.payload(route).getJSONArray("shots").getJSONObject(i);
    }

    @Test public void bluetoothHintIsOnlyASampleAndDoesNotResetFallback() throws Exception {
        captures.extra(route,System.currentTimeMillis());
        advance(120);assertTrue(listening());deliver(fix(4));
        assertFalse(listening());assertEquals(2,db.count());
        assertFalse(db.payload(route).has("shots"));
        advance(25000);assertTrue(listening());
    }
    @Test public void bluetoothBurstVerifiesObjectsAndStoresOneFreshFix() throws Exception {
        long at=System.currentTimeMillis();
        captures.extra(route,at);advance(0);
        // Advancing Robolectric's looper does not advance the JVM wall clock.
        // A camera timestamp before this route must still be rejected.
        assertTrue(ShutterMarks.bluetooth(db.getWritableDatabase(),route,db.activeStarted()-1,"PRE.JPG",at)<0);
        long a=ShutterMarks.bluetooth(db.getWritableDatabase(),route,at,"DSC_001.NEF",at);
        assertTrue(a>0);
        assertTrue(ShutterMarks.bluetooth(db.getWritableDatabase(),route,at,"DSC_001.JPG",at)<0);
        assertTrue(ShutterMarks.bluetooth(db.getWritableDatabase(),route,at-5001,"OLD.JPG",at)<0);
        long b=ShutterMarks.bluetooth(db.getWritableDatabase(),route,at,"DSC_002.JPG",at);
        assertTrue(b>0);
        captures.verified(route,a,at);captures.verified(route,b,at);
        advance(140);
        Location l=fix(4);l.setAltitude(320);deliver(l);
        assertEquals(2,db.count());assertEquals(2,db.payload(route).getJSONArray("shots").length());
        assertEquals("ble",shot(0).getString("source"));
        assertEquals("ok",shot(0).getString("fixStatus"));
        assertEquals("shared",shot(1).getString("fixStatus"));
        assertEquals(at,shot(0).getLong("receivedMs"));
        assertEquals(l.getTime(),shot(1).getJSONObject("fix").getLong("t"));
        advance(26000);assertFalse(listening());advance(4100);assertTrue(listening());
    }

    @Test public void shutterMeasuresFreshGpsAndResetsThirtySecondFallback() throws Exception {
        long received = prepare();
        verify("DSC_0001.JPG", received);
        assertEquals("pending", shot(0).getString("fixStatus"));
        Location stale = fix(2);
        stale.setTime(received - 1);
        deliver(stale);
        assertEquals(1, db.count());
        assertTrue(listening());
        advance(300);
        Location actual = fix(4);
        LocationCompat.setMslAltitudeMeters(actual, 52.5);
        LocationCompat.setMslAltitudeAccuracyMeters(actual, 2.5f);
        deliver(actual);
        assertFalse(listening());
        JSONObject mark = shot(0);
        assertEquals(received, mark.getLong("receivedMs"));
        assertEquals("ok", mark.getString("fixStatus"));
        assertEquals("fix", mark.getString("position"));
        JSONObject sample = mark.getJSONObject("fix");
        assertEquals(actual.getTime(), sample.getLong("t"));
        assertEquals(actual.getLatitude(), sample.getDouble("lat"), 0);
        assertEquals(actual.getLongitude(), sample.getDouble("lon"), 0);
        assertEquals(52.5, sample.getDouble("alt"), 0);
        assertEquals(2.5, sample.getDouble("altAccuracy"), 0);
        assertEquals(4, sample.getDouble("hacc"), 0);
        assertEquals(2, db.count());
        // The old 30 s deadline is past. The replacement is measured from the event.
        advance(29500);
        assertFalse(listening());
        advance(200);
        assertTrue(listening());
        deliver(fix(5));
        assertEquals(3, db.count());
        assertEquals(1, db.list().getJSONObject(0).getInt("shotCount"));
        assertTrue(errors.toString(), errors.isEmpty());
    }

    @Test public void prewarmedFixServesBurstWithoutDuplicatingTrackPoints() throws Exception {
        long received = prepare();
        advance(100);
        Location actual = fix(5);
        deliver(actual);
        assertEquals(1, db.count());
        assertEquals(0, db.list().getJSONObject(0).getInt("shotCount"));
        advance(100);
        verify("DSC_0001.NEF", received);
        verify("DSC_0002.NEF", received);
        assertEquals("ok", shot(0).getString("fixStatus"));
        assertEquals("shared", shot(1).getString("fixStatus"));
        assertEquals(actual.getTime(), shot(1).getJSONObject("fix").getLong("t"));
        assertTrue(shot(1).getJSONObject("fix").isNull("alt"));
        assertEquals(2, db.count());
        assertFalse(listening());
    }

    @Test public void timeoutKeepsShotWithoutInventingCoordinates() throws Exception {
        verify("DSC_0001.JPG", prepare());
        advance(19500);
        assertEquals("pending", shot(0).getString("fixStatus"));
        advance(500);
        JSONObject mark = shot(0);
        assertEquals("timeout", mark.getString("fixStatus"));
        assertEquals("unknown", mark.getString("position"));
        assertFalse(mark.has("fix") || mark.has("lat") || mark.has("lon"));
        assertFalse(errors.isEmpty());
        assertFalse(listening());
        assertEquals(1, db.count());
    }

    @Test public void stopWaitsForLastShotThenReleasesGpsAndTimer() throws Exception {
        verify("DSC_0001.JPG", prepare());
        int[] finished = {0};
        captures.finishWhenReady(() -> finished[0]++);
        advance(300);
        assertEquals(0, finished[0]);
        deliver(fix(3));
        advance(300);
        assertEquals(1, finished[0]);
        assertEquals("ok", shot(0).getString("fixStatus"));
        assertEquals("Late fix only belongs to the shot", 1, db.count());
        assertFalse(listening());
        captures.prepare(route, System.currentTimeMillis());
        advance(30000);
        assertFalse(listening());
        assertEquals(1, finished[0]);
        assertEquals(2, saves.size());
    }

    @Test public void unconfirmedEventDoesNotResetFallbackOrCreateShot() throws Exception {
        prepare();
        advance(20000);
        assertFalse(listening());
        advance(4950);
        assertTrue(listening());
        deliver(fix(6));
        assertEquals(2, db.count());
        assertEquals(0, db.list().getJSONObject(0).getInt("shotCount"));
    }

    @After public void release() {
        if (captures != null) captures.close();
        if (db != null) db.close();
        app.deleteDatabase("track.db");
    }
}
