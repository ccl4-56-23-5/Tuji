package app.nefgpstrack;

import static android.bluetooth.BluetoothDevice.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.os.Looper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {26, 34})
public class ClassicBondTest {
    private static final String NAME = "Z fc_1234567";
    private final List<String> results = new ArrayList<>();
    private Application app;
    private BluetoothAdapter adapter;
    private ClassicBond bond;
    private BluetoothDevice le, camera;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(BleDiscovery.permissions());
        adapter = app.getSystemService(BluetoothManager.class).getAdapter();
        shadowOf(adapter).setEnabled(true);
        bond = new ClassicBond(app);
        le = device("01", NAME, DEVICE_TYPE_LE);
        camera = device("02", NAME, DEVICE_TYPE_CLASSIC);
    }

    @After public void tearDown() { bond.close(); }

    private BluetoothDevice device(String suffix, String name, int type) {
        BluetoothDevice d = adapter.getRemoteDevice("02:00:00:11:22:" + suffix);
        shadowOf(d).setName(name);
        shadowOf(d).setType(type);
        shadowOf(d).setBondState(BOND_NONE);
        shadowOf(d).setCreatedBond(true);
        return d;
    }

    private void cache(BluetoothDevice... devices) {
        for (BluetoothDevice d : devices) shadowOf(d).setBondState(BOND_BONDED);
        shadowOf(adapter).setBondedDevices(new HashSet<>(Arrays.asList(devices)));
    }

    private void send(Intent event) {
        app.sendBroadcast(event);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void discover(BluetoothDevice... devices) {
        bond.begin(le, NAME, results::add);
        assertTrue(adapter.isDiscovering());
        send(new Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED));
        for (BluetoothDevice d : devices) send(new Intent(ACTION_FOUND).putExtra(EXTRA_DEVICE, d));
        assertTrue(results.isEmpty());
        assertNull(bond.paired());
    }

    private void endDiscovery() {
        adapter.cancelDiscovery();
        send(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED));
    }

    private void notifyState(BluetoothDevice d, int state) {
        shadowOf(d).setBondState(state);
        send(new Intent(ACTION_BOND_STATE_CHANGED).putExtra(EXTRA_DEVICE, d).putExtra(EXTRA_BOND_STATE, state));
    }

    @Test public void reusesOnlyMatchingClassicBondWithoutDisturbingSystemScan() {
        cache(le, camera, device("03", "Z fc_7654321", DEVICE_TYPE_DUAL));
        adapter.startDiscovery();
        bond.begin(le, NAME, results::add);
        assertEquals(Arrays.asList(""), results);
        assertEquals(camera, bond.paired());
        bond.close();
        assertNull(bond.paired());
        assertTrue(adapter.isDiscovering());
        assertEquals(BOND_BONDED, camera.getBondState());
    }

    @Test public void doesNotTakeOverSomeoneElsesScan() {
        adapter.startDiscovery();
        bond.begin(le, NAME, results::add);
        assertTrue(results.get(0).contains("搜索"));
        assertTrue(adapter.isDiscovering());
        assertNull(bond.paired());
    }

    @Test public void requiresFullNameAcrossDifferentAddresses() {
        cache(device("03", "Z fc", DEVICE_TYPE_CLASSIC));
        bond.begin(device("04", "Z fc", DEVICE_TYPE_LE), "Z fc", results::add);
        assertTrue(results.get(0).contains("系统蓝牙设置"));
        assertFalse(adapter.isDiscovering());
        assertNull(bond.paired());
        bond.begin(le, "Z f_1234567", results::add);
        assertTrue(results.get(1).contains("无法识别"));
    }

    @Test public void modelOnlyMayReuseTheVerySameBondedDualDevice() {
        BluetoothDevice dual = device("03", "Z fc", DEVICE_TYPE_DUAL);
        cache(dual);
        bond.begin(dual, "Z fc", results::add);
        assertEquals(Arrays.asList(""), results);
        assertEquals(dual, bond.paired());
    }

    @Test public void duplicateCompleteNamesAreNeverPaired() {
        BluetoothDevice other = device("03", NAME, DEVICE_TYPE_DUAL);
        discover(camera, other);
        endDiscovery();
        assertTrue(results.get(0).contains("同名"));
        assertEquals(BOND_NONE, camera.getBondState());
        assertEquals(BOND_NONE, other.getBondState());
        assertNull(bond.paired());
        cache(camera, other);
        bond.begin(le, NAME, results::add);
        assertTrue(results.get(1).contains("同名"));
        assertNull(bond.paired());
    }

    @Test public void requiresSystemConfirmationForSelectedClassicAddress() {
        BluetoothDevice other = device("03", "Z fc_12345670", DEVICE_TYPE_CLASSIC);
        discover(le, other, camera, camera);
        assertEquals(BOND_NONE, camera.getBondState());
        endDiscovery();
        assertEquals(BOND_NONE, other.getBondState());
        assertEquals(BOND_NONE, le.getBondState());
        // Robolectric simulates a successful createBond call by advancing the state.
        assertEquals(BOND_BONDED, camera.getBondState());
        notifyState(other, BOND_BONDED);
        notifyState(camera, BOND_BONDING);
        assertTrue(results.isEmpty());
        notifyState(camera, BOND_BONDED);
        notifyState(camera, BOND_BONDED);
        assertEquals(Arrays.asList(""), results);
        assertEquals(camera, bond.paired());
    }

    @Test public void leOnlyAndNearMatchesAreIgnored() {
        BluetoothDevice wrong = device("03", "Z fc_123456", DEVICE_TYPE_CLASSIC);
        BluetoothDevice renamed = device("04", "NIKON Z fc_1234567", DEVICE_TYPE_DUAL);
        discover(le, wrong, renamed, device("05", NAME, DEVICE_TYPE_UNKNOWN));
        endDiscovery();
        assertTrue(results.get(0).contains("未找到"));
        assertEquals(BOND_NONE, wrong.getBondState());
        assertEquals(BOND_NONE, renamed.getBondState());
        assertNull(bond.paired());
    }

    @Test public void rejectionAndTimeoutDoNotRetryOrUndoSystemPairing() {
        shadowOf(camera).setBondState(BOND_BONDING);
        discover(camera);
        endDiscovery();
        assertEquals(BOND_BONDING, camera.getBondState());
        notifyState(camera, BOND_NONE);
        assertTrue(results.get(0).contains("取消"));
        results.clear();
        shadowOf(camera).setBondState(BOND_BONDING);
        discover(camera);
        endDiscovery();
        shadowOf(Looper.getMainLooper()).idleFor(46, TimeUnit.SECONDS);
        assertTrue(results.get(0).contains("超时"));
        assertEquals(BOND_BONDING, camera.getBondState());
        notifyState(camera, BOND_BONDED);
        assertEquals(1, results.size());
        assertNull(bond.paired());
    }

    @Test public void cancellationReleasesOnlyOwnDiscoveryAndDropsLateResults() {
        discover(camera);
        bond.close();
        assertFalse(adapter.isDiscovering());
        send(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED));
        shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS);
        assertTrue(results.isEmpty());
        assertEquals(BOND_NONE, camera.getBondState());
        discover(camera);
        shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS);
        assertTrue(results.get(0).contains("超时"));
        assertFalse(adapter.isDiscovering());
        assertNull(bond.paired());
    }
}
