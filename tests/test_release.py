import hashlib
import json
import os
from pathlib import Path
import subprocess
import shutil
import tempfile
import unittest
from zipfile import ZipFile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'build' / 'dist'
PACKAGE = 'io.github.eirawalker.usbserialbridge'
ANDROID = '{http://schemas.android.com/apk/res/android}'


class PublicWire(unittest.TestCase):
    def test_termux_stream_preserves_binary_bytes_without_binder(self):
        work = ROOT / 'build' / 'relay-test'
        work.mkdir(parents=True, exist_ok=True)
        client = ROOT / 'termux'
        stream = next((client / 'src/main/java').rglob('SerialStream.java'))
        fixture = client / 'tests/SerialStreamTest.java'
        subprocess.run(['javac', '-d', str(work), str(stream), str(fixture)], check=True, timeout=20)
        subprocess.run(['java', '-cp', str(work), 'io.github.eirawalker.usbserialbridge.termux.SerialStreamTest'],
                       check=True, timeout=12)

    def test_serial_bounds_and_stable_identity(self):
        work = ROOT / 'build' / 'wire-test'
        work.mkdir(parents=True, exist_ok=True)
        fixture = work / 'BridgeContractTest.java'
        fixture.write_text('''import io.github.eirawalker.usbserialbridge.Wire;
public class BridgeContractTest {
  public static void main(String[] args) {
    if (!Wire.validSerial(115200, 8, 1, 0)) throw new AssertionError("8N1");
    if (!Wire.validSerial(50, 5, 3, 4)) throw new AssertionError("min baud, 1.5 stops, space");
    if (!Wire.validSerial(4000000, 8, 2, 3)) throw new AssertionError("max baud, mark");
    if (Wire.validSerial(49, 8, 1, 0) || Wire.validSerial(4000001, 8, 1, 0)
        || Wire.validSerial(9600, 4, 1, 0) || Wire.validSerial(9600, 9, 1, 0)
        || Wire.validSerial(9600, 8, 0, 0) || Wire.validSerial(9600, 8, 4, 0)
        || Wire.validSerial(9600, 8, 1, -1) || Wire.validSerial(9600, 8, 1, 5))
      throw new AssertionError("invalid serial parameters must be rejected");
    if (!"io.github.eirawalker.usbserialbridge.ISerialBroker.v1".equals(Wire.DESCRIPTOR)
        || Wire.LIST != 1 || Wire.OPEN != 2 || Wire.OK != 0 || Wire.DENIED != 1
        || Wire.NO_PERMISSION != 4 || Wire.BUSY != 5 || Wire.BAD_ARGUMENT != 7)
      throw new AssertionError("incompatible Binder v1 wire values");
  }
}
''', encoding='ascii')
        wire = next((ROOT / 'common/src/main/java').rglob('Wire.java'))
        subprocess.run(['javac', '-d', str(work), str(wire), str(fixture)], check=True, timeout=20)
        subprocess.run(['java', '-cp', str(work), 'BridgeContractTest'], check=True, timeout=12)


class AndroidBundle(unittest.TestCase):
    def setUp(self):
        if not (OUT / 'SHA256.json').is_file() and os.environ.get('BRIDGE_REQUIRE_BUILD') != '1':
            self.skipTest('build.py has not produced Android artifacts')

    def test_android_and_termux_artifacts_are_verified_and_separate(self):
        hashes = json.loads((OUT / 'SHA256.json').read_text(encoding='utf-8'))
        self.assertEqual(set(hashes), {'usb-serial-bridge-unsigned.apk', 'usb-serial-binder.jar'})
        for name, expected in hashes.items():
            self.assertEqual(hashlib.sha256((OUT / name).read_bytes()).hexdigest(), expected)
        with ZipFile(OUT / 'usb-serial-bridge-unsigned.apk') as apk:
            self.assertIn('AndroidManifest.xml', apk.namelist())
            self.assertIn('Mike Wakerly', apk.read('META-INF/LICENSE-usb-serial-for-android.txt').decode('utf-8'))
            self.assertIn('MIT License', apk.read('META-INF/LICENSE-android-usb-serial-bridge.txt').decode('utf-8'))
            data = b''.join(apk.read(n) for n in apk.namelist() if n.endswith('.dex'))
            for name in ('CdcAcmSerialDriver', 'FtdiSerialDriver', 'Cp21xxSerialDriver', 'Ch34xSerialDriver', 'ProlificSerialDriver'):
                self.assertIn(name.encode('ascii'), data)
        with ZipFile(OUT / 'usb-serial-binder.jar') as jar:
            self.assertEqual(set(jar.namelist()), {'classes.dex', 'META-INF/LICENSE-android-usb-serial-bridge.txt'})
            self.assertEqual(jar.read('META-INF/LICENSE-android-usb-serial-bridge.txt'), (ROOT / 'LICENSE').read_bytes())
            self.assertTrue(jar.read('classes.dex').startswith(b'dex\n'))
            self.assertNotIn(b'CdcAcmSerialDriver', jar.read('classes.dex'))

    def test_manifest_uses_local_binder_not_network_permission(self):
        manifest = ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()
        self.assertEqual(manifest.get('package'), PACKAGE)
        permissions = {p.get(ANDROID + 'name') for p in manifest.findall('uses-permission')}
        self.assertNotIn('android.permission.INTERNET', permissions)
        self.assertIn('android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE', permissions)
        app = manifest.find('application')
        if app is None:
            self.fail('Android manifest application missing')
        provider = [node for node in app.findall('provider') if node.get(ANDROID + 'authorities') == PACKAGE + '.bridge']
        self.assertEqual(len(provider), 1)
        self.assertEqual(provider[0].get(ANDROID + 'exported'), 'true')
        services = app.findall('service')
        self.assertTrue(services)
        self.assertTrue(all(node.get(ANDROID + 'exported') == 'false' for node in services))


class CleanBuild(unittest.TestCase):
    @unittest.skipUnless(os.environ.get('BRIDGE_TEST_SDK'), 'set BRIDGE_TEST_SDK to exercise clean SDK builds')
    def test_standalone_modes_require_no_existing_build_directory(self):
        import sys
        build = ROOT / 'build'
        build.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(prefix='clean-build-test-', dir=build) as isolated:
            for flag, artifact in (
                ('--clients-only', 'build/work/termux.jar'),
                ('--probe-only', 'build/usb-serial-probe-unsigned.apk'),
            ):
                with self.subTest(mode=flag):
                    root = Path(isolated) / flag.removeprefix('--')
                    root.mkdir()
                    for path in ('common', 'examples', 'termux', 'tests/android-probe'):
                        shutil.copytree(ROOT / path, root / path, ignore=shutil.ignore_patterns('__pycache__'))
                    for path in ('LICENSE', 'build.py'):
                        shutil.copy2(ROOT / path, root / path)
                    self.assertFalse((root / 'build').exists())
                    result = subprocess.run([sys.executable, str(root / 'build.py'), flag,
                                             '--sdk', os.environ['BRIDGE_TEST_SDK']],
                                            capture_output=True, text=True, timeout=65)
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    with ZipFile(root / artifact) as built:
                        self.assertTrue(built.read('classes.dex').startswith(b'dex\n'))


if __name__ == '__main__':
    unittest.main()
