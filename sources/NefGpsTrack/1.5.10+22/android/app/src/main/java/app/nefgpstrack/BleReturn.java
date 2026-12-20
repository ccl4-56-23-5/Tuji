package app.nefgpstrack;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;
import java.util.function.BiConsumer;

/** Rejoin only the last successful, still-bonded camera when Android brings it back. */
@SuppressLint("MissingPermission") // Permission is checked on every entry and can be revoked mid-call.
final class BleReturn {
    private static final String ADDRESS = "lastBondedAddress", NAME = "lastBondedName";
    private final Context app;
    private final SharedPreferences settings;
    private final BiConsumer<BluetoothDevice, String> onReturn;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean active;
    private Watch receiver;
    private String attempted;
    private long lastSignal;

    BleReturn(Context context, BiConsumer<BluetoothDevice, String> onReturn) {
        app = context.getApplicationContext();
        settings = app.getSharedPreferences("zfc", Context.MODE_PRIVATE);
        this.onReturn = onReturn;
    }

    private void onMain(Runnable task) {
        if (Looper.myLooper() == main.getLooper()) task.run();
        else main.post(task);
    }

    void remember(BluetoothDevice peer, String name) {
        onMain(() -> {
            try {
                if (peer == null || !BleDiscovery.authorized(app)
                        || peer.getBondState() != BluetoothDevice.BOND_BONDED) return;
                String label = BleDiscovery.cameraName(name, false);
                if (label == null) return;
                String address = peer.getAddress();
                if (!BluetoothAdapter.checkBluetoothAddress(address)) return;
                settings.edit().putString(ADDRESS, address).putString(NAME, label).apply();
                // This GATT link is ours. Do not treat its lingering connected
                // state as a new arrival when CameraLink releases the session.
                attempted = address;
                lastSignal = -5_000;
            } catch (RuntimeException ignored) { /* Losing permission must not break a live session. */ }
        });
    }

    void watch(boolean enabled) {
        active = enabled;
        onMain(() -> {
            if (!enabled || !active || !BleDiscovery.authorized(app)) {
                stop();
                return;
            }
            if (receiver != null) return;
            try {
                IntentFilter events = new IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED);
                events.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
                events.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
                Watch next = new Watch();
                // Android's privileged Bluetooth process does not always run under the system UID.
                ContextCompat.registerReceiver(app, next, events, ContextCompat.RECEIVER_EXPORTED);
                receiver = next;
                main.post(next);
            } catch (RuntimeException ignored) { stop(); }
        });
    }

    private void stop() {
        Watch old = receiver;
        receiver = null;
        if (old == null) return;
        main.removeCallbacks(old);
        try { app.unregisterReceiver(old); }
        catch (RuntimeException ignored) { /* Already unregistered by the system. */ }
    }

    private final class Watch extends BroadcastReceiver implements Runnable {
        @Override public void run() { check(null, null); }

        @Override public void onReceive(Context context, Intent intent) {
            BluetoothDevice device;
            try {
                device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            } catch (RuntimeException invalid) { return; }
            if (device != null) check(device, intent.getAction());
        }

        private void check(BluetoothDevice signal, String action) {
            if (!active || receiver != this) return;
            BluetoothDevice peer;
            String name;
            try {
                if (!BleDiscovery.authorized(app)) { stop(); return; }
                String address = settings.getString(ADDRESS, null);
                if (address == null || (signal != null && !address.equals(signal.getAddress()))) return;
                name = BleDiscovery.cameraName(settings.getString(NAME, null), false);
                if (name == null) return;
                if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                    attempted = null;
                    return;
                }
                BluetoothManager manager = app.getSystemService(BluetoothManager.class);
                BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
                if (adapter == null || !adapter.isEnabled()) return;
                // Resolve the saved identity locally. Never select a replacement by model or name.
                peer = adapter.getRemoteDevice(address);
                if (peer.getBondState() != BluetoothDevice.BOND_BONDED) {
                    if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)
                            && peer.getBondState() == BluetoothDevice.BOND_NONE) {
                        settings.edit().remove(ADDRESS).remove(NAME).apply();
                        attempted = null;
                    }
                    return;
                }
                if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) return;
                String current = peer.getName();
                if (current != null && !current.trim().isEmpty() && !name.equals(current.trim())) return;
                long now = SystemClock.elapsedRealtime();
                if (signal == null) {
                    // Catch a connection made while our receiver was off. A failed open must
                    // not repeatedly retry against the same system connection on re-registration.
                    if (address.equals(attempted) || !manager.getDevicesMatchingConnectionStates(
                            BluetoothProfile.GATT, new int[]{BluetoothProfile.STATE_CONNECTED}).contains(peer)) return;
                } else if (!BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                        || (address.equals(attempted) && now - lastSignal < 5_000)) return;
                attempted = address;
                lastSignal = now;
            } catch (RuntimeException unavailable) { return; }
            if (active && receiver == this) onReturn.accept(peer, name);
        }
    }
}
