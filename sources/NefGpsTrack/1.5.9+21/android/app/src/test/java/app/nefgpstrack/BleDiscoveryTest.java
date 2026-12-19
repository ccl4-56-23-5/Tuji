package app.nefgpstrack;

import android.Manifest;
import android.app.Application;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.os.Build;
import android.os.Looper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowBluetoothDevice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {26, 34})
@LooperMode(LooperMode.Mode.PAUSED)
public class BleDiscoveryTest {
    private static final class FakeRadio implements BleDiscovery.Radio {
        String problem = "";
        ScanCallback current;
        boolean reject;
        int starts, stops;
        @Override public String unavailable() { return problem; }
        @Override public void start(ScanCallback callback) {
            starts++;
            current = callback;
            if (reject) throw new SecurityException();
        }
        @Override public void stop(ScanCallback callback) {
            assertSame(current, callback);
            stops++;
            current = null;
        }
    }

    private static final class Results implements BleDiscovery.Listener {
        final List<String> names = new ArrayList<>(), endings = new ArrayList<>();
        @Override public void found(BluetoothDevice device, String name, int rssi) {
            assertNotNull(device);
            assertEquals(-55, rssi);
            names.add(name);
        }
        @Override public void finished(String error) { endings.add(error); }
    }

    private final FakeRadio radio = new FakeRadio();
    private final Results results = new Results();
    private BleDiscovery scanner;
    private Application app;

    @Before public void prepare() {
        app = RuntimeEnvironment.getApplication();
        scanner = new BleDiscovery(radio, Runnable::run);
    }

    @After public void release() { scanner.stop(); }

    private static void advance(long ms) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS);
    }

    @Test public void runtimeGrantIsIndependentOfGpsOnAndroid12AndLater() {
        String location = Manifest.permission.ACCESS_FINE_LOCATION;
        String scan = Manifest.permission.BLUETOOTH_SCAN, connect = Manifest.permission.BLUETOOTH_CONNECT;
        if (Build.VERSION.SDK_INT >= 31) {
            assertArrayEquals(new String[]{scan, connect}, BleDiscovery.permissions());
            shadowOf(app).denyPermissions(location, scan, connect);
            assertFalse(BleDiscovery.authorized(app));
            shadowOf(app).grantPermissions(scan);
            assertFalse(BleDiscovery.authorized(app));
            shadowOf(app).grantPermissions(connect);
            assertTrue(BleDiscovery.authorized(app));
            assertTrue(BleDiscovery.denied().contains("附近"));
        } else {
            assertArrayEquals(new String[]{location}, BleDiscovery.permissions());
            shadowOf(app).denyPermissions(location);
            assertFalse(BleDiscovery.authorized(app));
            shadowOf(app).grantPermissions(location);
            assertTrue(BleDiscovery.authorized(app));
            assertTrue(BleDiscovery.denied().contains("精确定位"));
        }
    }

    @Test public void exactModelOrNikonServiceOnly() {
        for (String name : new String[]{"Z fc", "Zfc_1234567", "NIKON Z fc 00123", "zFC-1234"}) {
            assertEquals(name, BleDiscovery.cameraName(" " + name + " ", false));
        }
        for (String name : new String[]{null, "", "Z f", "Z50", "Watch Zfc", "Z fc II", "Z fc Headset"}) {
            assertNull(BleDiscovery.cameraName(name, false));
        }
        assertTrue(BleDiscovery.cameraName(null, true).contains("待确认"));
        assertEquals("Nikon camera", BleDiscovery.cameraName("Nikon camera", true));
    }

    @SuppressWarnings("deprecation")
    private static ScanResult result(String name) {
        BluetoothDevice device = ShadowBluetoothDevice.newInstance("02:00:00:00:00:01");
        shadowOf(device).setName(name);
        return new ScanResult(device, null, -55, 1L);
    }

    @Test public void batchAndSingleExcludeUnrelatedDevicesAndIgnoreLateCallbacks() {
        shadowOf(app).grantPermissions(BleDiscovery.permissions());
        scanner.start(results);
        ScanCallback callback = radio.current;
        callback.onScanResult(1, result("Keyboard"));
        callback.onBatchScanResults(Arrays.asList(result("NIKON Z fc_1234567"), result("Watch")));
        assertEquals(Arrays.asList("NIKON Z fc_1234567"), results.names);
        scanner.stop();
        callback.onScanResult(1, result("Z fc"));
        callback.onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR);
        advance(12_000);
        assertEquals(1, results.names.size());
        assertTrue(results.endings.isEmpty());
        assertEquals(1, radio.stops);
    }

    @Test public void stopsAtTwelveSecondsAndReleasesOnce() {
        scanner.start(results);
        advance(11_999);
        assertTrue(results.endings.isEmpty());
        assertNotNull(radio.current);
        advance(1);
        assertEquals(Arrays.asList(""), results.endings);
        assertNull(radio.current);
        scanner.stop();
        advance(12_000);
        assertEquals(1, radio.stops);
    }

    @Test public void switchedOffOrRevokedDoesNotBlockRetry() {
        radio.problem = "系统蓝牙已关闭";
        scanner.start(results);
        assertEquals(0, radio.starts);
        assertEquals("系统蓝牙已关闭", results.endings.get(0));
        radio.problem = "";
        radio.reject = true;
        scanner.start(results);
        assertEquals(BleDiscovery.denied(), results.endings.get(1));
        radio.reject = false;
        scanner.start(results);
        assertNotNull(radio.current);
        radio.problem = "系统蓝牙已关闭";
        advance(1000);
        assertNull(radio.current);
        assertEquals("系统蓝牙已关闭", results.endings.get(2));
        assertEquals(2, radio.stops);
    }

    @Test public void replacementRegistrationCannotFinishTheNewScan() {
        scanner.start(results);
        ScanCallback old = radio.current;
        advance(4000);
        scanner.start(results);
        old.onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR);
        advance(8000);
        assertTrue(results.endings.isEmpty());
        assertEquals(1, radio.stops);
        radio.current.onScanFailed(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED);
        assertEquals(2, radio.stops);
        assertTrue(results.endings.get(0).contains("不支持"));
        advance(12_000);
        assertEquals(1, results.endings.size());
    }
}
