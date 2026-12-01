package io.github.eirawalker.usbserialbridge;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Visible discovery and consent only. Selecting or copying never connects or pairs. */
public final class BleActivity extends Activity {
    private static final int NEARBY = 2;
    private static final int SCAN_MS = 20_000;
    private static final int FRESH_MS = 30_000;
    private static final int MAX_RESULTS = 24;
    private static final String TERMUX = "com.termux";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, Long> seenAt = new LinkedHashMap<>();
    private BridgeState state;
    private boolean resumed;
    private String starting;
    private LinearLayout choices;
    private TextView status;
    private TextView selection;
    private Button scan;
    private Button copy;
    private Button clear;
    private BluetoothLeScanner scanner;
    private ScanCallback callback;

    private final Runnable scanTimeout = () -> stopScan(seenAt.isEmpty()
            ? "No Zephyr shell advertisements found. Arm the board over USB and try again."
            : "Scan finished. Compare the address with your board and select it, or scan again.");
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            refreshSelection();
            handler.postDelayed(this, 750);
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        state = BridgeState.get(this);
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = column();
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            content.setPadding(pad + safe.left, pad + safe.top, pad + safe.right, pad + safe.bottom);
            return insets;
        });
        scroll.addView(content);
        setContentView(scroll);
        text(content, "Zephyr BLE shell", 24);
        text(content, "On your physically connected board, run board ble over USB to arm pairing. "
                + "Scan and select the exact board. That enables sharing with approved clients; it does not connect.", 16);
        text(content, "Approve Termux on the bridge home screen. Run the copied command to start the BLE session. "
                + "For first pairing, enter only the passkey shown over the board's USB shell in Android's dialog. "
                + "Cancel if the dialog or board is unexpected. Do not accept pairing without the board's passkey.", 16);
        scan = button(content, "Scan for Zephyr BLE shell", this::startScan);
        status = text(content, "", 16);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        choices = column();
        content.addView(choices);
        selection = text(content, "", 16);
        selection.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        copy = button(content, "Copy Zephyr BLE command", this::copyCommand);
        clear = button(content, "Disable BLE sharing", this::clearSelection);
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        resumed = true;
        refresh.run();
    }

    @Override protected void onPause() {
        resumed = false;
        handler.removeCallbacks(refresh);
        stopScan("Scan again to choose a board.");
        seenAt.clear();
        choices.removeAllViews();
        super.onPause();
    }

    private void startScan() {
        if (!resumed || callback != null) return;
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}, NEARBY);
            return;
        }
        seenAt.clear();
        choices.removeAllViews();
        if (!BleTarget.available(this)) {
            status.setText("Turn on Bluetooth in Android settings, then try again.");
            return;
        }
        try {
            BluetoothAdapter adapter = BleTarget.adapter(this);
            scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (scanner == null) {
                status.setText("Android has no BLE scanner available.");
                return;
            }
            ScanCallback current = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    handler.post(() -> found(this, result));
                }
                @Override public void onScanFailed(int error) {
                    handler.post(() -> {
                        if (callback == this) stopScan("Android BLE scan failed (" + error + "). Retry shortly.");
                    });
                }
            };
            callback = current;
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder()
                            .setServiceUuid(BleTarget.SCAN_SERVICE).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), current);
            scan.setEnabled(false);
            status.setText("Scanning for the Zephyr shell service…");
            handler.postDelayed(scanTimeout, SCAN_MS);
        } catch (RuntimeException unavailable) {
            stopScan("BLE scan could not start. Check Bluetooth and Nearby devices access.");
        }
    }

    private void found(ScanCallback origin, ScanResult result) {
        if (!resumed || callback != origin) return;
        BleTarget target = BleTarget.fromScan(result);
        if (target == null) return;
        if (seenAt.containsKey(target.address)) {
            seenAt.put(target.address, SystemClock.elapsedRealtime());
        } else if (seenAt.size() < MAX_RESULTS) {
            seenAt.put(target.address, SystemClock.elapsedRealtime());
            button(choices, "Select " + target.address, () -> select(target));
        }
    }

    private void stopScan(String why) {
        handler.removeCallbacks(scanTimeout);
        ScanCallback previous = callback;
        callback = null;
        if (scanner != null && previous != null) {
            try { scanner.stopScan(previous); }
            catch (RuntimeException unavailable) { /* Bluetooth may have been turned off. */ }
        }
        scanner = null;
        scan.setEnabled(true);
        status.setText(why);
    }

    private void select(BleTarget target) {
        if (!resumed) return;
        Long seen = seenAt.get(target.address);
        if (seen == null || SystemClock.elapsedRealtime() - seen > FRESH_MS) {
            status.setText("That discovery is stale. Scan again and choose the current board.");
            return;
        }
        if (!state.selectBle(target)) {
            status.setText("Cannot enable BLE sharing. Check Bluetooth and Nearby devices access.");
            return;
        }
        stopScan("Selected " + target.address + ". No BLE connection has been started by this screen.");
        seenAt.clear();
        choices.removeAllViews();
        if (!state.isRunning()) {
            try {
                if (startForegroundService(serviceIntent()) == null) throw new IllegalStateException("No service");
                starting = target.address;
            } catch (RuntimeException unavailable) {
                state.clearBle(Wire.NOT_RUNNING);
                status.setText("Android did not start the foreground bridge. Scan and select again.");
            }
        }
        refreshSelection();
    }

    private void clearSelection() {
        if (!resumed) return;
        starting = null;
        state.clearBle(Wire.NO_DEVICE);
        if (!state.hasEnabledTransport()) {
            state.stop();
            stopService(serviceIntent());
        }
        status.setText("BLE sharing disabled. Android's bond, if any, remains in Bluetooth settings.");
        refreshSelection();
    }

    private void refreshSelection() {
        String address = state.selectedBleAddress();
        boolean running = state.isRunning();
        String line = "No BLE board enabled.";
        if (address != null) {
            line = "Selected BLE board: " + address + (running
                    ? (termuxApproved() ? "\n" + command(address) : "\nApprove Termux on the bridge home screen to copy the command.")
                    : "\nWaiting for the foreground bridge.");
        }
        if (starting != null && (running || !starting.equals(address))) {
            if (!starting.equals(address)) status.setText("The foreground bridge did not stay ready for this board.");
            starting = null;
        }
        if (!line.contentEquals(selection.getText())) selection.setText(line);
        clear.setVisibility(address == null ? View.GONE : View.VISIBLE);
        copy.setVisibility(address != null && running && termuxApproved() ? View.VISIBLE : View.GONE);
    }

    private void copyCommand() {
        if (!resumed) return;
        String address = state.selectedBleAddress();
        if (address == null || !state.isRunning() || !termuxApproved()) {
            status.setText("BLE selection, foreground readiness, or Termux approval changed.");
            refreshSelection();
            return;
        }
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) { status.setText("Clipboard unavailable. Type the command shown instead."); return; }
        clipboard.setPrimaryClip(ClipData.newPlainText("Zephyr BLE shell command", command(address)));
        if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Command copied", Toast.LENGTH_SHORT).show();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(requestCode, permissions, result);
        if (requestCode == NEARBY) status.setText("Nearby devices access is required. Tap Scan to continue after granting it.");
    }

    private boolean termuxApproved() {
        try { return state.permits(getPackageManager().getPackageUid(TERMUX, 0)); }
        catch (PackageManager.NameNotFoundException | SecurityException unavailable) { return false; }
    }

    private static String command(String address) { return "zephyr-shell ble --device '" + address + "'"; }
    private Intent serviceIntent() { return new Intent(this, BridgeService.class); }
    private LinearLayout column() {
        LinearLayout result = new LinearLayout(this);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }
    private TextView text(LinearLayout parent, String value, int size) {
        TextView result = new TextView(this);
        result.setText(value);
        result.setTextSize(size);
        parent.addView(result);
        return result;
    }
    private Button button(LinearLayout parent, String label, Runnable run) {
        Button result = new Button(this);
        result.setText(label);
        result.setAllCaps(false);
        result.setFilterTouchesWhenObscured(true);
        result.setOnClickListener(view -> run.run());
        parent.addView(result);
        return result;
    }
}
