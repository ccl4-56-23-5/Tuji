package app.nefgpstrack;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.MainThread;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;
import java.util.HashSet;
import java.util.Set;

/** Called after the user has selected the camera. Android owns the pairing dialog. */
@MainThread
final class ClassicBond {
    interface Listener { void finished(String error); }

    private static final String MANUAL =
            "请在系统蓝牙设置中选择机身显示的完整名称，核对手机与相机的配对码并确认，再回途记重新连接。";
    private static final String BUSY = "系统正在搜索其他蓝牙设备，请等搜索结束后重连。";
    private final Context app;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private Attempt active;
    private BluetoothDevice paired;

    ClassicBond(Context context) { app = context.getApplicationContext(); }

    void begin(BluetoothDevice le, String advertisedName, Listener cb) {
        close();
        active = new Attempt(le, BleDiscovery.cameraName(advertisedName, false), cb);
        active.start();
    }

    BluetoothDevice paired() { return paired; }

    void close() {
        paired = null;
        if (active != null) active.release();
    }

    // The platform can revoke permissions between any two Bluetooth calls.
    @SuppressLint("MissingPermission")
    private final class Attempt extends BroadcastReceiver implements Runnable {
        private final BluetoothDevice le;
        private final String name;
        private final Listener callback;
        private final Set<BluetoothDevice> found = new HashSet<>();
        private BluetoothAdapter adapter;
        private BluetoothDevice target;
        private boolean registered, ownDiscovery, started;

        Attempt(BluetoothDevice le, String name, Listener callback) {
            this.le = le;
            this.name = name;
            this.callback = callback;
        }

        void start() {
            try {
                if (le == null || name == null) { finish("无法识别所选Z fc的完整名称。" + MANUAL); return; }
                if (!BleDiscovery.authorized(app)) { finish(BleDiscovery.denied()); return; }
                BluetoothManager manager = app.getSystemService(BluetoothManager.class);
                adapter = manager == null ? null : manager.getAdapter();
                if (adapter == null || !adapter.isEnabled()) { finish("请先开启手机蓝牙，再连接相机。"); return; }
                // Always check cached bonds before touching the system-wide discovery process.
                if (select(true)) return;
                if (!Character.isDigit(name.charAt(name.length() - 1))) {
                    finish("名称只有机型，无法唯一确定相机。" + MANUAL);
                    return;
                }
                if (adapter.isDiscovering()) { finish(BUSY); return; }
                IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
                filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
                filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
                filter.addAction(BluetoothDevice.ACTION_FOUND);
                filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
                // Bluetooth broadcasts can originate from a privileged non-system UID.
                ContextCompat.registerReceiver(app, this, filter, ContextCompat.RECEIVER_EXPORTED);
                registered = true;
                ownDiscovery = adapter.startDiscovery();
                if (!ownDiscovery) { finish("未能启动经典蓝牙搜索。" + MANUAL); return; }
                timer.postDelayed(this, 30_000);
            } catch (SecurityException denied) { finish(BleDiscovery.denied()); }
            catch (RuntimeException failed) { finish("无法启动系统蓝牙配对。" + MANUAL); }
        }

        @Override public void onReceive(Context context, Intent intent) {
            if (active != this) return;
            try {
                String action = intent.getAction();
                if (!adapter.isEnabled()) { finish("系统蓝牙已关闭，请开启后重连。"); return; }
                if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                    if (target == null || !target.equals(device(intent))) return;
                    int state = target.getBondState();
                    if (state == BluetoothDevice.BOND_BONDED) finish("");
                    else if (state == BluetoothDevice.BOND_NONE
                            && intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) == state) {
                        finish("系统配对已取消或未成功。" + MANUAL);
                    }
                } else if (ownDiscovery && BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(action)) {
                    if (started) {
                        ownDiscovery = false; // A new discovery cycle is no longer ours.
                        finish(BUSY);
                    } else started = true;
                } else if (ownDiscovery && started && BluetoothDevice.ACTION_FOUND.equals(action)) {
                    BluetoothDevice d = device(intent);
                    // Some names arrive after ACTION_FOUND. Resolve names at the end of inquiry.
                    if (d != null) found.add(d);
                } else if (ownDiscovery && started && BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                    ownDiscovery = false;
                    if (adapter.isDiscovering()) { finish(BUSY); return; }
                    if (!select(false)) finish("未找到完整名称匹配的经典蓝牙设备。" + MANUAL);
                }
            } catch (SecurityException denied) { finish(BleDiscovery.denied()); }
            catch (RuntimeException failed) { finish("系统蓝牙配对中断。" + MANUAL); }
        }

        private BluetoothDevice device(Intent intent) {
            return IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        }

        private boolean matches(BluetoothDevice d) {
            int type = d.getType();
            if (type != BluetoothDevice.DEVICE_TYPE_CLASSIC && type != BluetoothDevice.DEVICE_TYPE_DUAL) return false;
            if (Build.VERSION.SDK_INT >= 35 && (d.getAddressType() == BluetoothDevice.ADDRESS_TYPE_RANDOM
                    || (le.equals(d) && le.getAddressType() == BluetoothDevice.ADDRESS_TYPE_RANDOM))) return false;
            String remote = d.getName();
            return remote != null && name.equals(remote.trim());
        }

        // Never construct a Classic address from the BLE address. Different transports can
        // advertise unrelated addresses. Wait for all matches to detect duplicate names.
        private boolean select(boolean cachedOnly) {
            found.addAll(adapter.getBondedDevices());
            BluetoothDevice candidate = null;
            for (BluetoothDevice d : found) {
                if (!matches(d)) continue;
                if (candidate != null) { finish("存在多台同名相机。" + MANUAL); return true; }
                candidate = d;
            }
            found.clear();
            if (candidate == null) return false;
            int state = candidate.getBondState();
            if (!Character.isDigit(name.charAt(name.length() - 1))) {
                // For a model-only name, only an existing bond on this very dual-mode device counts.
                if (!le.equals(candidate) || candidate.getType() != BluetoothDevice.DEVICE_TYPE_DUAL
                        || state != BluetoothDevice.BOND_BONDED) return false;
            }
            if (cachedOnly && state != BluetoothDevice.BOND_BONDED) return false;
            target = candidate;
            if (state == BluetoothDevice.BOND_BONDED) { finish(""); return true; }
            if (state != BluetoothDevice.BOND_BONDING && !target.createBond()) {
                finish("系统未能发起配对。" + MANUAL);
                return true;
            }
            timer.removeCallbacks(this);
            timer.postDelayed(this, 45_000);
            return true;
        }

        @Override public void run() {
            if (active == this) finish((target == null ? "经典蓝牙搜索超时。" : "等待系统配对确认超时。") + MANUAL);
        }

        private void finish(String error) {
            if (active != this) return;
            paired = error.isEmpty() ? target : null;
            release();
            callback.finished(error);
        }

        private void release() {
            active = null;
            timer.removeCallbacks(this);
            if (registered) app.unregisterReceiver(this);
            if (ownDiscovery) {
                try { adapter.cancelDiscovery(); }
                catch (RuntimeException ignored) { /* Adapter disabled or permission revoked. */ }
            }
            // A pending system pairing belongs to the user. Leave it and all bonds intact.
            found.clear();
        }
    }
}
