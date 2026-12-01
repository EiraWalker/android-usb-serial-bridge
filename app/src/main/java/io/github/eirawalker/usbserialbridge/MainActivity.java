package io.github.eirawalker.usbserialbridge;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class MainActivity extends Activity {
    private static final String USB_CALLBACK =
            "io.github.eirawalker.usbserialbridge.USB_PERMISSION_RESULT";
    private static final String USB_CALLBACK_PERMISSION =
            "io.github.eirawalker.usbserialbridge.permission.USB_PERMISSION_CALLBACK";
    private static final String CALLBACK_SCHEME = "usb-serial-bridge";
    private static final String TERMUX = "com.termux";
    private static final int NOTIFICATION_REQUEST = 1;
    private static final long REFRESH_MS = 1_000;
    private static final long USB_REQUEST_TIMEOUT_MS = 120_000;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private BridgeState state;
    private UsbManager usbManager;
    private boolean resumed;
    private UsbRequest pending;
    private UsbCatalog.Port startingPort;
    private List<PortRow> renderedPorts;
    private boolean renderedRequestPending;
    private boolean renderedStarting;
    private TermuxStep renderedTermuxStep;
    private TextView bridgeStatus;
    private TextView nextStep;
    private TextView message;
    private Button approveTermuxButton;
    private Button stopButton;
    private Button notificationsButton;
    private LinearLayout portsView;
    private LinearLayout approvalsView;
    private EditText packageInput;

    private final BroadcastReceiver usbCallback = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (pending == null || !USB_CALLBACK.equals(intent.getAction())
                    || !pending.id.equals(intent.getData())) {
                return;
            }
            // No callback extras are trusted or needed. This is only a wake-up for a fresh check.
            pending.returned = true;
            refreshPorts();
        }
    };

    private final Runnable refreshTick = new Runnable() {
        @Override
        public void run() {
            if (resumed) {
                refreshPorts();
                mainHandler.postDelayed(this, REFRESH_MS);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        state = BridgeState.get(this);
        usbManager = getSystemService(UsbManager.class);
        buildUi();
        IntentFilter filter = new IntentFilter(USB_CALLBACK);
        filter.addDataScheme(CALLBACK_SCHEME);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbCallback, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbCallback, filter, USB_CALLBACK_PERMISSION, null);
        }
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        resumed = true;
        refreshApprovals();
        refreshNotifications();
        refreshTick.run();
    }

    @Override
    protected void onPause() {
        resumed = false;
        mainHandler.removeCallbacks(refreshTick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        clearUsbRequest();
        unregisterReceiver(usbCallback);
        super.onDestroy();
    }

    @SuppressWarnings("deprecation") // API 31-34 need an explicit opt-in to edge-to-edge.
    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        scroll.setOnApplyWindowInsetsListener((view, windowInsets) -> {
            Insets safe = windowInsets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return windowInsets;
        });
        LinearLayout content = column();
        content.setPadding(dp(20), dp(16), dp(20), dp(20));
        content.setFocusableInTouchMode(true);
        scroll.addView(content);
        setContentView(scroll);

        heading(content, "USB Serial Bridge", 26, 0);
        bridgeStatus = heading(content, "", 20, 6);
        bridgeStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        nextStep = text(content, "", 15);
        message = text(content, "", 15);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        message.setVisibility(View.GONE);
        approveTermuxButton = action(content, "Approve Termux (" + TERMUX + ")", () -> approvePackage(TERMUX));
        approveTermuxButton.setVisibility(View.GONE);

        heading(content, "USB serial ports", 20, 14);
        portsView = column();
        content.addView(portsView);
        stopButton = action(content, "Stop bridge", this::stopBridge);
        stopButton.setVisibility(View.GONE);
        action(content, "Refresh ports", this::refreshPorts);
        action(content, "Zephyr BLE shell setup", () -> {
            if (resumed) startActivity(new Intent(this, BleActivity.class));
        });

        heading(content, "Approved client apps", 20, 14);
        text(content, "Android USB or Nearby devices access does not approve a client app. Approve an installed app by its exact"
                + " package name. If apps share an Android UID, each must be approved before any can connect.", 15);
        packageInput = new EditText(this);
        packageInput.setSingleLine(true);
        packageInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        packageInput.setHint("Exact package name (e.g. com.termux)");
        content.addView(packageInput);
        action(content, "Fill in Termux package", () -> {
            packageInput.setText(TERMUX);
            packageInput.setSelection(TERMUX.length());
        });
        action(content, "Approve package", () -> {
            if (approvePackage(packageInput.getText().toString())) packageInput.setText("");
        });
        approvalsView = column();
        content.addView(approvalsView);
        text(content, "An approved app can copy or pass an open serial-stream file descriptor to"
                + " another app. The bridge cannot restrict who uses a copy while the stream is"
                + " open. Stop the bridge, disable BLE sharing, or unplug an active USB device to end its stream.", 15);

        if (Build.VERSION.SDK_INT >= 33) {
            notificationsButton = action(content, "Allow bridge notifications (optional)", () -> {
                if (resumed) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                            NOTIFICATION_REQUEST);
                }
            });
        }
        content.requestFocus();
    }

    private void refreshPorts() {
        if (!resumed) {
            return;
        }
        List<UsbCatalog.Port> ports = new ArrayList<>(state.ports());
        ports.sort(Comparator.comparing((UsbCatalog.Port port) -> port.device.getDeviceName())
                .thenComparingInt(port -> port.index));
        checkPendingRequest(ports);
        boolean running = state.isRunning();
        boolean selected = state.hasEnabledPorts();
        boolean starting = selected && !running;
        if (startingPort != null) {
            boolean enabled = state.isEnabled(startingPort);
            if (!enabled) {
                showMessage("The bridge did not stay running for this port. Check the attachment and retry if needed.");
            }
            if (running || !enabled) {
                startingPort = null;
            }
        }
        boolean waiting = pending != null;
        boolean bleSelected = state.selectedBleAddress() != null;
        TermuxStep termux = running && selected && !waiting ? termuxStep() : TermuxStep.HIDDEN;
        updateBridgeStatus(ports, running, selected, termux);
        approveTermuxButton.setVisibility(termux == TermuxStep.APPROVE
                || (bleSelected && running && termuxStep() == TermuxStep.APPROVE) ? View.VISIBLE : View.GONE);
        stopButton.setVisibility(running || selected || bleSelected ? View.VISIBLE : View.GONE);

        List<PortRow> rows = new ArrayList<>(ports.size());
        for (UsbCatalog.Port port : ports) {
            rows.add(new PortRow(port, state.isEnabled(port)));
        }
        if (waiting == renderedRequestPending && starting == renderedStarting && termux == renderedTermuxStep
                && sameRows(renderedPorts, rows)) {
            return;
        }
        renderedPorts = rows;
        renderedRequestPending = waiting;
        renderedStarting = starting;
        renderedTermuxStep = termux;
        portsView.removeAllViews();
        String previousAttachment = null;
        for (PortRow row : rows) {
            UsbCatalog.Port port = row.port;
            String attachment = port.device.getDeviceName();
            if (!attachment.equals(previousAttachment)) {
                previousAttachment = attachment;
                heading(portsView, port.label, 16, 10);
                text(portsView, "USB attachment: " + attachment, 15);
                text(portsView, port.granted ? "USB access granted" : "USB access not granted", 15);
                if (!port.granted) {
                    Button grant = action(portsView, "Request USB access", () -> requestUsbAccess(port));
                    grant.setContentDescription("Request USB access for " + port.label + " at " + attachment);
                    grant.setEnabled(!waiting && usbManager != null);
                }
            }
            heading(portsView, "Port " + port.index, 15, 6);
            text(portsView, !row.enabled ? "Port disabled" : running ? "Port enabled" : "Starting...", 15);
            if (running && row.enabled && port.granted && termux == TermuxStep.COPY) {
                Button copy = action(portsView, "Copy Termux command", () -> copyTermuxCommand(port));
                copy.setContentDescription("Copy Termux command for " + portName(port));
            }
            if (row.enabled || port.granted) {
                String label = row.enabled ? "Disable port" : "Enable port";
                Button toggle = action(portsView, label, row.enabled ? () -> disablePort(port) : () -> enablePort(port));
                toggle.setContentDescription(label + " " + port.index + " of " + port.label + " at " + attachment);
                toggle.setEnabled(!starting);
            }
        }
    }

    private void updateBridgeStatus(List<UsbCatalog.Port> ports, boolean running, boolean selected, TermuxStep termux) {
        String status;
        String step;
        if (ports.isEmpty()) {
            status = "Connect a USB serial device";
            step = "Use a data-capable cable or USB host adapter. Only supported serial ports appear below.";
        } else if (pending != null) {
            status = "Waiting for USB access";
            step = "Respond to Android's USB permission dialog. This grants access to the bridge, not to client apps.";
        } else if (selected && !running) {
            status = "Bridge starting...";
            step = "Wait for the port to be ready before connecting from a client app.";
        } else if (selected) {
            status = "Ready to share";
            step = termux.guidance;
        } else if (ports.stream().anyMatch(port -> port.granted)) {
            status = "Port not enabled";
            step = "Tap Enable port on the port you want to share.";
        } else {
            status = "USB access needed";
            step = "Tap Request USB access on the device you want to share.";
        }
        if (!status.contentEquals(bridgeStatus.getText())) bridgeStatus.setText(status);
        if (!step.contentEquals(nextStep.getText())) nextStep.setText(step);
    }

    private TermuxStep termuxStep() {
        int uid;
        try {
            uid = getPackageManager().getPackageUid(TERMUX, 0);
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return TermuxStep.INSTALL;
        }
        switch (state.approvalStatus(TERMUX)) {
            case APPROVED:
                return state.permits(uid) ? TermuxStep.COPY : TermuxStep.UID_BLOCKED;
            case REVOCATION_PENDING:
                return TermuxStep.RETRY_REVOCATION;
            default:
                return TermuxStep.APPROVE;
        }
    }

    private void copyTermuxCommand(UsbCatalog.Port shownPort) {
        if (!resumed) return;
        UsbCatalog.Port port = findPort(state.ports(), shownPort);
        if (port == null || !port.granted || !state.isRunning() || !state.isEnabled(port)
                || termuxStep() != TermuxStep.COPY) {
            showMessage("The port or Termux approval changed. Check the current status and try again.");
            refreshPorts();
            return;
        }
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            showMessage("Clipboard unavailable. In Termux, run usb-serial list to find the port.");
            return;
        }
        String attachment = port.device.getDeviceName().replace("'", "'\\''");
        String command = "usb-serial open --device='" + attachment + "' --port " + port.index + " --escape";
        clipboard.setPrimaryClip(ClipData.newPlainText("Termux serial command", command));
        message.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, "Termux command copied", Toast.LENGTH_SHORT).show();
        }
    }

    private void requestUsbAccess(UsbCatalog.Port shownPort) {
        if (!resumed || pending != null || usbManager == null) {
            return;
        }
        UsbCatalog.Port port = findPort(state.ports(), shownPort);
        if (port == null) {
            showMessage("The USB attachment changed. Choose a current port.");
        } else if (usbManager.hasPermission(port.device)) {
            showMessage("USB access is already granted. Choose Enable port to share it.");
        } else {
            Uri id = Uri.fromParts(CALLBACK_SCHEME, UUID.randomUUID().toString(), null);
            PendingIntent callback = PendingIntent.getBroadcast(this, 0,
                    new Intent(USB_CALLBACK).setPackage(getPackageName()).setData(id),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
            pending = new UsbRequest(port, id, callback);
            try {
                usbManager.requestPermission(port.device, callback);
                message.setVisibility(View.GONE);
            } catch (RuntimeException e) {
                clearUsbRequest();
                showMessage("Android could not request USB access. Reconnect the device and retry.");
            }
        }
        refreshPorts();
    }

    private void checkPendingRequest(List<UsbCatalog.Port> ports) {
        if (pending == null) {
            return;
        }
        UsbCatalog.Port current = findPort(ports, pending.port);
        if (current == null) {
            clearUsbRequest();
            showMessage("The USB attachment changed before permission could be checked.");
        } else if (usbManager.hasPermission(current.device)) {
            clearUsbRequest();
        } else if (pending.returned) {
            clearUsbRequest();
            showMessage("USB access was not granted. You can request it again.");
        } else if (SystemClock.elapsedRealtime() - pending.startedAt >= USB_REQUEST_TIMEOUT_MS) {
            clearUsbRequest();
            showMessage("No USB grant yet. You can request USB access again.");
        }
    }

    private void clearUsbRequest() {
        if (pending != null) {
            pending.callback.cancel();
            pending = null;
        }
    }

    private void enablePort(UsbCatalog.Port shownPort) {
        if (!resumed || (!state.isRunning() && state.hasEnabledPorts())) {
            return;
        }
        UsbCatalog.Port port = findPort(state.ports(), shownPort);
        if (port == null || usbManager == null || !usbManager.hasPermission(port.device)) {
            showMessage("The attachment changed or USB access is no longer granted.");
        } else if (!state.isEnabled(port)) {
            if (!state.enable(port)) {
                showMessage("Could not enable the port. Check the attachment and USB grant.");
            } else if (state.isRunning()) {
                message.setVisibility(View.GONE);
            } else {
                boolean requested;
                try {
                    requested = startForegroundService(serviceIntent()) != null;
                } catch (RuntimeException e) {
                    requested = false;
                }
                if (requested) {
                    startingPort = port;
                    message.setVisibility(View.GONE);
                } else {
                    state.disable(port);
                    showMessage("Could not start the bridge; the port was not enabled.");
                }
            }
        }
        refreshPorts();
    }

    private void disablePort(UsbCatalog.Port shownPort) {
        if (!resumed) {
            return;
        }
        UsbCatalog.Port port = findPort(state.ports(), shownPort);
        if (port == null) {
            showMessage("That USB attachment is no longer available.");
        } else {
            state.disable(port);
            if (!state.hasEnabledTransport()) {
                state.stop();
                stopService(serviceIntent());
            }
            showMessage("Port disabled: " + portName(port));
        }
        refreshPorts();
    }

    private void stopBridge() {
        if (!resumed) {
            return;
        }
        startingPort = null;
        state.stop();
        stopService(serviceIntent());
        showMessage("Bridge stopped. Android's USB grants and Bluetooth bonds are separate.");
        refreshPorts();
    }

    private Intent serviceIntent() {
        return new Intent(this, BridgeService.class);
    }

    private static String portName(UsbCatalog.Port port) {
        return port.label + " / port " + port.index + " at " + port.device.getDeviceName();
    }

    private boolean approvePackage(String exactPackage) {
        if (!resumed) {
            return false;
        }
        AppApprovals.Status status = state.approvalStatus(exactPackage);
        boolean approved = false;
        if (exactPackage.isEmpty()) {
            showMessage("Enter the exact package name of an installed app.");
        } else if (status == AppApprovals.Status.APPROVED) {
            showMessage("Package is already approved: " + exactPackage);
        } else if (status == AppApprovals.Status.REVOCATION_PENDING) {
            showMessage("Retry revocation before approving: " + exactPackage);
        } else if (state.approve(exactPackage)) {
            approved = true;
            showMessage("Approved: " + exactPackage);
        } else {
            showMessage("Could not approve that package. Check its exact name and installation.");
        }
        refreshApprovals();
        refreshPorts();
        return approved;
    }

    private void refreshApprovals() {
        List<String> approvals = state.approvalRecords();
        approvalsView.removeAllViews();
        if (approvals.isEmpty()) {
            text(approvalsView, "No client apps approved.", 15);
        }
        for (String exactPackage : approvals) {
            heading(approvalsView, exactPackage, 16, 8);
            AppApprovals.Status status = state.approvalStatus(exactPackage);
            if (status == AppApprovals.Status.STALE) {
                text(approvalsView, "Not approved for the current installation. Approve again after installing.", 15);
            } else if (status == AppApprovals.Status.REVOCATION_PENDING) {
                text(approvalsView, "Access blocked for now. Retry to save the revocation so it survives a restart.", 15);
            }
            String label = status == AppApprovals.Status.REVOCATION_PENDING ? "Retry revocation" : "Revoke approval";
            Button revoke = action(approvalsView, label, () -> {
                if (resumed) {
                    showMessage(state.revoke(exactPackage) ? "Revoked: " + exactPackage
                            : "Could not save revocation. Retry: " + exactPackage);
                    refreshApprovals();
                    refreshPorts();
                }
            });
            revoke.setContentDescription(label + " for " + exactPackage);
        }
    }

    private void refreshNotifications() {
        if (notificationsButton != null) {
            notificationsButton.setVisibility(checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED ? View.GONE : View.VISIBLE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == NOTIFICATION_REQUEST) {
            refreshNotifications();
        }
    }

    private void showMessage(String value) {
        message.setText(value);
        message.setVisibility(View.VISIBLE);
    }

    private static UsbCatalog.Port findPort(List<UsbCatalog.Port> ports, UsbCatalog.Port target) {
        for (UsbCatalog.Port port : ports) {
            if (port.index == target.index && target.sameAttachment(port)) {
                return port;
            }
        }
        return null;
    }

    private static boolean sameRows(List<PortRow> previous, List<PortRow> next) {
        if (previous == null || previous.size() != next.size()) {
            return false;
        }
        for (int i = 0; i < next.size(); i++) {
            PortRow before = previous.get(i);
            PortRow after = next.get(i);
            if (before.enabled != after.enabled || before.port.granted != after.port.granted
                    || before.port.index != after.port.index
                    || !before.port.sameAttachment(after.port)
                    || !Objects.equals(before.port.label, after.port.label)) {
                return false;
            }
        }
        return true;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView text(LinearLayout parent, String value, int size) {
        TextView view = new TextView(this);
        view.setTextSize(size);
        view.setText(value);
        parent.addView(view);
        return view;
    }

    private TextView heading(LinearLayout parent, String value, int size, int topMargin) {
        TextView view = text(parent, value, size);
        view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        view.setPadding(0, dp(topMargin), 0, dp(4));
        view.setAccessibilityHeading(true);
        return view;
    }

    private Button action(LinearLayout parent, String label, Runnable onClick) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setFilterTouchesWhenObscured(true);
        button.setOnClickListener(view -> onClick.run());
        parent.addView(button);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private enum TermuxStep {
        HIDDEN(""),
        INSTALL("Other approved apps can connect. To use Termux, install com.termux and set up the usb-serial client."),
        APPROVE("Approve Termux to let it connect. Only approve apps you trust to use and share an open serial stream."),
        RETRY_REVOCATION("Finish revoking Termux under Approved client apps before approving it again."),
        UID_BLOCKED("Termux cannot connect yet. Review approvals for all apps sharing its Android UID."),
        COPY("With the usb-serial client set up, copy the command for your port and run it in Termux. Ctrl+] exits.");

        final String guidance;

        TermuxStep(String guidance) {
            this.guidance = guidance;
        }
    }

    private static final class PortRow {
        final UsbCatalog.Port port;
        final boolean enabled;

        PortRow(UsbCatalog.Port port, boolean enabled) {
            this.port = port;
            this.enabled = enabled;
        }
    }

    private static final class UsbRequest {
        final UsbCatalog.Port port;
        final Uri id;
        final PendingIntent callback;
        final long startedAt = SystemClock.elapsedRealtime();
        boolean returned;

        UsbRequest(UsbCatalog.Port port, Uri id, PendingIntent callback) {
            this.port = port;
            this.id = id;
            this.callback = callback;
        }
    }
}
