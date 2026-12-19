package app.nefgpstrack;

import static android.bluetooth.BluetoothDevice.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.os.Looper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
public class BleReturnTest {
    private static final String NAME = "Z fc_1234567";
    private final List<BluetoothDevice> returned = new ArrayList<>();
    private Application app;
    private BluetoothManager manager;
    private BluetoothAdapter adapter;
    private BluetoothDevice camera, other;
    private BleReturn monitor;

    @Before public void prepare() {
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(BleDiscovery.permissions());
        manager = app.getSystemService(BluetoothManager.class);
        adapter = manager.getAdapter();
        shadowOf(adapter).setEnabled(true);
        camera = bonded("01");
        other = bonded("02");
        monitor = monitor();
    }

    @After public void close() { monitor.watch(false); }

    private BleReturn monitor() {
        return new BleReturn(app, (device, name) -> {
            assertSame(Looper.getMainLooper(), Looper.myLooper());
            assertEquals(NAME, name);
            returned.add(device);
        });
    }

    private BluetoothDevice bonded(String suffix) {
        BluetoothDevice d = adapter.getRemoteDevice("02:00:00:11:44:" + suffix);
        shadowOf(d).setName(NAME);
        shadowOf(d).setBondState(BOND_BONDED);
        return d;
    }

    private void send(String action, BluetoothDevice device) {
        app.sendBroadcast(new Intent(action).putExtra(EXTRA_DEVICE, device));
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void lastCameraWinsEvenIfTwoNamesAreIdentical() {
        monitor.remember(other, NAME);
        monitor.remember(camera, NAME);
        monitor = monitor();
        monitor.watch(true);
        send(ACTION_ACL_CONNECTED, other);
        assertTrue(returned.isEmpty());
        send(ACTION_ACL_CONNECTED, camera);
        assertEquals(Arrays.asList(camera), returned);
        assertFalse(adapter.isDiscovering());
        assertTrue(shadowOf(other).getBluetoothGatts().isEmpty());
    }

    @Test public void initialGattCheckIsCancellableAndDoesNotRetryOnFailure() {
        monitor.remember(camera, NAME);
        shadowOf(manager).addDevice(BluetoothProfile.GATT, BluetoothProfile.STATE_CONNECTED, camera);
        monitor.watch(true);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(returned.isEmpty());
        monitor.watch(false);
        monitor = monitor();
        monitor.watch(true);
        monitor.watch(false);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(returned.isEmpty());
        monitor.watch(true);
        monitor.watch(true);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(Arrays.asList(camera), returned);
        monitor.watch(false);
        monitor.watch(true);
        shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.SECONDS);
        assertEquals(Arrays.asList(camera), returned);
    }

    @Test public void duplicateEventsAndExplicitStop() {
        monitor.remember(camera, NAME);
        monitor.watch(true);
        send(ACTION_ACL_CONNECTED, camera);
        send(ACTION_ACL_CONNECTED, camera);
        send(ACTION_ACL_DISCONNECTED, other);
        send(ACTION_ACL_CONNECTED, camera);
        assertEquals(1, returned.size());
        send(ACTION_ACL_DISCONNECTED, camera);
        send(ACTION_ACL_CONNECTED, camera);
        assertEquals(2, returned.size());
        monitor.watch(false);
        send(ACTION_ACL_DISCONNECTED, camera);
        send(ACTION_ACL_CONNECTED, camera);
        assertEquals(2, returned.size());
    }

    @Test public void ignoresUnpairedInvalidAndPermissionDeniedAttempts() {
        shadowOf(camera).setBondState(BOND_NONE);
        monitor.remember(camera, NAME);
        shadowOf(camera).setBondState(BOND_BONDED);
        monitor.remember(camera, "Z f_1234567");
        shadowOf(app).denyPermissions(BleDiscovery.permissions());
        monitor.remember(camera, NAME);
        monitor.watch(true);
        shadowOf(app).grantPermissions(BleDiscovery.permissions());
        monitor.watch(true);
        send(ACTION_ACL_CONNECTED, camera);
        assertTrue(returned.isEmpty());
        monitor.remember(camera, NAME);
        shadowOf(app).denyPermissions(BleDiscovery.permissions());
        send(ACTION_ACL_CONNECTED, camera);
        assertTrue(returned.isEmpty());
    }

    @Test public void unpairForgetsIdentityAndRequiresNewSuccessfulSelection() {
        monitor.remember(camera, NAME);
        monitor.watch(true);
        shadowOf(camera).setBondState(BOND_NONE);
        send(ACTION_BOND_STATE_CHANGED, camera);
        shadowOf(camera).setBondState(BOND_BONDED);
        send(ACTION_ACL_CONNECTED, camera);
        assertTrue(returned.isEmpty());
        monitor.remember(camera, NAME);
        send(ACTION_ACL_CONNECTED, camera);
        assertEquals(Arrays.asList(camera), returned);
    }

    @Test public void mismatchedNameAndDisabledAdapterCannotConnect() {
        monitor.remember(camera, NAME);
        monitor.watch(true);
        shadowOf(camera).setName("Z fc_9999999");
        send(ACTION_ACL_CONNECTED, camera);
        shadowOf(camera).setName(NAME);
        shadowOf(adapter).setEnabled(false);
        send(ACTION_ACL_CONNECTED, camera);
        assertTrue(returned.isEmpty());
    }
}
