package io.github.eirawalker.usbserialbridge;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import com.hoho.android.usbserial.driver.UsbSerialPort;

import java.io.Closeable;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/** Takes ownership of the serial port and broker end of one raw duplex stream. */
final class SerialRelay {
    private static final int READ_TIMEOUT_MS = 250;
    private static final int WRITE_TIMEOUT_MS = 1500;
    private final UsbSerialPort port;
    private final ParcelFileDescriptor socket;
    private final Runnable released;
    private final AtomicInteger workers = new AtomicInteger(2);
    private volatile boolean stopping;

    SerialRelay(UsbSerialPort port, ParcelFileDescriptor socket, Runnable released) {
        this.port = port;
        this.socket = socket;
        this.released = released;
    }

    boolean start() {
        int started = 0;
        try {
            new Thread(() -> run(this::usbToClient), "serial-to-client").start();
            started++;
            new Thread(() -> run(this::clientToUsb), "client-to-serial").start();
            return true;
        } catch (RuntimeException | OutOfMemoryError unableToStart) {
            cancel();
            for (int i = started; i < 2; i++) workerDone();
            return false;
        }
    }

    synchronized void cancel() {
        if (stopping) return;
        stopping = true;
        try {
            // Wake both socket directions, even if a client holds a duplicate or has stopped reading.
            Os.shutdown(socket.getFileDescriptor(), OsConstants.SHUT_RDWR);
        } catch (ErrnoException ignored) { }
    }

    private void run(Pump pump) {
        try {
            pump.transfer();
        } catch (IOException | ErrnoException | RuntimeException disconnected) {
            // Either side can terminate the stream. Never write status or exception text to it.
        } finally {
            cancel();
            workerDone();
        }
    }

    private void workerDone() {
        if (workers.decrementAndGet() != 0) return;
        // Do not close/reuse the descriptor or the USB interface while the other worker is still in I/O.
        // The peer can close before this point; the lease stays held until cleanup finishes.
        try {
            close(socket);
            close(port);
        } finally {
            released.run();
        }
    }

    private void usbToClient() throws IOException, ErrnoException {
        // The pinned driver uses a synchronous bulk transfer for timed reads. A multi-packet
        // transfer can receive full packets, time out waiting for another, and return no bytes.
        // One endpoint packet completes the transfer without waiting for a following packet.
        // Keep the finite timeout so an idle reader exits without closing USB under the writer.
        byte[] bytes = new byte[port.getReadEndpoint().getMaxPacketSize()];
        while (!stopping) {
            int length = port.read(bytes, READ_TIMEOUT_MS);
            for (int offset = 0; offset < length && !stopping; ) {
                int written = Os.write(socket.getFileDescriptor(), bytes, offset, length - offset);
                if (written <= 0) return;
                offset += written;
            }
        }
    }

    private void clientToUsb() throws IOException, ErrnoException {
        byte[] bytes = new byte[4096];
        while (!stopping) {
            int length = Os.read(socket.getFileDescriptor(), bytes, 0, bytes.length);
            if (length <= 0) return;
            if (!stopping) port.write(bytes, length, WRITE_TIMEOUT_MS);
        }
    }

    static void close(Closeable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (IOException | RuntimeException ignored) { }
    }

    @FunctionalInterface
    private interface Pump {
        void transfer() throws IOException, ErrnoException;
    }
}
