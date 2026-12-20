package app.nefgpstrack;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** Foreground, user-initiated BLE discovery. Holds no Activity, device list or persistent identifiers. */
final class BleDiscovery {
    interface Listener {
        void found(BluetoothDevice device, String name, int rssi);
        void finished(String error);
    }

    private static final ParcelUuid NIKON = ParcelUuid.fromString("0000de00-3dd4-4255-8d62-6dc7b9bd5561");
    private static final Pattern ZFC = Pattern.compile(
            "(?i)^(?:NIKON[ _-]+)?Z[ _-]*FC(?:[ _:#-]*[0-9]{1,16})?$");
    private static final long WINDOW_MS = 12_000;
    private static final Executor RADIO_IO = Executors.newSingleThreadExecutor();
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Radio radio;
    private final Executor serial;
    private volatile Session active;

    BleDiscovery(Context app) {
        this(new AndroidRadio(app.getApplicationContext()), RADIO_IO);
    }

    BleDiscovery(Radio radio, Executor serial) {
        this.radio = radio;
        this.serial = serial;
    }

    static String[] permissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    static boolean authorized(Context app) {
        for (String permission : permissions()) {
            if (app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    static String denied() {
        String permission = Build.VERSION.SDK_INT >= 31 ? "附近的设备" : "精确定位";
        return "未获“" + permission + "”权限。请重试，或在系统设置中为途记开启该权限。";
    }

    static String cameraName(String name, boolean nikonService) {
        String clean = name == null ? "" : name.trim();
        if (ZFC.matcher(clean).matches()) return clean;
        if (!nikonService) return null;
        return clean.isEmpty() ? "尼康相机（机型待确认）" : clean;
    }

    synchronized void start(Listener listener) {
        stop();
        Session next = new Session(listener);
        active = next;
        timer.postDelayed(next, 1000);
        serial.execute(next::begin);
    }

    synchronized void stop() {
        Session previous = active;
        if (previous == null) return;
        active = null;
        previous.listener = null;
        timer.removeCallbacks(previous);
        serial.execute(previous::release);
    }

    // All platform registration, result processing and teardown share a serial worker.
    // Each attempt has its own callback, so late results cannot enter a later scan.
    private final class Session extends ScanCallback implements Runnable {
        private final long deadline = SystemClock.uptimeMillis() + WINDOW_MS;
        private volatile Listener listener;
        private boolean registered;

        Session(Listener listener) { this.listener = listener; }

        private void begin() {
            if (active != this) return;
            try {
                String problem = radio.unavailable();
                if (!problem.isEmpty()) { finish(problem); return; }
                if (active != this || SystemClock.uptimeMillis() >= deadline) { finish(""); return; }
                registered = true;
                radio.start(this);
            } catch (SecurityException denied) {
                finish(denied());
            } catch (RuntimeException failed) {
                finish("蓝牙扫描未启动，请检查系统蓝牙后重试");
            }
        }

        @Override public void run() {
            serial.execute(() -> {
                if (active != this) return;
                try {
                    String error = radio.unavailable();
                    long now = SystemClock.uptimeMillis();
                    if (!error.isEmpty() || now >= deadline) finish(error);
                    else if (active == this) timer.postAtTime(this, Math.min(deadline, now + 1000));
                } catch (SecurityException revoked) {
                    finish(denied());
                } catch (RuntimeException failure) {
                    finish("无法读取蓝牙状态，请重新打开蓝牙");
                }
            });
        }

        @Override public void onScanFailed(int code) {
            serial.execute(() -> {
                String error = "蓝牙扫描失败，请稍后重试";
                if (code == SCAN_FAILED_FEATURE_UNSUPPORTED) error = "此设备不支持低功耗蓝牙扫描";
                if (Build.VERSION.SDK_INT >= 33 && code == SCAN_FAILED_SCANNING_TOO_FREQUENTLY) {
                    error = "扫描过于频繁，请稍候再试";
                }
                finish(error);
            });
        }

        @Override public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult result : results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result);
        }

        @Override public void onScanResult(int callbackType, ScanResult result) {
            if (active != this || result == null || result.getDevice() == null) return;
            serial.execute(() -> accept(result));
        }

        @SuppressLint("MissingPermission") // CONNECT was granted before start; handle revocation below.
        private void accept(ScanResult result) {
            if (active != this || SystemClock.uptimeMillis() >= deadline) return;
            try {
                ScanRecord record = result.getScanRecord();
                List<ParcelUuid> services = record == null ? null : record.getServiceUuids();
                boolean nikon = (services != null && services.contains(NIKON))
                        || (record != null && record.getServiceData(NIKON) != null);
                String advertised = record == null ? null : record.getDeviceName();
                BluetoothDevice device = result.getDevice();
                String name = cameraName(advertised == null ? device.getName() : advertised, nikon);
                Listener target = listener;
                if (name != null && target != null && active == this) {
                    target.found(device, name, result.getRssi());
                }
            } catch (SecurityException revoked) {
                finish(denied());
            }
        }

        private void finish(String message) {
            Listener target;
            synchronized (BleDiscovery.this) {
                if (active != this) return;
                target = listener;
                active = null;
                listener = null;
                timer.removeCallbacks(this);
            }
            release();
            if (target != null) target.finished(message);
        }

        private void release() {
            if (!registered) return;
            registered = false;
            try { radio.stop(this); }
            catch (RuntimeException ignored) { /* Adapter disabled or permission revoked mid-scan. */ }
        }
    }

    interface Radio {
        String unavailable();
        void start(ScanCallback callback);
        void stop(ScanCallback callback);
    }

    @SuppressLint("MissingPermission") // checked in unavailable(); Session catches changes during each call
    private static final class AndroidRadio implements Radio {
        private final Context app;
        private BluetoothLeScanner scanner;
        AndroidRadio(Context app) { this.app = app; }

        @Override public String unavailable() {
            if (!authorized(app)) return denied();
            BluetoothManager manager = app.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null) return "此手机不支持蓝牙";
            if (!adapter.isEnabled()) return "系统蓝牙已关闭，请开启蓝牙后重新扫描";
            if (Build.VERSION.SDK_INT < 31 && !locationEnabled()) {
                return "此系统扫描蓝牙需要打开手机定位开关，请开启后重试";
            }
            return adapter.getBluetoothLeScanner() == null ? "低功耗蓝牙暂不可用，请稍后重试" : "";
        }

        @SuppressWarnings("deprecation")
        private boolean locationEnabled() {
            if (Build.VERSION.SDK_INT >= 28) {
                LocationManager location = app.getSystemService(LocationManager.class);
                return location != null && location.isLocationEnabled();
            }
            return Settings.Secure.getInt(app.getContentResolver(), Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_OFF) != Settings.Secure.LOCATION_MODE_OFF;
        }

        @Override public void start(ScanCallback callback) {
            scanner = app.getSystemService(BluetoothManager.class).getAdapter().getBluetoothLeScanner();
            if (scanner == null) throw new IllegalStateException();
            // Name-only Z fc advertisements can include a serial suffix. A hardware UUID
            // filter or an exact name filter alone would silently discard those devices.
            ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(null, settings, callback);
        }

        @Override public void stop(ScanCallback callback) {
            BluetoothLeScanner current = scanner;
            scanner = null;
            if (current != null) current.stopScan(callback);
        }
    }
}
