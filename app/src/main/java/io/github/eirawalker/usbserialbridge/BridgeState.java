package io.github.eirawalker.usbserialbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import com.hoho.android.usbserial.driver.UsbSerialPort;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Owns port enablement, per-port leases and revocation. Driver I/O never holds the state monitor. */
final class BridgeState {
    private static final int MAX_LEASES = 16;
    private static BridgeState singleton;

    static synchronized BridgeState get(Context context) {
        if (singleton == null) singleton = new BridgeState(context.getApplicationContext());
        return singleton;
    }

    static final class OpenResult {
        final int code;
        final ParcelFileDescriptor peer;

        OpenResult(int code, ParcelFileDescriptor peer) {
            this.code = code;
            this.peer = peer;
        }
    }

    private static final class Lease {
        final UsbCatalog.Port port;
        final int uid;
        boolean cancelled;
        SerialRelay relay;

        Lease(UsbCatalog.Port port, int uid) {
            this.port = port;
            this.uid = uid;
        }

        void cancel() {
            cancelled = true;
            if (relay != null) relay.cancel();
        }
    }

    private final Context context;
    private final AppApprovals approvals;
    private final Map<String, UsbCatalog.Port> enabled = new HashMap<>();
    private final Map<String, Lease> leases = new HashMap<>();
    private UsbManager usb;
    private UsbCatalog catalog;
    private BleTarget selectedBle;
    private BleSession bleLease;
    private int bleUid;
    private boolean running;

    private BridgeState(Context context) {
        this.context = context;
        approvals = new AppApprovals(context);
    }

    synchronized boolean permits(int uid) {
        return approvals.permits(uid);
    }

    synchronized List<String> approvalRecords() {
        return approvals.names();
    }

    synchronized AppApprovals.Status approvalStatus(String name) {
        return approvals.status(name);
    }

    synchronized boolean approve(String name) {
        return approvals.approve(name);
    }

    synchronized boolean revoke(String name) {
        boolean persisted = approvals.revoke(name);
        cancelUnauthorized();
        return persisted;
    }

    synchronized List<UsbCatalog.Port> ports() {
        return new ArrayList<>(refresh().values());
    }

    synchronized boolean isEnabled(UsbCatalog.Port port) {
        return port.sameAttachment(enabled.get(port.key()));
    }

    synchronized boolean enable(UsbCatalog.Port selected) {
        UsbCatalog.Port current = refresh().get(selected.key());
        if (!selected.sameAttachment(current) || !current.granted) return false;
        enabled.put(current.key(), current);
        return true;
    }

    synchronized void disable(UsbCatalog.Port port) {
        if (!isEnabled(port)) return;
        enabled.remove(port.key());
        Lease lease = leases.get(port.key());
        if (lease != null) lease.cancel();
    }

    synchronized boolean hasEnabledPorts() {
        if (enabled.isEmpty()) return false;
        refresh();
        return !enabled.isEmpty();
    }

    synchronized boolean hasEnabledTransport() {
        return selectedBleAddress() != null || hasEnabledPorts();
    }

    synchronized String selectedBleAddress() {
        if (selectedBle != null && !BleTarget.available(context)) clearBle(Wire.NO_PERMISSION);
        return selectedBle == null ? null : selectedBle.address;
    }

    synchronized boolean selectBle(BleTarget target) {
        if (target == null || !BleTarget.available(context)) return false;
        if (selectedBle != target) {
            clearBle(Wire.NO_DEVICE);
            selectedBle = target;
        }
        return true;
    }

    synchronized void clearBle(int reason) {
        selectedBle = null;
        if (bleLease != null) bleLease.abort(reason, BleSession.diagnostic(reason));
    }

    OpenResult openBle(int uid, String address) {
        final BleSession lease;
        synchronized (this) {
            if (!permits(uid)) return denied(Wire.DENIED);
            if (!Wire.validBleAddress(address)) return denied(Wire.BAD_ARGUMENT);
            if (!running) return denied(Wire.NOT_RUNNING);
            if (!BleTarget.available(context)) return denied(Wire.NO_PERMISSION);
            BleTarget target = selectedBle;
            if (target == null || !target.address.equals(address)) return denied(Wire.NO_DEVICE);
            // Only one Binder call may wait for BLE pairing. Others see BUSY immediately.
            if (bleLease != null) return denied(Wire.BUSY);
            lease = new BleSession(context, target.device, () -> verifyBle(uid, target), this::releaseBle);
            bleLease = lease;
            bleUid = uid;
        }
        return lease.open();
    }

    private synchronized int verifyBle(int uid, BleTarget target) {
        if (!permits(uid)) return Wire.DENIED;
        if (!running) return Wire.NOT_RUNNING;
        if (selectedBle != target) return Wire.NO_DEVICE;
        return BleTarget.available(context) ? Wire.OK : Wire.NO_PERMISSION;
    }

    private synchronized void releaseBle() {
        bleLease = null;
    }

    synchronized boolean isRunning() {
        return running;
    }

    synchronized void foregroundStarted() {
        running = true;
    }

    synchronized boolean maintain() {
        cancelUnauthorized();
        boolean bleEnabled = selectedBleAddress() != null;
        if (bleEnabled && bleLease != null) bleLease.verifyBondIfOpen();
        return hasEnabledPorts() || bleEnabled;
    }

    synchronized void stop() {
        running = false;
        clearBle(Wire.NOT_RUNNING);
        enabled.clear();
        for (Lease lease : leases.values()) lease.cancel();
    }

    synchronized Bundle listFor(int uid) {
        if (!permits(uid)) return null;
        List<UsbCatalog.Port> rows = ports();
        int size = rows.size();
        String[] devices = new String[size];
        String[] names = new String[size];
        int[] vid = new int[size];
        int[] pid = new int[size];
        int[] ports = new int[size];
        int[] granted = new int[size];
        for (int i = 0; i < size; i++) {
            UsbCatalog.Port p = rows.get(i);
            devices[i] = p.label;
            names[i] = p.device.getDeviceName();
            vid[i] = p.device.getVendorId();
            pid[i] = p.device.getProductId();
            ports[i] = p.index;
            granted[i] = p.granted ? 1 : 0;
        }
        Bundle data = new Bundle();
        data.putStringArray("devices", devices);
        data.putStringArray("names", names);
        data.putIntArray("vid", vid);
        data.putIntArray("pid", pid);
        data.putIntArray("ports", ports);
        data.putIntArray("granted", granted);
        return data;
    }

    OpenResult open(int uid, String name, int index, int baud, int bits, int stop, int parity) {
        final Lease lease;
        String key = name + ':' + index;
        synchronized (this) {
            if (!permits(uid)) return denied(Wire.DENIED);
            if (!running) return denied(Wire.NOT_RUNNING);
            UsbCatalog.Port port = refresh().get(key);
            if (port == null) return denied(Wire.NO_DEVICE);
            if (!port.granted || !isEnabled(port)) return denied(Wire.NO_PERMISSION);
            if (leases.containsKey(key) || leases.size() >= MAX_LEASES) return denied(Wire.BUSY);
            lease = new Lease(port, uid);
            leases.put(key, lease);
        }

        UsbSerialPort serial = lease.port.serial;
        UsbDeviceConnection connection = null;
        ParcelFileDescriptor[] pair = null;
        boolean relayed = false;
        try {
            int status = verify(lease);
            if (status != Wire.OK) return denied(status);
            connection = usb.openDevice(lease.port.device);
            status = verify(lease);
            if (status != Wire.OK) return denied(status);
            if (connection == null) return denied(Wire.IO_ERROR);
            serial.open(connection);
            serial.setParameters(baud, bits, stop, parity);
            pair = ParcelFileDescriptor.createSocketPair();
            synchronized (this) {
                status = verify(lease);
                if (status != Wire.OK) return denied(status);
                lease.relay = new SerialRelay(serial, pair[0], () -> release(key, lease));
                relayed = true;
                if (!lease.relay.start()) {
                    SerialRelay.close(pair[1]);
                    return denied(Wire.IO_ERROR);
                }
                return new OpenResult(Wire.OK, pair[1]);
            }
        } catch (IllegalArgumentException | UnsupportedOperationException unsupported) {
            return denied(Wire.BAD_ARGUMENT);
        } catch (IOException | RuntimeException failure) {
            int status = verify(lease);
            return denied(status == Wire.OK ? Wire.IO_ERROR : status);
        } finally {
            if (!relayed) {
                if (pair != null) {
                    SerialRelay.close(pair[0]);
                    SerialRelay.close(pair[1]);
                }
                try {
                    SerialRelay.close(serial);
                    if (connection != null) connection.close();
                } finally {
                    release(key, lease);
                }
            }
        }
    }

    private synchronized int verify(Lease lease) {
        if (!permits(lease.uid)) return Wire.DENIED;
        if (!running) return Wire.NOT_RUNNING;
        UsbCatalog.Port current = refresh().get(lease.port.key());
        if (!lease.port.sameAttachment(current)) return Wire.NO_DEVICE;
        if (!current.granted || !isEnabled(current) || lease.cancelled) return Wire.NO_PERMISSION;
        return Wire.OK;
    }

    private static OpenResult denied(int code) {
        return new OpenResult(code, null);
    }

    private synchronized void release(String key, Lease lease) {
        leases.remove(key, lease);
    }

    private void cancelUnauthorized() {
        Map<Integer, Boolean> allowed = new HashMap<>();
        for (Lease lease : leases.values()) {
            if (!lease.cancelled && !allowed.computeIfAbsent(lease.uid, approvals::permits)) lease.cancel();
        }
        if (bleLease != null && !bleLease.isStopping() && !allowed.computeIfAbsent(bleUid, approvals::permits)) {
            bleLease.abort(Wire.DENIED, BleSession.diagnostic(Wire.DENIED));
        }
    }

    private Map<String, UsbCatalog.Port> refresh() {
        if (catalog == null) attachCatalog();
        Map<String, UsbCatalog.Port> current = new java.util.LinkedHashMap<>();
        for (UsbCatalog.Port port : catalog.snapshot()) current.put(port.key(), port);
        enabled.entrySet().removeIf(entry -> {
            UsbCatalog.Port now = current.get(entry.getKey());
            return !entry.getValue().sameAttachment(now) || !now.granted;
        });
        for (Lease lease : leases.values()) if (!isEnabled(lease.port)) lease.cancel();
        return current;
    }

    @SuppressWarnings("deprecation") // API 31/32 use the protected system broadcast overloads.
    private void attachCatalog() {
        usb = context.getSystemService(UsbManager.class);
        BroadcastReceiver attachments = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                UsbDevice d = Build.VERSION.SDK_INT >= 33
                        ? intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                        : intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (d == null) return;
                synchronized (BridgeState.this) {
                    catalog.invalidate(d.getDeviceName());
                    refresh();
                }
            }
        };
        IntentFilter filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(attachments, filter, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(attachments, filter);
        catalog = new UsbCatalog(usb);
    }
}
