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


MAIN_ACTIVITY_STUBS = {
    'android/Manifest': 'public static class permission { public static final String POST_NOTIFICATIONS = "notify"; }',
    'android/app/Activity extends android.content.Context': '''
        public android.view.View root;
        protected void onCreate(android.os.Bundle saved) { }
        protected void onPostResume() { }
        protected void onPause() { }
        protected void onDestroy() { }
        public android.view.Window getWindow() { return new android.view.Window(); }
        public void setContentView(android.view.View view) { root = view; }
        public void startActivity(android.content.Intent intent) { }
        public void requestPermissions(String[] names, int code) { }
        public void onRequestPermissionsResult(int code, String[] names, int[] results) { }
    ''',
    'android/app/PendingIntent': '''
        public static final int FLAG_IMMUTABLE = 1, FLAG_ONE_SHOT = 2;
        public static PendingIntent getBroadcast(android.content.Context context, int code, android.content.Intent intent, int flags) {
            return new PendingIntent();
        }
        public void cancel() { }
    ''',
    'android/content/Context': '''
        public static final int RECEIVER_NOT_EXPORTED = 4;
        public final android.hardware.usb.UsbManager usb = new android.hardware.usb.UsbManager();
        public final ClipboardManager clipboard = new ClipboardManager();
        public final android.content.pm.PackageManager packages = new android.content.pm.PackageManager();
        public int foregroundRequests;
        public <T> T getSystemService(Class<T> service) { return service.cast(service.isInstance(usb) ? usb : clipboard); }
        public android.content.pm.PackageManager getPackageManager() { return packages; }
        public android.content.res.Resources getResources() { return new android.content.res.Resources(); }
        public String getPackageName() { return "bridge"; }
        public int checkSelfPermission(String name) { return 0; }
        public void registerReceiver(BroadcastReceiver r, IntentFilter f, int flags) { }
        public void registerReceiver(BroadcastReceiver r, IntentFilter f, String permission, Object scheduler) { }
        public void unregisterReceiver(BroadcastReceiver r) { }
        public Object startForegroundService(Intent intent) { foregroundRequests++; return new Object(); }
        public boolean stopService(Intent intent) { return true; }
    ''',
    'android/content/BroadcastReceiver': 'public void onReceive(Context context, Intent intent) { }',
    'android/content/ClipData': '''
        public final String text;
        ClipData(String text) { this.text = text; }
        public static ClipData newPlainText(String label, String text) { return new ClipData(text); }
    ''',
    'android/content/ClipboardManager': '''
        public String text;
        public int copies;
        public void setPrimaryClip(ClipData data) { text = data.text; copies++; }
    ''',
    'android/content/Intent': '''
        public Intent(String action) { }
        public Intent(Context context, Class<?> activity) { }
        public Intent setPackage(String name) { return this; }
        public Intent setData(android.net.Uri data) { return this; }
        public String getAction() { return null; }
        public android.net.Uri getData() { return null; }
    ''',
    'android/content/IntentFilter': 'public IntentFilter(String action) { } public void addDataScheme(String scheme) { }',
    'android/content/pm/PackageManager': '''
        public static final int PERMISSION_GRANTED = 0;
        public boolean termuxInstalled;
        public int getPackageUid(String name, int flags) throws NameNotFoundException {
            if (!name.equals("com.termux") || !termuxInstalled) throw new NameNotFoundException();
            return 12345;
        }
        public static class NameNotFoundException extends Exception { }
    ''',
    'android/content/res/Resources': '''
        public DisplayMetrics getDisplayMetrics() { return new DisplayMetrics(); }
        public static class DisplayMetrics { public float density = 1; }
    ''',
    'android/graphics/Insets': 'public int left, top, right, bottom;',
    'android/graphics/Typeface': 'public static final int BOLD = 1;',
    'android/hardware/usb/UsbManager': '''
        public boolean granted;
        public int requests;
        public boolean hasPermission(UsbDevice device) { return granted; }
        public void requestPermission(UsbDevice device, android.app.PendingIntent callback) { requests++; }
    ''',
    'android/hardware/usb/UsbDevice': '''
        public String getDeviceName() { return "/dev/bus/usb/001/003"; }
    ''',
    'android/net/Uri': 'public static Uri fromParts(String scheme, String part, String fragment) { return new Uri(); }',
    'android/os/Build': 'public static class VERSION { public static int SDK_INT = 36; }',
    'android/os/Bundle': '',
    'android/os/Handler': '''
        public Handler(Looper looper) { }
        public void postDelayed(Runnable task, long delay) { }
        public void removeCallbacks(Runnable task) { }
    ''',
    'android/os/Looper': 'public static Looper getMainLooper() { return new Looper(); }',
    'android/os/SystemClock': 'public static long elapsedRealtime() { return 0; }',
    'android/text/InputType': '''
        public static final int TYPE_CLASS_TEXT = 1, TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 2,
                TYPE_TEXT_FLAG_NO_SUGGESTIONS = 4;
    ''',
    'android/view/View': '''
        public static final int VISIBLE = 0, GONE = 8, ACCESSIBILITY_LIVE_REGION_POLITE = 1;
        public final java.util.List<View> children = new java.util.ArrayList<>();
        public int visibility = VISIBLE;
        public void setPadding(int left, int top, int right, int bottom) { }
        public void setVisibility(int value) { visibility = value; }
        public void setAccessibilityLiveRegion(int value) { }
        public void setAccessibilityHeading(boolean heading) { }
        public void setContentDescription(String text) { }
    ''',
    'android/view/Window': 'public void setDecorFitsSystemWindows(boolean fits) { }',
    'android/view/WindowInsets': '''
        public android.graphics.Insets getInsets(int types) { return new android.graphics.Insets(); }
        public static class Type {
            public static int systemBars() { return 1; }
            public static int displayCutout() { return 2; }
            public static int ime() { return 4; }
        }
    ''',
    'android/widget/Button extends TextView': '''
        public boolean enabled = true;
        public java.util.function.Consumer<android.view.View> click;
        public Button(android.content.Context context) { super(context); }
        public void setAllCaps(boolean allCaps) { }
        public void setFilterTouchesWhenObscured(boolean filter) { }
        public void setOnClickListener(java.util.function.Consumer<android.view.View> callback) { click = callback; }
        public void setEnabled(boolean value) { enabled = value; }
    ''',
    'android/widget/EditText extends TextView': '''
        public EditText(android.content.Context context) { super(context); }
        public void setSingleLine(boolean value) { }
        public void setInputType(int type) { }
        public void setHint(String hint) { }
        public void setSelection(int selection) { }
    ''',
    'android/widget/LinearLayout extends android.view.View': '''
        public static final int VERTICAL = 1;
        public LinearLayout(android.content.Context context) { }
        public void setOrientation(int orientation) { }
        public void setFocusableInTouchMode(boolean focusable) { }
        public void requestFocus() { }
        public void addView(android.view.View view) { children.add(view); }
        public void removeAllViews() { children.clear(); }
    ''',
    'android/widget/ScrollView extends android.view.View': '''
        public ScrollView(android.content.Context context) { }
        public void addView(android.view.View view) { children.add(view); }
        public void setFillViewport(boolean fill) { }
        public void setOnApplyWindowInsetsListener(java.util.function.BiFunction<android.view.View, android.view.WindowInsets, android.view.WindowInsets> fn) { }
    ''',
    'android/widget/TextView extends android.view.View': '''
        private String text = "";
        public TextView(android.content.Context context) { }
        public void setTextSize(int size) { }
        public void setText(String value) { text = value; }
        public CharSequence getText() { return text; }
        public android.graphics.Typeface getTypeface() { return null; }
        public void setTypeface(android.graphics.Typeface face, int style) { }
    ''',
    'android/widget/Toast': '''
        public static final int LENGTH_SHORT = 0;
        public static int shown;
        public static Toast makeText(android.content.Context context, String text, int duration) { return new Toast(); }
        public void show() { shown++; }
    ''',
    PKG.replace('.', '/') + '/AppApprovals': '''
        enum Status { NOT_APPROVED, APPROVED, STALE, REVOCATION_PENDING }
    ''',
    PKG.replace('.', '/') + '/BridgeService': '',
    PKG.replace('.', '/') + '/BleActivity': '',
    PKG.replace('.', '/') + '/UsbCatalog': '''
        static class Port {
            final android.hardware.usb.UsbDevice device = new android.hardware.usb.UsbDevice();
            final String label = "Fixture USB";
            final int index = 2;
            final boolean granted;
            Port(boolean granted) { this.granted = granted; }
            boolean sameAttachment(Port other) { return other != null && device.getDeviceName().equals(other.device.getDeviceName()); }
        }
    ''',
    PKG.replace('.', '/') + '/BridgeState': '''
        static BridgeState current;
        final android.content.Context context;
        boolean attached, enabled, running;
        boolean sharedUidBlocked;
        int approvals;
        AppApprovals.Status termuxStatus = AppApprovals.Status.NOT_APPROVED;
        BridgeState(android.content.Context context) { this.context = context; }
        static BridgeState get(android.content.Context context) { return current = new BridgeState(context); }
        java.util.List<UsbCatalog.Port> ports() { return attached ? java.util.List.of(new UsbCatalog.Port(context.usb.granted)) : java.util.List.of(); }
        boolean isEnabled(UsbCatalog.Port port) { return hasEnabledPorts(); }
        boolean hasEnabledPorts() { return attached && context.usb.granted && enabled; }
        boolean hasEnabledTransport() { return hasEnabledPorts(); }
        String selectedBleAddress() { return null; }
        boolean isRunning() { return running; }
        boolean enable(UsbCatalog.Port port) { return enabled = true; }
        void disable(UsbCatalog.Port port) { enabled = false; }
        void stop() { enabled = false; running = false; }
        AppApprovals.Status approvalStatus(String name) {
            return name.equals("com.termux") ? termuxStatus : AppApprovals.Status.NOT_APPROVED;
        }
        boolean permits(int uid) {
            return uid == 12345 && termuxStatus == AppApprovals.Status.APPROVED && !sharedUidBlocked;
        }
        boolean approve(String name) {
            if (!name.equals("com.termux") || !context.packages.termuxInstalled
                    || termuxStatus == AppApprovals.Status.REVOCATION_PENDING) throw new AssertionError("unexpected approval");
            approvals++;
            termuxStatus = AppApprovals.Status.APPROVED;
            return true;
        }
        boolean revoke(String name) { throw new AssertionError("unexpected revocation"); }
        java.util.List<String> approvalRecords() { return java.util.List.of(); }
    ''',
}

MAIN_ACTIVITY_FIXTURE = '''
import android.os.Build;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

public class Test {
    public static void main(String[] args) {
        if (args.length > 0) Build.VERSION.SDK_INT = Integer.parseInt(args[0]);
        MainActivity activity = new MainActivity();
        activity.onCreate(null);
        activity.onPostResume();
        BridgeState state = BridgeState.current;
        if (args.length > 0) {
            termuxFlow(activity, state);
            return;
        }
        shown(activity, "Connect a USB serial device");
        absent(activity, "Stop bridge");
        absent(activity, "Request USB access");
        state.attached = true;
        click(activity, "Refresh ports");
        shown(activity, "USB access needed");
        absent(activity, "Enable port");
        click(activity, "Request USB access");
        check(activity.usb.requests == 1 && activity.foregroundRequests == 0, "permission must not start the service");
        shown(activity, "Waiting for USB access");
        check(!((Button) shown(activity, "Request USB access")).enabled, "do not request twice");
        activity.usb.granted = true;
        click(activity, "Refresh ports");
        shown(activity, "Port not enabled");
        check(activity.foregroundRequests == 0, "a grant does not start the service");
        click(activity, "Enable port");
        shown(activity, "Bridge starting...");
        absent(activity, "Ready to share");
        absent(activity, "Copy Termux command");
        check(activity.foregroundRequests == 1, "enable requests the service exactly once");
        state.running = true;
        click(activity, "Refresh ports");
        shown(activity, "Ready to share");
        click(activity, "Stop bridge");
        shown(activity, "Port not enabled");
        absent(activity, "Stop bridge");
        check(activity.usb.granted, "stopping does not clear the Android USB grant");
    }

    static void termuxFlow(MainActivity activity, BridgeState state) {
        state.attached = true;
        activity.usb.granted = true;
        click(activity, "Refresh ports");
        absent(activity, "Approve Termux (com.termux)");
        click(activity, "Enable port");
        absent(activity, "Approve Termux (com.termux)");
        state.running = true;
        click(activity, "Refresh ports");
        absent(activity, "Approve Termux (com.termux)");
        absent(activity, "Copy Termux command");
        activity.packages.termuxInstalled = true;
        click(activity, "Refresh ports");
        absent(activity, "Copy Termux command");
        check(state.approvals == 0 && activity.clipboard.copies == 0, "readiness must not approve or copy");
        click(activity, "Approve Termux (com.termux)");
        check(state.approvals == 1 && activity.clipboard.copies == 0, "approval must be explicit and not copy");
        absent(activity, "Approve Termux (com.termux)");
        click(activity, "Copy Termux command");
        check("usb-serial open --device='/dev/bus/usb/001/003' --port 2 --escape".equals(activity.clipboard.text),
                "copy must target the exact attachment and port and not inject a wake byte: " + activity.clipboard.text);
        absent(activity, "Command copied. Paste and run it in Termux.");
        check(Toast.shown == (Build.VERSION.SDK_INT < 33 ? 1 : 0), "Android 13+ already confirms copies");
        Button staleCopy = (Button) shown(activity, "Copy Termux command");
        state.sharedUidBlocked = true;
        staleCopy.click.accept(staleCopy);
        check(activity.clipboard.copies == 1, "do not copy from a stale permission view");
        absent(activity, "Copy Termux command");
        absent(activity, "Approve Termux (com.termux)");
        state.termuxStatus = AppApprovals.Status.REVOCATION_PENDING;
        click(activity, "Refresh ports");
        absent(activity, "Approve Termux (com.termux)");
        state.termuxStatus = AppApprovals.Status.STALE;
        state.sharedUidBlocked = false;
        click(activity, "Refresh ports");
        click(activity, "Approve Termux (com.termux)");
        shown(activity, "Copy Termux command");
        state.attached = false;
        click(activity, "Refresh ports");
        absent(activity, "Copy Termux command");
    }

    static void click(MainActivity activity, String label) {
        Button button = (Button) shown(activity, label);
        check(button.enabled, "disabled: " + label);
        button.click.accept(button);
    }

    static View shown(MainActivity activity, String label) {
        View match = find(activity.root, label);
        check(match != null, "not visible: " + label);
        return match;
    }

    static void absent(MainActivity activity, String label) {
        check(find(activity.root, label) == null, "unexpectedly visible: " + label);
    }

    static View find(View view, String label) {
        if (view.visibility != View.VISIBLE) return null;
        if (view instanceof TextView && label.contentEquals(((TextView) view).getText())) return view;
        for (View child : view.children) {
            View match = find(child, label);
            if (match != null) return match;
        }
        return null;
    }

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
'''


class AndroidUiClient(unittest.TestCase):
    def test_main_activity_guides_explicit_usb_grant_enable_and_stop(self):
        run_java((APP / 'MainActivity.java',), MAIN_ACTIVITY_STUBS, MAIN_ACTIVITY_FIXTURE)

    def test_main_activity_approves_and_copies_termux_command_explicitly_after_promotion(self):
        for api in ('32', '36'):
            with self.subTest(api=api):
                run_java((APP / 'MainActivity.java',), MAIN_ACTIVITY_STUBS, MAIN_ACTIVITY_FIXTURE, api)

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
