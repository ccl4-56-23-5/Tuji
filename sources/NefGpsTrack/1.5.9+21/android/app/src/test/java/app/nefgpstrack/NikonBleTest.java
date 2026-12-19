package app.nefgpstrack;

import static android.bluetooth.BluetoothGattCharacteristic.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.os.Looper;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {26, 34})
@LooperMode(LooperMode.Mode.PAUSED)
public class NikonBleTest {
    private static final String NAME = "Z fc_1234567";
    private static final Instant LEAP = Instant.parse("2024-02-29T23:59:59Z");
    private static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    private Application app;
    private BluetoothDevice selected;
    private NikonBle session;
    private BluetoothGatt gatt;
    private BluetoothGattCallback callback;
    private final List<String> failures = new ArrayList<>();
    private int readyCount;

    @Before public void prepare() {
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(BleDiscovery.permissions());
        BluetoothAdapter adapter = app.getSystemService(BluetoothManager.class).getAdapter();
        shadowOf(adapter).setEnabled(true);
        selected = adapter.getRemoteDevice("02:00:00:11:33:04");
    }

    @After public void close() { if (session != null) session.close(); }

    @Test public void clockUsesUtcDateAcrossLocalMidnightWithSeparateZoneFields() {
        assertArrayEquals(new byte[]{(byte) 0xe8, 7, 2, 29, 23, 59, 59, 0, 8, 0},
                BleClock.encode(LEAP, CHINA));
        assertArrayEquals(new byte[]{(byte) 0xe8, 7, 2, 29, 23, 59, 59, 0, 5, 45},
                BleClock.encode(LEAP, ZoneId.of("Asia/Kathmandu")));
        assertArrayEquals(new byte[]{(byte) 0xe8, 7, 2, 29, 23, 59, 59, 0, -3, 30},
                BleClock.encode(LEAP, ZoneId.of("America/St_Johns")));
    }

    @Test public void clockRequiresMatchingDaylightSavingAndLocalOffset() {
        ZoneId ny = ZoneId.of("America/New_York");
        Instant summer = Instant.parse("2024-07-04T15:10:20Z");
        byte[] clock = BleClock.encode(summer, ny);
        assertEquals(60, clock[7]);
        assertEquals(-4, clock[8]);
        assertTrue(BleClock.trusted(clock, summer, ny));
        assertFalse(BleClock.trusted(clock, summer, ZoneId.of("-04:00")));
        assertFalse(BleClock.trusted(clock, summer, CHINA));
        assertFalse(BleClock.trusted(BleClock.encode(LEAP, ZoneId.of("+05:45")), LEAP, ZoneId.of("+05:30")));
    }

    @Test public void clockReadbackRejectsMalformedDatesAndExcessiveSkew() {
        byte[] data = BleClock.encode(LEAP, CHINA);
        assertTrue(BleClock.trusted(data, LEAP.plusMillis(2000), CHINA));
        assertTrue(BleClock.trusted(data, LEAP.minusMillis(2000), CHINA));
        assertFalse(BleClock.trusted(data, LEAP.plusMillis(2001), CHINA));
        assertFalse(BleClock.trusted(data, LEAP.minusMillis(2001), CHINA));
        assertFalse(BleClock.trusted(null, LEAP, CHINA));
        assertFalse(BleClock.trusted(new byte[9], LEAP, CHINA));
        assertFalse(BleClock.trusted(new byte[11], LEAP, CHINA));
        data[3] = 30;
        assertFalse(BleClock.trusted(data, LEAP, CHINA));
        data[3] = 29;
        data[6] = 60;
        assertFalse(BleClock.trusted(data, LEAP, CHINA));
    }

    @Test public void reportedModelTakesPrecedenceAndFallbackIsZfcOnly() {
        assertTrue(NikonBle.matches(NAME, null));
        assertTrue(NikonBle.matches(" NIKON Z_fc ", "  "));
        assertTrue(NikonBle.matches(null, "NIKON Z fc"));
        assertFalse(NikonBle.matches(NAME, "NIKON Z f"));
        assertFalse(NikonBle.matches(NAME, "Z 50II"));
        assertFalse(NikonBle.matches("NIKON Z fc copy", null));
        assertFalse(NikonBle.matches(null, null));
    }

    @Test public void readWriteAndNotificationPropertiesAreIndependent() {
        BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(
                UUID.randomUUID(), PROPERTY_READ | PROPERTY_WRITE_NO_RESPONSE | PROPERTY_NOTIFY, 0);
        assertTrue(NikonBle.supports(c, PROPERTY_READ));
        assertTrue(NikonBle.supports(c, PROPERTY_NOTIFY));
        assertFalse(NikonBle.supports(c, PROPERTY_WRITE));
        assertFalse(NikonBle.supports(c, PROPERTY_INDICATE));
        assertFalse(NikonBle.supports(null, PROPERTY_READ));
    }

    private void start() {
        session = new NikonBle(app, selected, NAME, new NikonBle.Listener() {
            @Override public void progress(String message) {}
            @Override public void ready(boolean writable, int battery, String message) { readyCount++; }
            @Override public void failed(String message) { failures.add(message); }
        });
        session.start();
    }

    private void open() {
        start();
        List<BluetoothGatt> links = shadowOf(selected).getBluetoothGatts();
        gatt = links.get(links.size() - 1);
        callback = shadowOf(gatt).getGattCallback();
    }

    private void assertClosedOnce(String reason) {
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.SECONDS);
        assertEquals(failures.toString(), 1, failures.size());
        assertTrue(failures.toString(), failures.get(0).contains(reason));
        assertTrue(shadowOf(gatt).isClosed());
        assertEquals(0, readyCount);
    }

    @Test public void missingPermissionFailsBeforeGattOpen() {
        shadowOf(app).denyPermissions(BleDiscovery.permissions());
        start();
        assertTrue(shadowOf(selected).getBluetoothGatts().isEmpty());
        assertEquals(1, failures.size());
        assertEquals(BleDiscovery.denied(), failures.get(0));
    }

    @Test public void transportErrorClosesOnceAndDiscardsLaterConnection() {
        open();
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_FAILURE, BluetoothProfile.STATE_CONNECTED);
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED);
        assertClosedOnce("断开");
    }

    @Test public void insufficientMtuStopsBeforeServiceDiscovery() {
        open();
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED);
        callback.onMtuChanged(gatt, 23, BluetoothGatt.GATT_SUCCESS);
        assertClosedOnce("传输长度不足");
    }

    @Test public void unrelatedServicesNeverEnableClock() {
        open();
        shadowOf(gatt).addDiscoverableService(new BluetoothGattService(
                UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"), BluetoothGattService.SERVICE_TYPE_PRIMARY));
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED);
        assertClosedOnce("不支持");
    }

    @Test public void bondedPeerStillRequiresNikonServicesAndIsReleasedOnFailure() {
        shadowOf(selected).setBondState(BluetoothDevice.BOND_BONDED);
        open();
        assertEquals(selected, session.peer());
        shadowOf(gatt).addDiscoverableService(new BluetoothGattService(
                UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"), BluetoothGattService.SERVICE_TYPE_PRIMARY));
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED);
        assertClosedOnce("不支持");
        assertNull(session.peer());
        assertEquals(BluetoothDevice.BOND_BONDED, selected.getBondState());
    }

    @Test public void openWithoutResponseTimesOut() {
        open();
        session.sync();
        assertClosedOnce("未响应");
    }

    @Test public void manualCloseCancelsQueuedDisconnectAndTimeout() {
        open();
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED);
        session.close();
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.SECONDS);
        assertTrue(shadowOf(gatt).isClosed());
        assertTrue(failures.isEmpty());
        assertEquals(0, readyCount);
    }
}
