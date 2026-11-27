package io.github.eirawalker.usbserialbridge.probe;

import android.app.Activity;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.eirawalker.usbserialbridge.Wire;
import io.github.eirawalker.usbserialbridge.example.BridgeClient;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Separate, unprivileged Android UID for broker allowlist and port-leasing acceptance. */
public final class ProbeActivity extends Activity {
    private enum Operation { LIST, OPEN_GRANTED, OPEN_UNGRANTED }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TextView result;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        result = new TextView(this);
        result.setText("No request sent. This application has no USB or network permission.");
        root.addView(button("List ports", Operation.LIST));
        root.addView(button("Open and close sole granted port at 115200 8N1", Operation.OPEN_GRANTED));
        root.addView(button("Test OPEN without USB access", Operation.OPEN_UNGRANTED));
        root.addView(result);
        setContentView(root);
    }

    private Button button(String label, Operation operation) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> {
            button.setEnabled(false);
            result.setText("Waiting for local broker…");
            worker.execute(() -> {
                final String text = test(operation);
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        result.setText(text);
                        button.setEnabled(true);
                    }
                });
            });
        });
        return button;
    }

    private String test(Operation operation) {
        try {
            BridgeClient broker = BridgeClient.connect(this);
            List<BridgeClient.Port> ports = broker.list();
            StringBuilder out = new StringBuilder("LIST OK: ").append(ports.size()).append(" port(s)");
            boolean expectGrant = operation == Operation.OPEN_GRANTED;
            BridgeClient.Port selected = null;
            int matching = 0;
            for (BridgeClient.Port port : ports) {
                out.append('\n').append(String.format(Locale.ROOT, "%04x:%04x port %d granted=%s",
                        port.vendorId, port.productId, port.portIndex, port.granted));
                if (port.granted == expectGrant) {
                    matching++;
                    if (selected == null) selected = port;
                }
            }
            if (operation == Operation.LIST) return out.toString();
            if (expectGrant && matching != 1) {
                return out + "\nOPEN skipped: exactly one granted port required";
            }
            if (selected == null) return out + "\nOPEN skipped: no ungranted port was listed";
            out.append("\nOPEN target: ").append(selected.deviceName).append(" port ").append(selected.portIndex);
            try (ParcelFileDescriptor stream = broker.open(selected, 115200)) {
                if (!expectGrant) return out + "\nOPEN unexpectedly succeeded: descriptor closed without sending bytes";
                if (!stream.getFileDescriptor().valid()) return out + "\nOPEN: invalid descriptor";
            } catch (BridgeClient.BrokerStatus failure) {
                if (!expectGrant && failure.code == Wire.NO_PERMISSION) {
                    return out + "\nOPEN: NO_PERMISSION (expected)";
                }
                if (!expectGrant && failure.code == Wire.NOT_RUNNING) {
                    return out + "\nOPEN: NOT_RUNNING. Enable a different, granted port to test NO_PERMISSION.";
                }
                throw failure;
            }
            return out + "\nOPEN OK: descriptor closed without sending bytes";
        } catch (BridgeClient.BrokerStatus failure) {
            return "Broker status: " + failure.code;
        } catch (Exception failure) {
            return "Request rejected or unavailable: " + failure.getClass().getSimpleName() + ": " + failure.getMessage();
        }
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
