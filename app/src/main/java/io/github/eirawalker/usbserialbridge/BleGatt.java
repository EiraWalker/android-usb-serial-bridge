package io.github.eirawalker.usbserialbridge;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.util.UUID;

/** Exactly one ATT request at a time. Callbacks never wait for a terminal reader. */
@SuppressWarnings("deprecation") // API 31–32 need the legacy write/callback overloads.
final class BleGatt extends BluetoothGattCallback implements AutoCloseable {
    static final UUID SERVICE = UUID.fromString("f47a0001-9a68-43a9-b55c-1498452a18e9");
    private static final UUID RX = UUID.fromString("f47a0002-9a68-43a9-b55c-1498452a18e9");
    private static final UUID TX = UUID.fromString("f47a0003-9a68-43a9-b55c-1498452a18e9");
    private static final UUID START = UUID.fromString("f47a0004-9a68-43a9-b55c-1498452a18e9");
    private static final UUID CCC = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int PACKET = 20;

    private enum Step { CONNECT, DISCOVER, SUBSCRIBE, START, WRITE }
    private final Context context;
    private final BluetoothDevice device;
    private final BleSession session;
    private final HandlerThread callbacks = new HandlerThread("ble-shell-gatt");
    private BluetoothGatt gatt; // only the setup/terminal-to-board worker calls GATT methods
    private BluetoothGattCharacteristic rx;
    private BluetoothGattCharacteristic tx;
    private BluetoothGattCharacteristic start;
    private BluetoothGattDescriptor ccc;
    private Step pending;
    private int result;
    private boolean completed;
    private boolean acceptingOutput;

    BleGatt(Context context, BluetoothDevice device, BleSession session) {
        this.context = context;
        this.device = device;
        this.session = session;
    }

    void setup(long deadline) throws BleSession.Failure, InterruptedException {
        callbacks.start();
        attempt(Step.CONNECT, Wire.BLE_CONNECT_FAILED, stepDeadline(deadline, 12_000), () -> {
            gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK, new Handler(callbacks.getLooper()));
            return gatt != null;
        });
        attempt(Step.DISCOVER, Wire.BLE_PROFILE_MISMATCH, stepDeadline(deadline, 8_000), gatt::discoverServices);
        BluetoothGattService service = null;
        for (BluetoothGattService candidate : gatt.getServices()) {
            if (SERVICE.equals(candidate.getUuid())) {
                if (service != null) throw new BleSession.Failure(Wire.BLE_PROFILE_MISMATCH);
                service = candidate;
            }
        }
        if (service == null || service.getType() != BluetoothGattService.SERVICE_TYPE_PRIMARY) {
            throw new BleSession.Failure(Wire.BLE_PROFILE_MISMATCH);
        }
        synchronized (this) {
            rx = characteristic(service, RX, BluetoothGattCharacteristic.PROPERTY_WRITE);
            tx = characteristic(service, TX, BluetoothGattCharacteristic.PROPERTY_INDICATE);
            start = characteristic(service, START, BluetoothGattCharacteristic.PROPERTY_WRITE);
            for (BluetoothGattDescriptor descriptor : tx.getDescriptors()) {
                if (CCC.equals(descriptor.getUuid())) {
                    if (ccc != null) throw new BleSession.Failure(Wire.BLE_PROFILE_MISMATCH);
                    ccc = descriptor;
                }
            }
            if (ccc == null) throw new BleSession.Failure(Wire.BLE_PROFILE_MISMATCH);
        }
        // Only this explicit OPEN may trigger pairing. The firmware authenticates the CCC
        // write at L4; Android handles SMP/passkey UI. Do not retry at weaker security.
        attempt(Step.SUBSCRIBE, Wire.BLE_SUBSCRIBE_FAILED, deadline, () ->
                gatt.setCharacteristicNotification(tx, true) && writeCcc());
        // A successful CCC alone is not enough (an unbonded peer can expose a similar profile).
        // A bond is not a public Android 12–15 API proof of current link security: the firmware
        // independently enforces L4 for CCC, START and every RX write.
        while (device.getBondState() == BluetoothDevice.BOND_BONDING) {
            session.checkActive();
            if (SystemClock.elapsedRealtime() >= deadline) throw new BleSession.Failure(Wire.BLE_TIMEOUT);
            Thread.sleep(100);
        }
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
            throw new BleSession.Failure(Wire.BLE_SECURITY_FAILED);
        }
        attempt(Step.START, Wire.BLE_START_FAILED, stepDeadline(deadline, 5_000),
                () -> writeCharacteristic(start, new byte[]{1}));
    }

    void write(byte[] bytes) throws BleSession.Failure, InterruptedException {
        if (!bonded()) {
            throw new BleSession.Failure(Wire.BLE_SECURITY_FAILED);
        }
        attempt(Step.WRITE, Wire.IO_ERROR, SystemClock.elapsedRealtime() + 5_000,
                () -> writeCharacteristic(rx, bytes));
    }

    boolean bonded() { return device.getBondState() == BluetoothDevice.BOND_BONDED; }

    private static BluetoothGattCharacteristic characteristic(BluetoothGattService service, UUID uuid, int properties)
            throws BleSession.Failure {
        BluetoothGattCharacteristic found = null;
        for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
            if (uuid.equals(characteristic.getUuid())) {
                if (found != null || characteristic.getProperties() != properties) {
                    throw new BleSession.Failure(Wire.BLE_PROFILE_MISMATCH);
                }
                found = characteristic;
            }
        }
        if (found == null) throw new BleSession.Failure(Wire.BLE_PROFILE_MISMATCH);
        return found;
    }

    private boolean writeCcc() {
        byte[] indications = new byte[]{2, 0};
        if (Build.VERSION.SDK_INT >= 33) {
            return gatt.writeDescriptor(ccc, indications) == BluetoothStatusCodes.SUCCESS;
        }
        return ccc.setValue(indications) && gatt.writeDescriptor(ccc);
    }

    private boolean writeCharacteristic(BluetoothGattCharacteristic characteristic, byte[] bytes) {
        if (Build.VERSION.SDK_INT >= 33) {
            return gatt.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                    == BluetoothStatusCodes.SUCCESS;
        }
        characteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        return characteristic.setValue(bytes) && gatt.writeCharacteristic(characteristic);
    }

    private void attempt(Step step, int failure, long deadline, Initiate initiate)
            throws BleSession.Failure, InterruptedException {
        session.checkActive();
        if (SystemClock.elapsedRealtime() >= deadline) throw new BleSession.Failure(Wire.BLE_TIMEOUT);
        synchronized (this) {
            pending = step;
            completed = false;
            if (step == Step.START) acceptingOutput = true; // prompt may precede START's write callback
        }
        if (!initiate.run()) throw new BleSession.Failure(failure);
        synchronized (this) {
            long left;
            while (!completed && !session.isStopping() && (left = deadline - SystemClock.elapsedRealtime()) > 0) {
                wait(left);
            }
            if (session.isStopping()) throw new BleSession.Failure(session.stopCode());
            if (!completed || SystemClock.elapsedRealtime() >= deadline) throw new BleSession.Failure(Wire.BLE_TIMEOUT);
            if (result == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                    || result == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION) {
                throw new BleSession.Failure(Wire.BLE_SECURITY_FAILED);
            }
            if (result != BluetoothGatt.GATT_SUCCESS) throw new BleSession.Failure(failure);
            pending = null;
        }
        session.checkActive();
    }

    private static long stepDeadline(long deadline, long maxMillis) {
        return Math.min(deadline, SystemClock.elapsedRealtime() + maxMillis);
    }

    private synchronized void complete(Step step, int status) {
        if (pending == step && !completed) {
            result = status;
            completed = true;
            notifyAll();
        }
    }

    synchronized void wake() {
        notifyAll();
    }

    @Override public void onConnectionStateChange(BluetoothGatt ignored, int status, int state) {
        if (status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED) {
            complete(Step.CONNECT, status);
        } else if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
            session.abort(Wire.BLE_CONNECT_FAILED, "BLE link disconnected");
        }
    }

    @Override public void onServicesDiscovered(BluetoothGatt ignored, int status) {
        complete(Step.DISCOVER, status);
    }

    @Override public void onDescriptorWrite(BluetoothGatt ignored, BluetoothGattDescriptor descriptor, int status) {
        synchronized (this) {
            if (descriptor == ccc) complete(Step.SUBSCRIBE, status);
        }
    }

    @Override public void onCharacteristicWrite(BluetoothGatt ignored, BluetoothGattCharacteristic item, int status) {
        synchronized (this) {
            if (item == start) complete(Step.START, status);
            if (item == rx) complete(Step.WRITE, status);
        }
    }

    @Override public void onCharacteristicChanged(BluetoothGatt ignored, BluetoothGattCharacteristic item, byte[] bytes) {
        boolean allowed;
        synchronized (this) {
            allowed = item == tx && acceptingOutput;
        }
        if (allowed) session.indication(bytes);
        else session.abort(Wire.BLE_PROFILE_MISMATCH, "Unexpected BLE data before START or from another characteristic");
    }

    @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic item) {
        if (Build.VERSION.SDK_INT < 33) onCharacteristicChanged(gatt, item, item.getValue());
    }

    @Override public void onServiceChanged(BluetoothGatt ignored) {
        session.abort(Wire.BLE_PROFILE_MISMATCH, "BLE service changed during the session");
    }

    @Override public void close() {
        try {
            if (gatt != null) {
                try { gatt.disconnect(); }
                finally { gatt.close(); }
            }
        } finally {
            callbacks.quitSafely();
        }
    }

    private interface Initiate { boolean run(); }
}
