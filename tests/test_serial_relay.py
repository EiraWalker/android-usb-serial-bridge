"""Host regression: real relay and pinned driver, simulated Android USB and FD APIs."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from zipfile import ZipFile

from ble_host_adapters import BLE_STUBS

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'io.github.eirawalker.usbserialbridge'
JAVA_PACKAGE = Path(*PACKAGE.split('.'))
PIN = 'e1018ab31c118b7d2e15fc7c2e9c5b19f33eb1f1'
DRIVER_HASH = 'fd41a5212dc6927bede0af0f5f817c4478c9f9230f5f3b7eaf2663b5b32e83c3'

# Minimal host adapters. They do not run the Android kernel, USB host stack or Binder.
STUBS = {
    'android/hardware/usb/UsbDevice': '''package android.hardware.usb;
public class UsbDevice {
    public String getDeviceName() { return "relay-fixture"; }
    public int getDeviceId() { return 1; }
    public int getVendorId() { return 0x1234; }
    public int getProductId() { return 0x5678; }
}''',
    'android/hardware/usb/UsbEndpoint': '''package android.hardware.usb;
public class UsbEndpoint {
    private final int packetSize;
    public UsbEndpoint(int packetSize) { this.packetSize = packetSize; }
    public int getMaxPacketSize() { return packetSize; }
}''',
    'android/hardware/usb/UsbDeviceConnection': '''package android.hardware.usb;
public abstract class UsbDeviceConnection {
    public abstract int bulkTransfer(UsbEndpoint ep, byte[] buffer, int length, int timeout);
    public abstract void close();
    public int controlTransfer(int type, int request, int value, int index, byte[] buffer,
                               int length, int timeout) { return length; }
    public UsbRequest requestWait() { throw new AssertionError("unbounded requestWait"); }
    public String getSerial() { return null; }
}''',
    'android/hardware/usb/UsbManager': '''package android.hardware.usb;
import java.util.function.Supplier;
public class UsbManager {
    public static final String EXTRA_DEVICE = "device";
    public static final String ACTION_USB_DEVICE_ATTACHED = "attached";
    public static final String ACTION_USB_DEVICE_DETACHED = "detached";
    private final Supplier<UsbDeviceConnection> next;
    public UsbManager(Supplier<UsbDeviceConnection> next) { this.next = next; }
    public UsbDeviceConnection openDevice(UsbDevice device) { return next.get(); }
}''',
    'android/hardware/usb/UsbRequest': '''package android.hardware.usb;
import java.nio.ByteBuffer;
public class UsbRequest {
    public boolean initialize(UsbDeviceConnection conn, UsbEndpoint ep) { return true; }
    public boolean cancel() { return true; }
    public boolean queue(ByteBuffer buf, int size) { throw new AssertionError("unbounded queue"); }
}''',
    'android/os/Build': '''package android.os;
public class Build {
    public static class VERSION { public static int SDK_INT = 31; }
    public static class VERSION_CODES { public static final int P = 28; }
}''',
    'android/os/Bundle': '''package android.os;
public class Bundle {
    public void putStringArray(String key, String[] values) { }
    public void putIntArray(String key, int[] values) { }
}''',
    'android/content/Context': '''package android.content;
import android.hardware.usb.UsbManager;
public class Context {
    public static final int RECEIVER_NOT_EXPORTED = 4;
    private final UsbManager usb;
    public final android.bluetooth.BluetoothManager bluetooth = new android.bluetooth.BluetoothManager();
    public volatile boolean nearby = true;
    public Context(UsbManager usb) { this.usb = usb; }
    public Context getApplicationContext() { return this; }
    public <T> T getSystemService(Class<T> kind) { return kind.cast(kind.isInstance(bluetooth) ? bluetooth : usb); }
    public int checkSelfPermission(String permission) { return nearby ? 0 : -1; }
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) { return null; }
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, int flags) { return null; }
}''',
    'android/content/BroadcastReceiver': '''package android.content;
public abstract class BroadcastReceiver { public abstract void onReceive(Context c, Intent i); }''',
    'android/content/Intent': '''package android.content;
public class Intent {
    public <T> T getParcelableExtra(String key) { return null; }
    public <T> T getParcelableExtra(String key, Class<T> type) { return null; }
}''',
    'android/content/IntentFilter': '''package android.content;
public class IntentFilter {
    public IntentFilter() { }
    public IntentFilter(String action) { }
    public void addAction(String action) { }
}''',
    'android/util/Log': '''package android.util;
public class Log {
    public static int d(String tag, String text) { return 0; }
    public static int w(String tag, String text) { return 0; }
}''',
    'androidx/annotation/IntDef': '''package androidx.annotation;
public @interface IntDef { long[] value() default {}; }''',
    'android/system/ErrnoException': '''package android.system;
public class ErrnoException extends Exception {
    public ErrnoException(Throwable cause) { super(cause); }
}''',
    'android/system/OsConstants': '''package android.system;
public class OsConstants { public static final int SHUT_RDWR = 2; }''',
    'android/os/ParcelFileDescriptor': '''package android.os;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
public class ParcelFileDescriptor implements Closeable {
    private static final ConcurrentHashMap<FileDescriptor, Socket> SOCKETS = new ConcurrentHashMap<>();
    private final FileDescriptor fd = new FileDescriptor();
    private final Socket socket;
    private final AtomicInteger references;
    private final AtomicReference<String> localError, peerError;
    private boolean closed;
    private ParcelFileDescriptor(Socket socket, AtomicInteger references,
                                 AtomicReference<String> localError, AtomicReference<String> peerError) {
        this.socket = socket; this.references = references; this.localError = localError; this.peerError = peerError;
        references.incrementAndGet(); SOCKETS.put(fd, socket);
    }
    public FileDescriptor getFileDescriptor() { return fd; }
    public Socket socket() { return socket; }
    public static Socket lookup(FileDescriptor fd) { return SOCKETS.get(fd); }
    public ParcelFileDescriptor dup() { return new ParcelFileDescriptor(socket, references, null, null); }
    public void writeToParcel(Parcel reply, int flags) {
        reply.entries.add(new ParcelFileDescriptor(socket, references, localError, peerError));
    }
    public static ParcelFileDescriptor[] createSocketPair() throws IOException {
        return pair(false);
    }
    public static ParcelFileDescriptor[] createReliableSocketPair() throws IOException {
        return pair(true);
    }
    private static ParcelFileDescriptor[] pair(boolean reliable) throws IOException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket listener = new ServerSocket(0, 1, loopback)) {
            Socket peer = new Socket(loopback, listener.getLocalPort());
            try {
                AtomicReference<String> local = reliable ? new AtomicReference<>() : null;
                AtomicReference<String> remote = reliable ? new AtomicReference<>() : null;
                return new ParcelFileDescriptor[]{new ParcelFileDescriptor(listener.accept(), new AtomicInteger(), local, remote),
                                                  new ParcelFileDescriptor(peer, new AtomicInteger(), remote, local)};
            } catch (IOException failure) {
                peer.close();
                throw failure;
            }
        }
    }
    public void checkError() throws IOException {
        if (peerError != null && peerError.get() != null) throw new IOException(peerError.get());
    }
    public void closeWithError(String error) throws IOException { localError.set(error); close(); }
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        SOCKETS.remove(fd);
        if (references.decrementAndGet() == 0) socket.close();
    }
}''',
    'android/system/Os': '''package android.system;
import android.os.ParcelFileDescriptor;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.Socket;
public class Os {
    public static volatile boolean stallWrite;
    public static void shutdown(FileDescriptor fd, int how) throws ErrnoException {
        Socket s = ParcelFileDescriptor.lookup(fd);
        try { s.shutdownInput(); s.shutdownOutput(); }
        catch (IOException failure) { throw new ErrnoException(failure); }
    }
    public static int read(FileDescriptor fd, byte[] bytes, int off, int len) throws IOException {
        return ParcelFileDescriptor.lookup(fd).getInputStream().read(bytes, off, len);
    }
    public static int write(FileDescriptor fd, byte[] bytes, int off, int len) throws IOException, ErrnoException {
        while (stallWrite) {
            try { Thread.sleep(2); }
            catch (InterruptedException interrupted) { throw new IOException(interrupted); }
        }
        int written = Math.min(13, len); // Also exercise partial writes to the client.
        ParcelFileDescriptor.lookup(fd).getOutputStream().write(bytes, off, written);
        return written;
    }
}''',
    f'{JAVA_PACKAGE.as_posix()}/AppApprovals': f'''package {PACKAGE};
import android.content.Context;
import java.util.Collections;
import java.util.List;
final class AppApprovals {{
    static final class Status {{ }}
    private boolean revoked;
    AppApprovals(Context context) {{ }}
    boolean permits(int uid) {{ return uid == 10001 && !revoked; }}
    List<String> names() {{ return Collections.emptyList(); }}
    Status status(String name) {{ throw new AssertionError("approval status is outside relay coverage"); }}
    boolean approve(String name) {{ return false; }}
    boolean revoke(String name) {{ revoked = true; return true; }}
}}''',
    f'{JAVA_PACKAGE.as_posix()}/UsbCatalog': f'''package {PACKAGE};
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
final class UsbCatalog {{
    static Supplier<UsbSerialPort> ports;
    UsbCatalog(UsbManager manager) {{ }}
    List<Port> snapshot() {{ return ports == null ? Collections.emptyList() : Collections.singletonList(new Port(ports.get())); }}
    void invalidate(String device) {{ }}
    static final class Port {{
        final UsbDevice device;
        final UsbSerialPort serial;
        final String label = "fixture";
        final int index = 0;
        final boolean granted = true;
        Port(UsbSerialPort serial) {{ this.serial = serial; this.device = serial.getDevice(); }}
        String key() {{ return device.getDeviceName() + ":" + index; }}
        boolean sameAttachment(Port other) {{ return other != null && key().equals(other.key()); }}
    }}
}}''',
}


class SerialRelayHost(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        archive = ROOT / 'build/deps/mik3y.zip'
        if not archive.is_file() and os.environ.get('BRIDGE_REQUIRE_BUILD') != '1':
            raise unittest.SkipTest('pinned driver archive missing; prepare build dependencies first')
        if hashlib.sha256(archive.read_bytes()).hexdigest() != DRIVER_HASH:
            raise AssertionError('pinned driver archive SHA-256 mismatch')
        work = Path(cls.enterClassContext(tempfile.TemporaryDirectory(prefix='serial-relay-')))
        sources = []
        for name, source in (STUBS | BLE_STUBS).items():
            path = work / (name + '.java')
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(source, encoding='ascii')
            sources.append(path)
        upstream = f'usb-serial-for-android-{PIN}/usbSerialForAndroid/src/main/java/com/hoho/android/usbserial'
        with ZipFile(archive) as z:
            for name in ('driver/CommonUsbSerialPort', 'driver/UsbSerialPort', 'driver/UsbSerialDriver',
                         'driver/SerialTimeoutException', 'util/MonotonicClock'):
                path = work / (name.rsplit('/', 1)[-1] + '.java')
                path.write_bytes(z.read(f'{upstream}/{name}.java'))
                sources.append(path)
        app = ROOT / 'app/src/main/java' / JAVA_PACKAGE
        sources.extend((app / 'SerialRelay.java', app / 'BridgeState.java', app / 'BridgeBinder.java',
                        ROOT / 'common/src/main/java' / JAVA_PACKAGE / 'Wire.java',
                        ROOT / 'tests/SerialRelayHostTest.java', ROOT / 'tests/BleSessionHostTest.java',
                        app / 'BleSession.java', app / 'BleGatt.java', app / 'BleTarget.java'))
        cls.classes = work / 'classes'
        cls.classes.mkdir()
        # Use an argfile to avoid Windows command-length limits on long temporary paths.
        args = work / 'sources.txt'
        args.write_text('\n'.join(f'"{path.as_posix()}"' for path in sources), encoding='utf-8')
        subprocess.run(['javac', '--release', '8', '-Xlint:-options', '-d', str(cls.classes),
                        '@' + str(args)], check=True, timeout=25)

    def run_case(self, name):
        subprocess.run(['java', '-cp', str(self.classes), PACKAGE + '.SerialRelayHostTest', name],
                       check=True, timeout=10)

    def test_full_usb_packet_followed_by_idle_is_not_discarded(self):
        self.run_case('read')

    def test_closed_idle_peer_releases_lease_after_reader_exits(self):
        self.run_case('idle-close')

    def test_close_holds_lease_until_usb_write_and_cleanup_finish(self):
        self.run_case('in-flight-close')

    def test_close_recovers_when_in_flight_write_times_out(self):
        self.run_case('write-timeout-close')

    def run_ble(self, name):
        subprocess.run(['java', '-cp', str(self.classes), PACKAGE + '.BleSessionHostTest', name],
                       check=True, timeout=10)

    def test_ble_binder_gates_and_exact_profile_then_raw_duplex(self):
        self.run_ble('stream-31')
        self.run_ble('stream-36')

    def test_ble_failed_setup_returns_status_without_fd_or_writes(self):
        for problem in ('connect', 'profile', 'subscribe', 'security', 'unbonded', 'start', 'timeout', 'revoked'):
            with self.subTest(problem=problem):
                self.run_ble(problem)

    def test_ble_bad_indication_explicitly_fails_after_open(self):
        self.run_ble('bad-indication')
        self.run_ble('stalled-output')


if __name__ == '__main__':
    unittest.main()
