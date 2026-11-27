"""Host regressions; Android UI, Binder and USB still need device acceptance."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
PKG = 'io.github.eirawalker.usbserialbridge'
WIRE = next((ROOT / 'common').rglob('Wire.java'))
APP = ROOT / 'app/src/main/java' / PKG.replace('.', '/')
CLIENT = next((ROOT / 'examples').rglob('BridgeClient.java'))
PROBE = next((ROOT / 'tests/android-probe').rglob('ProbeActivity.java'))

# Minimal Android fixtures for JVM execution of the real Java sources.
CLIENT_STUBS = {
    'android/content/Context': '''
        public android.content.pm.PackageManager getPackageManager() { throw new AssertionError(); }
        public ContentResolver getContentResolver() { throw new AssertionError(); }
    ''',
    'android/content/ContentResolver': '''
        public android.os.Bundle call(android.net.Uri uri, String method, String arg, android.os.Bundle extras) {
            throw new IllegalArgumentException("Unknown authority");
        }
    ''',
    'android/content/pm/PackageManager': '''
        public ProviderInfo resolveContentProvider(String authority, int flags) { throw new AssertionError(); }
    ''',
    'android/content/pm/ProviderInfo': 'public String packageName, authority;',
    'android/net/Uri': 'public static Uri parse(String uri) { return new Uri(); }',
    'android/os/Bundle': '''
        public IBinder getBinder(String key) { throw new AssertionError(); }
        public String[] getStringArray(String key) { throw new AssertionError(); }
        public int[] getIntArray(String key) { throw new AssertionError(); }
    ''',
    'android/os/IBinder': '''
        public boolean transact(int op, Parcel data, Parcel reply, int flags) throws RemoteException {
            throw new AssertionError();
        }
    ''',
    'android/os/Parcel': '''
        public static Parcel obtain() { throw new AssertionError(); }
        public void writeInterfaceToken(String token) { throw new AssertionError(); }
        public Bundle readBundle() { throw new AssertionError(); }
        public int dataAvail() { throw new AssertionError(); }
        public void recycle() { throw new AssertionError(); }
        public void writeString(String value) { throw new AssertionError(); }
        public void writeInt(int value) { throw new AssertionError(); }
        public void readException() { throw new AssertionError(); }
        public int readInt() { throw new AssertionError(); }
    ''',
    'android/os/ParcelFileDescriptor': '''
        public static final ParcelFileDescriptor CREATOR = null;
        public ParcelFileDescriptor createFromParcel(Parcel reply) { throw new AssertionError(); }
        public void close() throws java.io.IOException { throw new AssertionError(); }
    ''',
    'android/os/RemoteException extends Exception': '',
}


def run_java(sources, stubs, body, *args):
    with tempfile.TemporaryDirectory(prefix='bridge-ui-test-', dir=os.environ.get('BRIDGE_TEST_TMP')) as tmp:
        work = Path(tmp)
        generated = []
        for path, members in stubs.items():
            package, name = path.rsplit('/', 1)
            source = work / package / (name.split()[0] + '.java')
            source.parent.mkdir(parents=True, exist_ok=True)
            source.write_text(f'package {package.replace("/", ".")}; public class {name} {{ {members} }}', encoding='utf-8')
            generated.append(source)
        fixture = work / 'Test.java'
        fixture.write_text(f'package {PKG};\n' + body, encoding='utf-8')
        classes = work / 'classes'
        classes.mkdir()
        build = subprocess.run(['javac', '-encoding', 'UTF-8', '-d', str(classes),
                                *map(str, (WIRE, *sources, fixture, *generated))],
                               capture_output=True, text=True, timeout=25)
        if build.returncode:
            raise AssertionError(build.stdout + build.stderr)
        result = subprocess.run(['java', '-cp', str(classes), f'{PKG}.Test', *args],
                                capture_output=True, text=True, timeout=15)
        if result.returncode:
            raise AssertionError(result.stdout + result.stderr)


APPROVAL_STUBS = {
    'android/content/Context': '''
        public static final int MODE_PRIVATE = 0;
        public android.content.pm.PackageManager getPackageManager() { throw new AssertionError(); }
        public SharedPreferences getSharedPreferences(String name, int mode) { throw new AssertionError(); }
    ''',
    'android/content/SharedPreferences': '''
        public final java.util.Map<String, String> disk = new java.util.HashMap<>();
        private final java.util.Map<String, String> memory = new java.util.HashMap<>();
        public boolean fail;
        public java.util.Map<String, ?> getAll() { return new java.util.HashMap<>(disk); }
        public Editor edit() { return new Editor(); }
        public class Editor {
            private String name, value;
            public Editor putString(String name, String value) { this.name = name; this.value = value; return this; }
            public Editor remove(String name) { return putString(name, null); }
            public boolean commit() {
                // Android changes its in-memory view even when the disk write fails.
                if (value == null) memory.remove(name); else memory.put(name, value);
                if (fail) return false;
                disk.clear();
                disk.putAll(memory);
                return true;
            }
        }
    ''',
    'android/content/pm/PackageManager': '''
        public PackageInfo current;
        public PackageInfo getPackageInfo(String name, int flags) throws NameNotFoundException {
            if (current == null || !name.equals(current.packageName)) throw new NameNotFoundException();
            return current;
        }
        public String[] getPackagesForUid(int uid) { return new String[]{current.packageName}; }
        public static class NameNotFoundException extends Exception { }
    ''',
    'android/content/pm/PackageInfo': '''
        public String packageName;
        public long firstInstallTime;
        public ApplicationInfo applicationInfo = new ApplicationInfo();
    ''',
    'android/content/pm/ApplicationInfo': 'public int uid;',
    'android/os/Process': 'public static UserHandle myUserHandle() { return UserHandle.getUserHandleForUid(0); }',
    'android/os/UserHandle': '''
        private static final UserHandle SAME_USER = new UserHandle();
        public static UserHandle getUserHandleForUid(int uid) { return SAME_USER; }
    ''',
}

APPROVAL_FIXTURE = '''
import android.content.*;
import android.content.pm.*;
public class Test {
    private static final String CLIENT = "test.client";
    public static void main(String[] args) throws Exception {
        PackageManager packages = new PackageManager();
        PackageInfo info = new PackageInfo();
        info.packageName = CLIENT;
        info.applicationInfo.uid = 12345;
        info.firstInstallTime = 100;
        packages.current = info;
        SharedPreferences prefs = new SharedPreferences();
        Context context = new Context() {
            public PackageManager getPackageManager() { return packages; }
            public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
        };
        AppApprovals approvals = new AppApprovals(context);
        check(approvals.approve(CLIENT) && approvals.permits(12345), "initial approval");
        if (args.length != 0 && args[0].equals("failed-reapproval")) {
            info.firstInstallTime++;
            prefs.fail = true;
            check(!approvals.approve(CLIENT), "failed reapproval must not report success");
            prefs.fail = false;
            // A later write persists the full Android preferences map, not just its own key.
            prefs.edit().putString("other.package", "12346:100").commit();
            check(!new AppApprovals(context).permits(12345), "failed reapproval was saved by a later write");
            return;
        } else if (args.length != 0) {
            info.firstInstallTime++;
            check(approvals.status(CLIENT) == AppApprovals.Status.STALE, "same-UID reinstall is stale");
            check(!approvals.permits(12345), "reinstall must not inherit authorization");
            check(approvals.approve(CLIENT) && approvals.permits(12345), "explicitly approve the new install");
            check(approvals.status(CLIENT) == AppApprovals.Status.APPROVED, "new approval is current");
            return;
        }
        prefs.fail = true;
        check(!approvals.revoke(CLIENT) && !approvals.permits(12345), "failed revoke must deny immediately");
        check(approvals.names().contains(CLIENT), "failed revoke must remain visible for retry");
        prefs.fail = false;
        check(!approvals.approve(CLIENT), "failed revoke must not be silently undone by approval");
        check(approvals.revoke(CLIENT) && approvals.names().isEmpty(), "successful retry clears the record");
        check(!new AppApprovals(context).permits(12345), "successful retry persists removal");
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
'''

PROBE_STUBS = {
    'android/app/Activity': '''
        public android.widget.LinearLayout root;
        public void onCreate(android.os.Bundle saved) { }
        protected void onDestroy() { }
        public void setContentView(android.widget.LinearLayout root) { this.root = root; }
        public void runOnUiThread(Runnable callback) { callback.run(); }
        public boolean isDestroyed() { return false; }
    ''',
    'android/os/Bundle': '',
    'android/os/ParcelFileDescriptor implements AutoCloseable': '''
        public java.io.FileDescriptor getFileDescriptor() { return java.io.FileDescriptor.in; }
        public void close() { }
    ''',
    'android/widget/LinearLayout': '''
        public static final int VERTICAL = 1;
        public final java.util.List<TextView> children = new java.util.ArrayList<>();
        public LinearLayout(android.app.Activity activity) { }
        public void setOrientation(int orientation) { }
        public void addView(TextView view) { children.add(view); }
    ''',
    'android/widget/TextView': '''
        public final java.util.concurrent.BlockingQueue<String> updates = new java.util.concurrent.LinkedBlockingQueue<>();
        public TextView(android.app.Activity activity) { }
        public void setText(String text) { updates.add(text); }
    ''',
    'android/widget/Button extends TextView': '''
        public java.util.function.Consumer<Button> click;
        public Button(android.app.Activity activity) { super(activity); }
        public void setEnabled(boolean enabled) { }
        public void setOnClickListener(java.util.function.Consumer<Button> click) { this.click = click; }
    ''',
    PKG.replace('.', '/') + '/example/BridgeClient': '''
        private static final Port WITHOUT_GRANT = new Port(false);
        public static BridgeClient connect(android.app.Activity activity) { return new BridgeClient(); }
        public java.util.List<Port> list() { return java.util.List.of(new Port(true), WITHOUT_GRANT, new Port(false)); }
        public android.os.ParcelFileDescriptor open(Port selected, int baud) throws BrokerStatus {
            if (selected != WITHOUT_GRANT || baud != 115200) throw new AssertionError("wrong OPEN target");
            throw new BrokerStatus();
        }
        public static class Port {
            public final String deviceName = "test-attachment";
            public final int vendorId = 0x1234, productId = 0x5678, portIndex = 0;
            public final boolean granted;
            Port(boolean granted) { this.granted = granted; }
        }
        public static class BrokerStatus extends java.io.IOException { public final int code = 4; }
    ''',
}


class AndroidUiClient(unittest.TestCase):
    def test_probe_sends_open_for_a_listed_port_without_usb_grant(self):
        run_java((PROBE,), PROBE_STUBS, '''
import android.widget.*;
import io.github.eirawalker.usbserialbridge.probe.ProbeActivity;
import java.util.concurrent.TimeUnit;
public class Test {
    public static void main(String[] args) throws Exception {
        ProbeActivity activity = new ProbeActivity();
        activity.onCreate(null);
        try {
            Button ungranted = null;
            for (TextView view : activity.root.children) {
                if (view instanceof Button && view.updates.peek().contains("without USB access")) {
                    ungranted = (Button) view;
                }
            }
            if (ungranted == null) throw new AssertionError("no OPEN action for an ungranted port");
            TextView result = activity.root.children.get(activity.root.children.size() - 1);
            ungranted.click.accept(ungranted);
            result.updates.take(); // Initial text.
            result.updates.take(); // Waiting text.
            String completed = result.updates.poll(2, TimeUnit.SECONDS);
            if (completed == null || !completed.contains("NO_PERMISSION (expected)")) {
                throw new AssertionError("did not report the expected denial: " + completed);
            }
        } finally {
            var destroy = ProbeActivity.class.getDeclaredMethod("onDestroy");
            destroy.setAccessible(true);
            destroy.invoke(activity);
        }
    }
}
''')

    def test_failed_revoke_remains_visible_and_denied_until_retry(self):
        run_java((APP / 'AppApprovals.java',), APPROVAL_STUBS, APPROVAL_FIXTURE)

    def test_failed_reapproval_does_not_survive_a_later_write(self):
        run_java((APP / 'AppApprovals.java',), APPROVAL_STUBS, APPROVAL_FIXTURE, 'failed-reapproval')

    def test_stale_installation_can_be_approved_again(self):
        run_java((APP / 'AppApprovals.java',), APPROVAL_STUBS, APPROVAL_FIXTURE, 'reinstall')
        activity = (APP / 'MainActivity.java').read_text(encoding='utf-8')
        self.assertIn('state.approvalStatus(exactPackage)', activity)
        self.assertNotIn('state.approvedPackages().contains(exactPackage)', activity)

    def test_foreground_start_request_is_not_port_ready(self):
        # Host-side wiring check; Android actually promoting or rejecting the service is a device case.
        activity = (APP / 'MainActivity.java').read_text(encoding='utf-8')

        self.assertNotIn('"Port enabled:', activity, 'historical banner can outlive service or attachment')
        self.assertIn('running ? "Port enabled" : "Starting..."', activity)
        service = (APP / 'BridgeService.java').read_text(encoding='utf-8')
        self.assertLess(service.index('startForeground(NOTIFICATION_ID'), service.index('state.foregroundStarted()'))

    def test_ui_identifies_attachment_separately_from_port(self):
        activity = (APP / 'MainActivity.java').read_text(encoding='utf-8')
        self.assertIn('"USB attachment: " + attachment', activity)
        self.assertIn('heading(portsView, "Port " + port.index', activity)

    def test_provider_disappears_after_verified_resolution(self):
        run_java((CLIENT,), CLIENT_STUBS, '''
import android.content.*;
import android.content.pm.*;
import io.github.eirawalker.usbserialbridge.example.BridgeClient;
import java.io.IOException;
public class Test {
    public static void main(String[] args) throws Exception {
        Context context = new Context() {
            public PackageManager getPackageManager() {
                return new PackageManager() {
                    public ProviderInfo resolveContentProvider(String authority, int flags) {
                        ProviderInfo info = new ProviderInfo();
                        info.packageName = Wire.PACKAGE;
                        info.authority = Wire.AUTHORITY;
                        return info;
                    }
                };
            }
            public ContentResolver getContentResolver() { return new ContentResolver(); }
        };
        try {
            BridgeClient.connect(context);
            throw new AssertionError("Missing provider returned a client");
        } catch (IOException failure) {
            if (!(failure.getCause() instanceof IllegalArgumentException)) throw new AssertionError(failure);
        }
    }
}
''')
