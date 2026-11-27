"""Exercise UsbCatalog's real serial port against a recording USB host, without a device."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SDK = os.environ.get('BRIDGE_TEST_SDK') or os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME')

# Android's public jar is used to compile production sources, not to run them on the JVM.
# These doubles only emulate the USB object view and record claim/release/control side effects.
USB = 'android.hardware.usb'
DOUBLES = {
    USB + '.UsbManager': '''
        public final class UsbManager {
            private final UsbDevice device;
            public UsbManager(UsbDevice device) { this.device = device; }
            public java.util.HashMap<String,UsbDevice> getDeviceList() {
                java.util.HashMap<String,UsbDevice> list = new java.util.HashMap<>();
                list.put(device.getDeviceName(), device);
                return list;
            }
            public boolean hasPermission(UsbDevice device) { return true; }
        }''',
    USB + '.UsbDevice': '''
        public final class UsbDevice {
            private final int vid, pid, cls, sub, protocol;
            private final UsbInterface[] views;
            public UsbDevice(int vid, int pid, int cls, int sub, int protocol, UsbInterface... views) {
                this.vid = vid; this.pid = pid; this.cls = cls; this.sub = sub;
                this.protocol = protocol; this.views = views;
            }
            public int getVendorId() { return vid; }
            public int getProductId() { return pid; }
            public int getDeviceClass() { return cls; }
            public int getDeviceSubclass() { return sub; }
            public int getDeviceProtocol() { return protocol; }
            public String getVersion() { return "1.01"; }
            public String getProductName() { return "Test USB device"; }
            public String getDeviceName() { return "/dev/bus/usb/001/002"; }
            public int getConfigurationCount() { return 1; }
            public UsbConfiguration getConfiguration(int i) { return new UsbConfiguration(); }
            public UsbInterface getInterface(int i) { return views[i]; }
            public int getInterfaceCount() { return views.length; }
        }''',
    USB + '.UsbConfiguration': 'public final class UsbConfiguration { public int getId() { return 1; } }',
    USB + '.UsbInterface': '''
        public final class UsbInterface {
            private final int id, alt, cls, sub, protocol;
            private final UsbEndpoint[] endpoints;
            public UsbInterface(int id, int alt, int cls, int sub, int protocol, UsbEndpoint... endpoints) {
                this.id = id; this.alt = alt; this.cls = cls; this.sub = sub;
                this.protocol = protocol; this.endpoints = endpoints;
            }
            public int getId() { return id; }
            public int getAlternateSetting() { return alt; }
            public int getInterfaceClass() { return cls; }
            public int getInterfaceSubclass() { return sub; }
            public int getInterfaceProtocol() { return protocol; }
            public UsbEndpoint getEndpoint(int i) { return endpoints[i]; }
            public int getEndpointCount() { return endpoints.length; }
        }''',
    USB + '.UsbEndpoint': '''
        public final class UsbEndpoint {
            private final int address, type, size, interval;
            public UsbEndpoint(int address, int type, int size, int interval) {
                this.address = address; this.type = type; this.size = size; this.interval = interval;
            }
            public int getAddress() { return address; }
            public int getDirection() { return address & 0x80; }
            public int getAttributes() { return type; }
            public int getType() { return type & 3; }
            public int getMaxPacketSize() { return size; }
            public int getInterval() { return interval; }
        }''',
    USB + '.UsbDeviceConnection': '''
        public final class UsbDeviceConnection {
            private final byte[] raw;
            public final java.util.List<Integer> claimed = new java.util.ArrayList<>();
            public final java.util.List<Integer> released = new java.util.ArrayList<>();
            public int failClaim = -1;
            public boolean closed;
            public int request = -1, recipient = -1, requestType = -1;
            public byte[] payload;
            public UsbDeviceConnection(byte[] raw) { this.raw = raw; }
            public byte[] getRawDescriptors() { return raw; }
            public boolean claimInterface(UsbInterface view, boolean force) {
                claimed.add(view.getId());
                return view.getId() != failClaim;
            }
            public boolean releaseInterface(UsbInterface view) { return released.add(view.getId()); }
            public int controlTransfer(int type, int req, int value, int index, byte[] data, int len, int timeout) {
                requestType = type; request = req; recipient = index; payload = data;
                return len;
            }
            public void close() { closed = true; }
        }''',
    USB + '.UsbRequest': '''
        public final class UsbRequest {
            public boolean initialize(UsbDeviceConnection c, UsbEndpoint ep) { return true; }
            public boolean cancel() { return true; }
        }''',
    'android.util.Log': '''
        public final class Log {
            public static int d(String tag, String msg) { return 0; }
        }''',
    'android.util.Pair': '''
        public final class Pair<F,S> {
            public final F first;
            public final S second;
            private Pair(F first, S second) { this.first = first; this.second = second; }
            public static <F,S> Pair<F,S> create(F first, S second) { return new Pair<>(first, second); }
            public int hashCode() { return first.hashCode() ^ second.hashCode(); }
            public boolean equals(Object other) {
                if (!(other instanceof Pair)) return false;
                Pair<?,?> pair = (Pair<?,?>) other;
                return first.equals(pair.first) && second.equals(pair.second);
            }
        }''',
}


class CdcAssociation(unittest.TestCase):
    def test_catalog_port_claims_only_an_explicit_association(self):
        if not SDK:
            self.skipTest('set BRIDGE_TEST_SDK to exercise CDC against the SDK')
        sdk = Path(SDK) / 'platforms/android-36/android.jar'
        deps = ROOT / 'build/deps/annotation-jvm.jar'
        upstream = ROOT / 'build/upstream'
        self.assertTrue(sdk.is_file(), f'missing public Android SDK jar: {sdk}')
        self.assertTrue((upstream / 'com/hoho/android/usbserial/driver/CdcAcmSerialDriver.java').is_file()
                        and deps.is_file(), 'run build.py --deps-only to prepare pinned driver sources')
        with tempfile.TemporaryDirectory(prefix='usb-cdc-test-', dir=os.environ.get('BRIDGE_TEST_TMP')) as tmp:
            work = Path(tmp)
            classes = work / 'production'
            host = work / 'host'
            src = ROOT / 'app/src/main/java'
            sources = [*sorted(upstream.rglob('*.java')), *sorted((ROOT / 'common/src/main/java').rglob('*.java')),
                       *sorted(src.rglob('*.java'))]
            argfile = work / 'production.args'
            argfile.write_text('\n'.join(f'"{s.as_posix()}"' for s in sources), encoding='utf-8')
            subprocess.run(['javac', '--release', '8', '-Xlint:-options', '-cp', os.pathsep.join(map(str, [sdk, deps])),
                            '-d', str(classes), '@' + str(argfile)], check=True, timeout=40)
            fixtures = [str(Path(__file__).with_name('test_cdc_fixture.java'))]
            for qualified_name, body in DOUBLES.items():
                package, name = qualified_name.rsplit('.', 1)
                path = work.joinpath(*package.split('.'), name + '.java')
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(f'package {package};\n{body}\n', encoding='utf-8')
                fixtures.append(str(path))
            classpath = os.pathsep.join(map(str, [host, classes, sdk, deps]))
            subprocess.run(['javac', '--release', '8', '-Xlint:-options', '-cp', classpath, '-d', str(host), *fixtures],
                           check=True, timeout=20)
            subprocess.run(['java', '-cp', classpath, 'io.github.eirawalker.usbserialbridge.CdcCatalogFixture'],
                           check=True, timeout=12)


if __name__ == '__main__':
    unittest.main()
