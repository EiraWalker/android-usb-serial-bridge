package io.github.eirawalker.usbserialbridge;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.IntSupplier;

/** One BLE lease, from pre-Binder setup through disconnect and complete I/O cleanup. */
final class BleSession {
    private static final long SETUP_MS = 60_000;
    private static final int MAX_QUEUED = 256;
    private static final String TAG = "BleSerialBridge";

    static final class Failure extends Exception {
        final int code;
        Failure(int code) { this.code = code; }
    }

    private final BleGatt link;
    private final IntSupplier verify;
    private final Runnable released;
    private final long deadline;
    private final ArrayDeque<byte[]> indications = new ArrayDeque<>();
    private ParcelFileDescriptor peer;
    private ParcelFileDescriptor signal; // reliable error/close channel for the remote client
    private ParcelFileDescriptor socket; // independent dup used by the two raw pumps
    private volatile int stopped = Wire.OK;
    private volatile boolean delivered;

    BleSession(Context context, BluetoothDevice device, IntSupplier verify, Runnable released) {
        this.verify = verify;
        this.released = released;
        this.deadline = SystemClock.elapsedRealtime() + SETUP_MS;
        link = new BleGatt(context, device, this);
    }

    BridgeState.OpenResult open() {
        try {
            new Thread(this::run, "client-to-ble").start();
        } catch (RuntimeException | OutOfMemoryError unableToStart) {
            abort(Wire.IO_ERROR, "Could not start BLE worker");
            released.run();
            return new BridgeState.OpenResult(stopped, null);
        }
        try {
            synchronized (this) {
                long left;
                while (peer == null && !isStopping() && (left = deadline - SystemClock.elapsedRealtime()) > 0) {
                    wait(left);
                }
                if (isStopping()) return new BridgeState.OpenResult(stopped, null);
                if (peer != null && SystemClock.elapsedRealtime() < deadline) {
                    ParcelFileDescriptor result = peer;
                    peer = null;
                    delivered = true;
                    return new BridgeState.OpenResult(Wire.OK, result);
                }
            }
            abort(Wire.BLE_TIMEOUT, "BLE setup timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            abort(Wire.IO_ERROR, "BLE open interrupted");
        }
        return new BridgeState.OpenResult(stopped, null);
    }

    boolean isStopping() { return stopped != Wire.OK; }
    int stopCode() { return stopped; }

    void verifyBondIfOpen() {
        if (!delivered || isStopping()) return;
        try {
            if (!link.bonded()) abort(Wire.BLE_SECURITY_FAILED, "BLE bond was removed");
        } catch (SecurityException permissionLost) {
            abort(Wire.NO_PERMISSION, "Android Nearby devices permission was lost");
        }
    }

    void checkActive() throws Failure {
        if (isStopping()) throw new Failure(stopped);
        int status = verify.getAsInt();
        if (status != Wire.OK) throw new Failure(status);
        if (isStopping()) throw new Failure(stopped);
    }

    void indication(byte[] bytes) {
        synchronized (this) {
            if (isStopping()) return;
            if (bytes != null && bytes.length > 0 && bytes.length <= BleGatt.PACKET && indications.size() < MAX_QUEUED) {
                indications.addLast(bytes.clone());
                notifyAll();
                return;
            }
        }
        // Android confirms indications below the application; it cannot defer ATT confirms
        // until the client reads. Bound the spill buffer and fail explicitly, never skip bytes.
        abort(Wire.IO_ERROR, bytes == null || bytes.length == 0 || bytes.length > BleGatt.PACKET
                ? "Invalid BLE indication length" : "BLE output stalled: indication buffer filled");
    }

    void abort(int code, String reason) {
        synchronized (this) {
            if (isStopping()) return;
            stopped = code;
            if (reason != null) Log.w(TAG, reason);
            if (signal != null) {
                try {
                    // Publish the error before shutdown signals EOF. No text enters the data stream.
                    if (reason != null && delivered) signal.closeWithError(reason);
                    else signal.close();
                } catch (IOException | RuntimeException ignored) { }
                signal = null;
            }
            if (socket != null) {
                try { Os.shutdown(socket.getFileDescriptor(), OsConstants.SHUT_RDWR); }
                catch (ErrnoException ignored) { }
            }
            notifyAll();
        }
        link.wake();
    }

    private void run() {
        ParcelFileDescriptor[] pair = null;
        Thread output = null;
        try {
            link.setup(deadline);
            checkActive();
            pair = ParcelFileDescriptor.createReliableSocketPair();
            synchronized (this) {
                if (isStopping()) return;
                signal = pair[0];
                socket = signal.dup();
                output = new Thread(this::sendIndications, "ble-to-client");
                output.start();
                peer = pair[1];
                pair = null; // peer ownership transfers exclusively via open()
                notifyAll();
            }
            pumpInput();
        } catch (Failure failure) {
            abort(failure.code, diagnostic(failure.code));
        } catch (SecurityException permissionLost) {
            abort(Wire.NO_PERMISSION, "Android Nearby devices permission was lost");
        } catch (IOException | ErrnoException | InterruptedException | RuntimeException | OutOfMemoryError failure) {
            abort(Wire.IO_ERROR, "BLE stream or Android Bluetooth operation failed");
        } finally {
            abort(Wire.IO_ERROR, null);
            try { link.close(); }
            catch (RuntimeException ignored) { }
            finally {
                // Revocation/EOF wakes both pumps, but a retry must wait until GATT close and
                // the old raw descriptor are actually done; descriptor numbers can be reused.
                if (output != null) join(output);
                SerialRelay.close(socket);
                SerialRelay.close(peer);
                if (pair != null) {
                    SerialRelay.close(pair[0]);
                    SerialRelay.close(pair[1]);
                }
                released.run();
            }
        }
    }

    private void pumpInput() throws IOException, ErrnoException, Failure, InterruptedException {
        byte[] bytes = new byte[BleGatt.PACKET];
        while (!isStopping()) {
            int count = Os.read(socket.getFileDescriptor(), bytes, 0, bytes.length);
            if (count <= 0 || isStopping()) return;
            link.write(Arrays.copyOf(bytes, count));
        }
    }

    private void sendIndications() {
        try {
            while (!isStopping()) {
                byte[] bytes;
                synchronized (this) {
                    while (!isStopping() && indications.isEmpty()) wait();
                    if (isStopping()) return;
                    bytes = indications.removeFirst();
                }
                for (int offset = 0; offset < bytes.length && !isStopping(); ) {
                    int written = Os.write(socket.getFileDescriptor(), bytes, offset, bytes.length - offset);
                    if (written <= 0) throw new IOException("Short socket write");
                    offset += written;
                }
            }
        } catch (IOException | ErrnoException | InterruptedException | RuntimeException failure) {
            abort(Wire.IO_ERROR, "Could not deliver BLE output to the client");
        }
    }

    static String diagnostic(int code) {
        switch (code) {
            case Wire.BLE_TIMEOUT: return "BLE operation timed out";
            case Wire.BLE_CONNECT_FAILED: return "BLE connection failed";
            case Wire.BLE_PROFILE_MISMATCH: return "BLE shell service does not match the expected GATT profile";
            case Wire.BLE_SUBSCRIBE_FAILED: return "Could not subscribe to BLE indications";
            case Wire.BLE_START_FAILED: return "The board rejected BLE START";
            case Wire.BLE_SECURITY_FAILED: return "BLE passkey pairing or secure attribute access failed";
            case Wire.DENIED: return "Client approval was revoked";
            case Wire.NOT_RUNNING: return "The foreground bridge stopped";
            case Wire.NO_DEVICE: return "The selected BLE board changed";
            case Wire.NO_PERMISSION: return "Bluetooth is off or Nearby devices access was revoked";
            default: return "BLE write or stream failed";
        }
    }

    private static void join(Thread worker) {
        boolean interrupted = false;
        for (;;) {
            try { worker.join(); break; }
            catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
