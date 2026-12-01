"""Exercise the actual app_process entry point with a host-only Android adapter."""
import os
from pathlib import Path
import subprocess
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = 'io.github.eirawalker.usbserialbridge.termux.TermuxBridge'
UID = '10997'
MAC = '02:A1:B2:C3:D4:E5'
DEVICE = '/dev/bus/usb/001/004'
BYTES = b'\x00\x1b[2K\r\n\x7f\xff'

# The adapter provides only the Android APIs needed by the helper. It checks Parcel
# shape independently, runs the callback's real authentication, and carries a host FD.
ANDROID = {
    'android.app.ActivityManager': 'public static Object getService() { return new IActivityManager(); }',
    'android.app.PendingIntent': 'public static final int FLAG_IMMUTABLE = 1, FLAG_ONE_SHOT = 2;',
    'android.app.IApplicationThread': '',
    'android.content.IIntentReceiver': '',
    'android.content.IIntentSender extends android.os.IInterface': 'public Intent request;',
    'android.app.IActivityManager': '''
        public IIntentSender getIntentSenderWithFeature(int kind, String pkg, String feature, IBinder token,
                String who, int pid, Intent[] requests, String[] resolved, int flags, Bundle options, int user) {
            test.Fixture.require(kind == 1 && pkg.equals("com.termux") && flags == 3 && user == 0);
            test.Fixture.require(requests.length == 1);
            IIntentSender sender = new IIntentSender();
            sender.request = requests[0];
            return sender;
        }
        public int sendIntentSender(IApplicationThread caller, IIntentSender target, IBinder whitelist,
                int code, Intent intent, String type, IIntentReceiver finished, String permission, Bundle options)
                throws Exception {
            test.Fixture.require(caller == null);
            test.Fixture.offer(target.request);
            return 0;
        }
    ''',
    'android.content.Intent': '''
        public static final int FLAG_RECEIVER_FOREGROUND = 0x10000000;
        public Bundle extras;
        public Intent(String action) { test.Fixture.require(action.equals("io.github.eirawalker.usbserialbridge.BRIDGE")); }
        public Intent setClassName(String pkg, String name) {
            test.Fixture.require(pkg.equals("io.github.eirawalker.usbserialbridge") && name.equals(pkg + ".BridgeReceiver"));
            return this;
        }
        public Intent addFlags(int flags) { return this; }
        public void putExtras(Bundle bundle) { extras = bundle; }
    ''',
    'android.os.IInterface': '',
    'android.os.RemoteException extends Exception': '',
    'android.os.Process': 'public static int myUid() { return 10996; } public static int myPid() { return 123; }',
    'android.os.IBinder': '''
        public static final int FIRST_CALL_TRANSACTION = 1, FLAG_ONEWAY = 1;
        public boolean transact(int code, Parcel request, Parcel reply, int flags) throws RemoteException {
            throw new AssertionError("unexpected Binder endpoint");
        }
    ''',
    'android.os.Binder extends IBinder': '''
        public static int callingUid;
        public static int getCallingUid() { return callingUid; }
        @Override public boolean transact(int code, Parcel request, Parcel reply, int flags) {
            return onTransact(code, request, reply, flags);
        }
        protected boolean onTransact(int code, Parcel request, Parcel reply, int flags) { return false; }
    ''',
    'android.os.Bundle': '''
        private final java.util.Map<String,Object> values = new java.util.HashMap<>();
        public void putBinder(String key, IBinder value) { values.put(key, value); }
        public IBinder getBinder(String key) { return (IBinder) values.get(key); }
        public void put(String key, Object value) { values.put(key, value); }
        public String[] getStringArray(String key) { return (String[]) values.get(key); }
        public int[] getIntArray(String key) { return (int[]) values.get(key); }
    ''',
    'android.os.Parcel': '''
        private final java.util.List<Object> items = new java.util.ArrayList<>();
        private int cursor;
        private static final Object NO_EXCEPTION = new Object();
        public static Parcel obtain() { return new Parcel(); }
        public void recycle() { }
        public int dataAvail() { return items.size() - cursor; }
        public void writeInterfaceToken(String token) { append(token); }
        public void enforceInterface(String token) { test.Fixture.require(token.equals(next())); }
        public void writeString(String value) { append(value); }
        public String readString() { return (String) next(); }
        public void writeInt(int value) { append(value); }
        public int readInt() { return (Integer) next(); }
        public void writeNoException() { append(NO_EXCEPTION); }
        public void readException() { test.Fixture.require(next() == NO_EXCEPTION); }
        public IBinder readStrongBinder() { return (IBinder) next(); }
        public Bundle readBundle() { return (Bundle) next(); }
        public void append(Object value) { items.add(value); }
        public Object next() { return items.get(cursor++); }
    ''',
    'android.os.ParcelFileDescriptor implements java.io.Closeable': '''
        public static final ParcelFileDescriptor CREATOR = new ParcelFileDescriptor(null);
        private final java.io.RandomAccessFile file;
        public ParcelFileDescriptor(java.io.RandomAccessFile file) { this.file = file; }
        public ParcelFileDescriptor createFromParcel(Parcel reply) { return (ParcelFileDescriptor) reply.next(); }
        public java.io.FileDescriptor getFileDescriptor() {
            try { return file.getFD(); } catch (java.io.IOException e) { throw new AssertionError(e); }
        }
        public boolean canDetectErrors() { return true; }
        public void checkError() throws java.io.IOException {
            if (System.getProperty("fixture.mode").equals("stream-error")) throw new java.io.IOException("peer failed");
        }
        public void close() throws java.io.IOException { file.close(); }
    ''',
}

FIXTURE = '''
package test;
import android.content.Intent;
import android.os.*;
import java.io.RandomAccessFile;

public final class Fixture {
    private static final String PACKAGE = "io.github.eirawalker.usbserialbridge";
    private static final String ADDRESS = "02:A1:B2:C3:D4:E5";
    private static final String DEVICE = "/dev/bus/usb/001/004";

    public static void require(boolean passed) {
        if (!passed) throw new AssertionError("unexpected Android host adapter call or Parcel field");
    }

    public static void offer(Intent request) throws Exception {
        IBinder callback = request.extras.getBinder("callback");
        require(callback != null);
        Parcel hostile = Parcel.obtain();
        hostile.writeInterfaceToken(PACKAGE + ".IBridgeOffer.v1");
        hostile.append(new IBinder());
        Binder.callingUid = 10998;
        require(!callback.transact(1, hostile, null, 1));
        Parcel trusted = Parcel.obtain();
        trusted.writeInterfaceToken(PACKAGE + ".IBridgeOffer.v1");
        trusted.append(new Endpoint());
        Binder.callingUid = 10997;
        require(callback.transact(1, trusted, null, 1));
    }

    private static final class Endpoint extends IBinder {
        @Override public boolean transact(int code, Parcel request, Parcel reply, int flags) throws RemoteException {
            String operation = System.getProperty("fixture.operation");
            require(flags == 0);
            request.enforceInterface(PACKAGE + ".ISerialBroker.v1");
            if (operation.equals("list") || operation.equals("auto-usb") && code == 1) {
                require(code == 1 && request.dataAvail() == 0);
                Bundle rows = new Bundle();
                rows.put("devices", new String[]{"ESP32-S3"});
                rows.put("names", new String[]{DEVICE});
                rows.put("vid", new int[]{0x303a});
                rows.put("pid", new int[]{0x1001});
                rows.put("ports", new int[]{0});
                rows.put("granted", new int[]{1});
                reply.writeNoException();
                reply.writeInt(0);
                reply.append(rows);
                return true;
            }
            if (operation.equals("ble")) {
                require(code == 3 && ADDRESS.equals(request.readString()));
            } else {
                require(code == 2 && DEVICE.equals(request.readString()));
                require(request.readInt() == 0 && request.readInt() == 115200 && request.readInt() == 8
                        && request.readInt() == 1 && request.readInt() == 0);
            }
            require(request.dataAvail() == 0);
            String mode = System.getProperty("fixture.mode");
            if (mode.equals("unknown")) return false;
            if (mode.equals("remote")) throw new RemoteException();
            int status = mode.equals("trailing") || mode.equals("stream-error") ? 0 : Integer.parseInt(mode);
            reply.writeNoException();
            reply.writeInt(status);
            if (status == 0) {
                try {
                    reply.append(new ParcelFileDescriptor(new RandomAccessFile(System.getProperty("fixture.fd"), "rw")));
                } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                }
            }
            if (mode.equals("trailing")) reply.writeInt(1);
            return true;
        }
    }
}
'''


class TermuxBinder(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        isolated = tempfile.TemporaryDirectory(prefix='termux-binder-test-', dir=os.environ.get('BRIDGE_TEST_TMP'))
        cls.addClassCleanup(isolated.cleanup)
        cls.work = Path(isolated.name)
        cls.classes = cls.work / 'classes'
        cls.classes.mkdir()
        generated = []
        for declaration, members in ANDROID.items():
            fqcn, _, hierarchy = declaration.partition(' ')
            package, _, name = fqcn.rpartition('.')
            path = cls.work / (fqcn.replace('.', '/') + '.java')
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(f'package {package}; import android.os.*; import android.content.*;\n'
                            f'public class {name} {hierarchy} {{ {members} }}', encoding='utf-8')
            generated.append(path)
        fixture = cls.work / 'Fixture.java'
        fixture.write_text(FIXTURE, encoding='utf-8')
        sources = [*ROOT.glob('common/src/main/java/**/*.java'), *ROOT.glob('termux/src/main/java/**/*.java')]
        completed = subprocess.run(['javac', '-encoding', 'UTF-8', '-d', str(cls.classes),
                                    *map(str, sources + generated + [fixture])], capture_output=True, timeout=25)
        if completed.returncode:
            raise AssertionError(completed.stderr.decode(errors='replace'))

    def helper_command(self, operation, mode, args, board):
        return ['java', '-cp', str(self.classes), f'-Dfixture.operation={operation}',
                f'-Dfixture.mode={mode}', f'-Dfixture.fd={board}', MAIN, *args]

    def run_helper(self, operation, mode, args):
        board = self.work / 'board.bin'
        board.write_bytes(BYTES)
        command = self.helper_command(operation, mode, args, board)
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
            try:
                # Keep stdin open so the board FD, not stdin EOF, ends the relay.
                proc.wait(timeout=12)
            finally:
                if proc.poll() is None:
                    proc.kill()
            stdout, stderr = proc.communicate()
            return proc.returncode, stdout, stderr, board.read_bytes()

    def test_ble_uses_selected_address_transaction_and_emits_only_board_bytes(self):
        for flags in ([], ['miniterm']):
            with self.subTest(flags=flags):
                result = self.run_helper('ble', '0', [UID, 'ble', MAC, *flags])
                self.assertEqual(result, (0, BYTES, b'', BYTES))

    def test_ble_keyboard_conversion_is_opt_in(self):
        # Both JVM FileStreams share this fixture file's cursor. Fill it with a
        # distinct byte and leave stdout undrained while TX runs so RX cannot
        # reach EOF first; whatever keyboard bytes are written remain visible.
        board = self.work / 'keyboard.bin'
        keys = b'A\rB\x7fC\x1dD\x00'
        for flags, expected in (([], keys), (['miniterm'], b'A\nB\x08C\x1dD\x00')):
            with self.subTest(flags=flags):
                board.write_bytes(b'~' * (2 * 1024 * 1024))
                command = self.helper_command('ble', '0', [UID, 'ble', MAC, *flags], board)
                with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE) as proc:
                    try:
                        stdin = proc.stdin
                        if stdin is None:
                            self.fail('helper did not get a stdin pipe')
                        stdin.write(keys)
                        stdin.flush()
                        deadline = time.monotonic() + 5
                        while proc.poll() is None and time.monotonic() < deadline:
                            actual = board.read_bytes().strip(b'~')
                            if len(actual) >= len(expected):
                                break
                            time.sleep(0.015)
                        self.assertEqual(board.read_bytes().strip(b'~'), expected)
                        _, stderr = proc.communicate(timeout=5)
                        self.assertEqual((proc.returncode, stderr), (0, b''))
                    finally:
                        if proc.poll() is None:
                            proc.kill()

    def test_usb_and_list_keep_the_legacy_helper_argument_shapes(self):
        status, output, err, _ = self.run_helper('list', '0', [UID, 'list'])
        self.assertEqual((status, err), (0, b''))
        self.assertEqual(output.splitlines()[1], b'/dev/bus/usb/001/004\t0\t303a:1001\tyes\tESP32-S3')
        for operation, device, flags in (('auto-usb', '', []), ('usb', DEVICE, ['miniterm'])):
            with self.subTest(operation=operation):
                self.assertEqual(self.run_helper(operation, '0', [UID, 'open', device, '0', '115200', 'false', *flags]),
                                 (0, BYTES, b'', BYTES))

    def test_old_broker_rejects_ble_with_upgrade_guidance_and_empty_stdout(self):
        status, output, err, board = self.run_helper('ble', 'unknown', [UID, 'ble', MAC])
        self.assertEqual((status, output, board), (1, b'', BYTES))
        self.assertIn(b'does not support BLE', err)
        self.assertIn(b'Update', err)

    def test_ble_peer_error_exits_nonzero_without_putting_status_in_the_stream(self):
        status, output, err, board = self.run_helper('ble', 'stream-error', [UID, 'ble', MAC])
        self.assertEqual((status, output, board), (1, BYTES, BYTES))
        self.assertIn(b'BLE stream error', err)
        self.assertEqual(self.run_helper('usb', 'stream-error', [UID, 'open', DEVICE, '0', '115200', 'false']),
                         (0, BYTES, b'', BYTES))

    def test_helper_rejects_noncanonical_ble_address_before_binder(self):
        status, output, err, _ = self.run_helper('ble', '0', [UID, 'ble', MAC.lower()])
        self.assertEqual((status, output), (1, b''))
        self.assertIn(b'Invalid BLE address', err)

    def test_ble_transport_and_open_status_failures_do_not_emit_data(self):
        for mode, hint in [('remote', b'BLE'), ('1', b'Approve Termux'), ('2', b'foreground service'),
                           ('3', b'selected BLE device'), ('4', b'Nearby devices'), ('5', b'busy'),
                           ('6', b'pairing'), ('7', b'BLE address'), ('8', b'timed out'),
                           ('9', b'could not connect'), ('10', b'shell profile'), ('11', b'notifications'),
                           ('12', b'relay'), ('13', b'pairing'), ('trailing', b'Malformed')]:
            with self.subTest(mode=mode):
                status, output, err, board = self.run_helper('ble', mode, [UID, 'ble', MAC])
                self.assertEqual((status, output, board), (1, b'', BYTES))
                self.assertIn(hint, err)


if __name__ == '__main__':
    unittest.main()
