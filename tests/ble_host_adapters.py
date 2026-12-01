"""Minimal Android adapters for the broker host fixture; not kernel Binder/ATT tests."""

BLE_STUBS = {
    'android/Manifest': '''package android;
public class Manifest { public static class permission { public static final String BLUETOOTH_CONNECT = "connect"; } }''',
    'android/content/pm/PackageManager': '''package android.content.pm;
public class PackageManager { public static final int PERMISSION_GRANTED = 0; }''',
    'android/os/SystemClock': '''package android.os;
public class SystemClock {
    public static volatile long advance;
    public static long elapsedRealtime() { return System.nanoTime() / 1000000 + advance; }
}''',
    'android/os/HandlerThread': '''package android.os;
public class HandlerThread {
    public HandlerThread(String name) { }
    public void start() { }
    public Object getLooper() { return this; }
    public void quitSafely() { }
}''',
    'android/os/Handler': '''package android.os;
public class Handler { public Handler(Object looper) { } }''',
    'android/os/ParcelUuid': '''package android.os;
public class ParcelUuid {
    private final java.util.UUID uuid;
    public ParcelUuid(java.util.UUID uuid) { this.uuid = uuid; }
    @Override public boolean equals(Object other) { return other instanceof ParcelUuid && uuid.equals(((ParcelUuid) other).uuid); }
    @Override public int hashCode() { return uuid.hashCode(); }
}''',
    'android/os/Binder': '''package android.os;
public class Binder {
    public static final int FLAG_ONEWAY = 1;
    public static final ThreadLocal<Integer> uid = ThreadLocal.withInitial(() -> 10001);
    public void attachInterface(Object owner, String descriptor) { }
    public static int getCallingUid() { return uid.get(); }
    public static long clearCallingIdentity() { int old = uid.get(); uid.set(1); return old; }
    public static void restoreCallingIdentity(long token) { uid.set((int) token); }
    protected boolean onTransact(int operation, Parcel data, Parcel reply, int flags) throws RemoteException { return false; }
}''',
    'android/os/Parcelable': '''package android.os;
public interface Parcelable { int PARCELABLE_WRITE_RETURN_VALUE = 1; }''',
    'android/os/RemoteException': '''package android.os;
public class RemoteException extends Exception { }''',
    'android/os/Parcel': '''package android.os;
import java.util.ArrayList;
public class Parcel {
    public final ArrayList<Object> entries = new ArrayList<>();
    private int position;
    public void enforceInterface(String token) { if (!token.equals(readString())) throw new SecurityException("token"); }
    public int dataAvail() { return (entries.size() - position) * 4; }
    public void writeNoException() { writeInt(0); }
    public void writeInt(int v) { entries.add(v); }
    public int readInt() { return (Integer) entries.get(position++); }
    public String readString() { return (String) entries.get(position++); }
    public void writeBundle(Bundle data) { entries.add(data); }
}''',
    'android/bluetooth/BluetoothProfile': '''package android.bluetooth;
public class BluetoothProfile { public static final int STATE_CONNECTED = 2, STATE_DISCONNECTED = 0; }''',
    'android/bluetooth/BluetoothStatusCodes': '''package android.bluetooth;
public class BluetoothStatusCodes { public static final int SUCCESS = 0; }''',
    'android/bluetooth/BluetoothManager': '''package android.bluetooth;
public class BluetoothManager {
    public final BluetoothAdapter adapter = new BluetoothAdapter();
    public BluetoothAdapter getAdapter() { return adapter; }
}''',
    'android/bluetooth/BluetoothAdapter': '''package android.bluetooth;
public class BluetoothAdapter {
    public volatile boolean enabled = true;
    public boolean isEnabled() { return enabled; }
}''',
    'android/bluetooth/BluetoothDevice': '''package android.bluetooth;
import android.content.Context;
import android.os.Handler;
public class BluetoothDevice {
    public static final int BOND_NONE = 10, BOND_BONDING = 11, BOND_BONDED = 12, TRANSPORT_LE = 2, PHY_LE_1M_MASK = 1;
    private final String address;
    public volatile int bond = BOND_BONDED;
    public final BluetoothGatt connection;
    public int connects;
    public BluetoothDevice(String address) { this.address = address; connection = new BluetoothGatt(); }
    public String getAddress() { return address; }
    public int getBondState() { return bond; }
    public BluetoothGatt connectGatt(Context context, boolean autoConnect, BluetoothGattCallback cb, int transport, int phy, Handler handler) {
        if (autoConnect || transport != TRANSPORT_LE) throw new AssertionError("non-explicit or non-LE connect");
        connects++;
        connection.connect(cb);
        return connection;
    }
}''',
    'android/bluetooth/BluetoothGattCallback': '''package android.bluetooth;
public abstract class BluetoothGattCallback {
    public void onConnectionStateChange(BluetoothGatt g, int s, int n) { }
    public void onServicesDiscovered(BluetoothGatt g, int s) { }
    public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int s) { }
    public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int s) { }
    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] b) { }
    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) { }
    public void onServiceChanged(BluetoothGatt g) { }
}''',
    'android/bluetooth/BluetoothGattCharacteristic': '''package android.bluetooth;
import java.util.*;
public class BluetoothGattCharacteristic {
    public static final int PROPERTY_WRITE = 8, PROPERTY_INDICATE = 32, PROPERTY_NOTIFY = 16, WRITE_TYPE_DEFAULT = 2;
    public final String name;
    private final UUID uuid;
    public int properties;
    public int writeType;
    public byte[] value;
    public final List<BluetoothGattDescriptor> descriptors = new ArrayList<>();
    public BluetoothGattCharacteristic(String name, UUID uuid, int properties) {
        this.name = name; this.uuid = uuid; this.properties = properties;
    }
    public List<BluetoothGattDescriptor> getDescriptors() { return descriptors; }
    public UUID getUuid() { return uuid; }
    public int getProperties() { return properties; }
    public void setWriteType(int type) { writeType = type; }
    public boolean setValue(byte[] bytes) { value = bytes; return true; }
    public byte[] getValue() { return value; }
}''',
    'android/bluetooth/BluetoothGattDescriptor': '''package android.bluetooth;
import java.util.UUID;
public class BluetoothGattDescriptor {
    private final UUID uuid;
    public byte[] value;
    public BluetoothGattDescriptor(UUID uuid) { this.uuid = uuid; }
    public UUID getUuid() { return uuid; }
    public boolean setValue(byte[] bytes) { value = bytes; return true; }
}''',
    'android/bluetooth/BluetoothGattService': '''package android.bluetooth;
import java.util.*;
public class BluetoothGattService {
    public static final int SERVICE_TYPE_PRIMARY = 0;
    private final UUID uuid;
    public final List<BluetoothGattCharacteristic> characteristics = new ArrayList<>();
    public BluetoothGattService(UUID uuid) { this.uuid = uuid; }
    public UUID getUuid() { return uuid; }
    public int getType() { return SERVICE_TYPE_PRIMARY; }
    public List<BluetoothGattCharacteristic> getCharacteristics() { return characteristics; }
}''',
    'android/bluetooth/BluetoothGatt': '''package android.bluetooth;
import java.util.*;
import java.util.concurrent.*;
public class BluetoothGatt {
    public static final int GATT_SUCCESS = 0, GATT_INSUFFICIENT_AUTHENTICATION = 5, GATT_INSUFFICIENT_ENCRYPTION = 15;
    public final BluetoothGattCharacteristic rx = characteristic("RX", 2, 8), tx = characteristic("TX", 3, 32), start = characteristic("START", 4, 8);
    public final List<String> events = Collections.synchronizedList(new ArrayList<>());
    public final LinkedBlockingQueue<byte[]> writes = new LinkedBlockingQueue<>();
    public final CountDownLatch subscribing = new CountDownLatch(1);
    public final CountDownLatch closed = new CountDownLatch(1);
    public volatile boolean holdCcc, holdWrite, holdStart, holdClose;
    public volatile boolean advanceClock;
    public int connectionStatus, descriptorStatus, startStatus;
    public BluetoothGattCallback callback;
    private final BluetoothGattService service = new BluetoothGattService(uuid(1));
    private final BluetoothGattDescriptor ccc = new BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
    public static final byte[] PROMPT = new byte[]{27, '[', '3', '2', 'm', 0, 'z', 'e', 'p', 'h', 'y', 'r', ':', '~', '$', ' ', (byte)0xff};
    public BluetoothGatt() {
        Collections.addAll(service.characteristics, rx, tx, start);
        tx.descriptors.add(ccc);
    }
    private static UUID uuid(int n) { return UUID.fromString("f47a000" + n + "-9a68-43a9-b55c-1498452a18e9"); }
    private static BluetoothGattCharacteristic characteristic(String name, int n, int p) {
        return new BluetoothGattCharacteristic(name, uuid(n), p);
    }
    public void connect(BluetoothGattCallback cb) {
        callback = cb;
        events.add("connect");
        if (advanceClock) android.os.SystemClock.advance = 61_000;
        cb.onConnectionStateChange(this, connectionStatus, BluetoothProfile.STATE_CONNECTED);
    }
    public boolean discoverServices() {
        events.add("discover"); callback.onServicesDiscovered(this, 0); return true;
    }
    public List<BluetoothGattService> getServices() { return Collections.singletonList(service); }
    public boolean setCharacteristicNotification(BluetoothGattCharacteristic c, boolean value) {
        if (c != tx || !value) throw new AssertionError("not the TX indication endpoint");
        events.add("local-indications"); return true;
    }
    public void completeCcc() { callback.onDescriptorWrite(this, ccc, descriptorStatus); }
    public boolean writeDescriptor(BluetoothGattDescriptor d) { return writeDescriptor(d, d.value) == 0; }
    public int writeDescriptor(BluetoothGattDescriptor d, byte[] bytes) {
        if (d != ccc || !Arrays.equals(bytes, new byte[]{2, 0})) throw new AssertionError("incorrect CCC");
        events.add("CCC"); subscribing.countDown(); if (!holdCcc) completeCcc(); return 0;
    }
    public boolean writeCharacteristic(BluetoothGattCharacteristic c) { return writeCharacteristic(c, c.value, c.writeType) == 0; }
    public int writeCharacteristic(BluetoothGattCharacteristic c, byte[] value, int type) {
        if (type != 2 || value.length == 0 || value.length > 20) throw new AssertionError("wrong ATT write");
        events.add(c.name);
        if (c == start) {
            if (!Arrays.equals(value, new byte[]{1})) throw new AssertionError("wrong START value");
            if (!holdStart) {
                if (startStatus == 0) indication(PROMPT); // deliberately before the START ack
                callback.onCharacteristicWrite(this, c, startStatus);
            }
        } else if (c == rx) {
            writes.add(value.clone());
            if (!holdWrite) writeAck();
        } else throw new AssertionError("wrong write endpoint");
        return 0;
    }
    public void indication(byte[] value) {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            tx.value = value; callback.onCharacteristicChanged(this, tx);
        } else callback.onCharacteristicChanged(this, tx, value);
    }
    public void writeAck() { callback.onCharacteristicWrite(this, rx, 0); }
    public void lost() { callback.onConnectionStateChange(this, 0, BluetoothProfile.STATE_DISCONNECTED); }
    public void disconnect() { events.add("disconnect"); }
    public void close() {
        while (holdClose) {
            try { Thread.sleep(2); } catch (InterruptedException e) { throw new AssertionError(e); }
        }
        events.add("close"); closed.countDown();
    }
}''',
    'android/bluetooth/le/ScanRecord': '''package android.bluetooth.le;
import java.util.List;
import android.os.ParcelUuid;
public class ScanRecord {
    private final List<ParcelUuid> uuids;
    public ScanRecord(List<ParcelUuid> uuids) { this.uuids = uuids; }
    public List<ParcelUuid> getServiceUuids() { return uuids; }
}''',
    'android/bluetooth/le/ScanResult': '''package android.bluetooth.le;
import android.bluetooth.BluetoothDevice;
public class ScanResult {
    private final BluetoothDevice device;
    private final ScanRecord record;
    private final boolean connectable;
    public ScanResult(BluetoothDevice device, ScanRecord record, boolean connectable) {
        this.device = device; this.record = record; this.connectable = connectable;
    }
    public boolean isConnectable() { return connectable; }
    public BluetoothDevice getDevice() { return device; }
    public ScanRecord getScanRecord() { return record; }
}''',
}
