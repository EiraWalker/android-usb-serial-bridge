package io.github.eirawalker.usbserialbridge;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.ParcelUuid;

/** Keeps the actual OS scan device (including its address type), not a reconstructed MAC. */
final class BleTarget {
    static final ParcelUuid SCAN_SERVICE = new ParcelUuid(BleGatt.SERVICE);
    final BluetoothDevice device;
    final String address;

    private BleTarget(BluetoothDevice device, String address) {
        this.device = device;
        this.address = address;
    }

    static BleTarget fromScan(ScanResult result) {
        if (result == null || !result.isConnectable()) return null;
        ScanRecord record = result.getScanRecord();
        BluetoothDevice device = result.getDevice();
        if (device == null || record == null || record.getServiceUuids() == null
                || !record.getServiceUuids().contains(SCAN_SERVICE)) return null;
        String address = device.getAddress();
        return Wire.validBleAddress(address) ? new BleTarget(device, address) : null;
    }

    static BluetoothAdapter adapter(Context context) {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }

    static boolean available(Context context) {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            BluetoothAdapter adapter = adapter(context);
            return adapter != null && adapter.isEnabled();
        } catch (SecurityException permissionLost) {
            return false;
        }
    }
}
