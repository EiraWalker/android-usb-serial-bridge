package io.github.eirawalker.usbserialbridge;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbManager;
import android.os.ParcelFileDescriptor;

import com.hoho.android.usbserial.driver.CommonUsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialDriver;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs the unmodified pinned CommonUsbSerialPort over a synthetic USB bulk boundary. */
public final class SerialRelayHostTest {
    private enum CloseCase { IDLE, WRITE_COMPLETES, WRITE_TIMES_OUT }

    private static final class Port extends CommonUsbSerialPort {
        Port() { super(new UsbDevice(), 0); }
        @Override public UsbSerialDriver getDriver() { return null; }
        @Override protected void openInt() {
            BulkConnection usb = (BulkConnection) mConnection;
            mReadEndpoint = usb.input;
            mWriteEndpoint = usb.output;
        }
        @Override protected void closeInt() { }
        @Override public void setParameters(int baud, int data, int stop, int parity) { }
    }

    private static final class BulkConnection extends UsbDeviceConnection {
        final UsbEndpoint input;
        final UsbEndpoint output;
        final BlockingQueue<byte[]> packets = new LinkedBlockingQueue<>();
        final AtomicInteger discarded = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch closing = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final CountDownLatch finishWrite;
        final CountDownLatch finishClose;
        volatile boolean closedDuringIo;
        volatile boolean writeTimedOut;

        BulkConnection(int packetSize) { this(packetSize, false); }

        BulkConnection(int packetSize, boolean gateCleanup) {
            input = new UsbEndpoint(packetSize);
            output = new UsbEndpoint(packetSize);
            finishWrite = new CountDownLatch(gateCleanup ? 1 : 0);
            finishClose = new CountDownLatch(gateCleanup ? 1 : 0);
        }

        @Override public int bulkTransfer(UsbEndpoint ep, byte[] bytes, int length, int timeout) {
            check(timeout > 0, "USB transfer must remain bounded");
            check(closing.getCount() > 0, "USB transfer after close started");
            active.incrementAndGet();
            try {
                if (ep == output) {
                    check(timeout <= 1500, "unbounded USB write budget");
                    writes.incrementAndGet();
                    writing.countDown();
                    writeTimedOut = !waitFor(finishWrite, timeout);
                    return writeTimedOut ? -1 : length;
                }
                check(ep == input && timeout <= 250, "unbounded USB read budget");
                reading.countDown();
                return readPackets(ep, bytes, length, timeout);
            } finally {
                active.decrementAndGet();
            }
        }

        private int readPackets(UsbEndpoint ep, byte[] dest, int length, int timeout) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
            int transferred = 0;
            while (transferred < length) {
                byte[] packet = poll(packets, deadline - System.nanoTime());
                if (packet == null) {
                    // A timed-out multi-packet bulk request consumed packets but returns only -1.
                    discarded.addAndGet(transferred);
                    return -1;
                }
                check(transferred + packet.length <= length, "read capacity below packet size");
                System.arraycopy(packet, 0, dest, transferred, packet.length);
                transferred += packet.length;
                if (packet.length < ep.getMaxPacketSize()) break;
            }
            return transferred;
        }

        @Override public void close() {
            closedDuringIo = active.get() != 0;
            closing.countDown();
            check(waitFor(finishClose, 2000), "fixture did not unblock USB close");
            closed.countDown();
        }
    }

    private static byte[] poll(BlockingQueue<byte[]> packets, long nanos) {
        try {
            return packets.poll(nanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void await(CountDownLatch latch, String message) throws InterruptedException {
        check(latch.await(2, TimeUnit.SECONDS), message);
    }

    private static boolean waitFor(CountDownLatch latch, int ms) {
        try {
            return latch.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static byte[] payload(int length, int salt) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) bytes[i] = (byte) (salt + i);
        return bytes;
    }

    private static void expect(InputStream stream, byte[] expected, BulkConnection usb) throws IOException {
        byte[] received = new byte[expected.length];
        int count = 0;
        try {
            while (count < received.length) {
                int n = stream.read(received, count, received.length - count);
                if (n == -1) break;
                count += n;
            }
        } catch (SocketTimeoutException timeout) {
            throw new AssertionError("received " + count + " of " + expected.length
                    + " raw bytes; USB fixture discarded " + usb.discarded.get(), timeout);
        }
        check(count == expected.length && Arrays.equals(received, expected), "raw bytes changed");
    }

    private static void readsFullPacketFollowedByIdle(int packetSize) throws Exception {
        BulkConnection usb = new BulkConnection(packetSize);
        Port port = new Port();
        port.open(usb);
        ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
        CountDownLatch released = new CountDownLatch(1);
        SerialRelay relay = new SerialRelay(port, pair[0], released::countDown);
        try (ParcelFileDescriptor peer = pair[1]) {
            peer.socket().setSoTimeout(1200);
            InputStream stream = peer.socket().getInputStream();
            byte[] full = payload(packetSize, 0);
            byte[] shortPacket = payload(packetSize - 1, 29);
            usb.packets.add(full);
            check(relay.start(), "relay failed to start");
            // No following packet is queued until the first packet has actually reached the client.
            expect(stream, full, usb);
            usb.packets.add(full);
            usb.packets.add(shortPacket);
            expect(stream, full, usb);
            expect(stream, shortPacket, usb);
            check(usb.discarded.get() == 0, "USB fixture discarded payload");
        } finally {
            relay.cancel();
            await(released, "relay not released after close");
            check(usb.closed.getCount() == 0, "USB still open on release");
        }
    }

    private static BridgeState.OpenResult open(BridgeState state) {
        return state.open(10001, new UsbDevice().getDeviceName(), 0, 115200, 8, 1, 0);
    }

    private static void expectBusy(BridgeState state, String message) {
        BridgeState.OpenResult result = open(state);
        SerialRelay.close(result.peer);
        check(result.code == Wire.BUSY && result.peer == null, message + " (status " + result.code + ")");
    }

    private static BridgeState.OpenResult reopenWithinBudget(BridgeState state) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        BridgeState.OpenResult result = open(state);
        while (result.code == Wire.BUSY && System.nanoTime() < deadline) {
            Thread.sleep(10);
            result = open(state);
        }
        return result;
    }

    private static void closeThenReopen(CloseCase mode) throws Exception {
        boolean inFlight = mode != CloseCase.IDLE;
        BulkConnection first = new BulkConnection(64, inFlight);
        BulkConnection second = new BulkConnection(64);
        AtomicInteger opens = new AtomicInteger();
        UsbManager manager = new UsbManager(() -> opens.incrementAndGet() == 1 ? first : second);
        UsbCatalog.ports = Port::new;
        BridgeState state = BridgeState.get(new Context(manager));
        check(state.enable(state.ports().get(0)), "fixture port not enabled");
        state.foregroundStarted();
        BridgeState.OpenResult result = open(state);
        check(result.code == Wire.OK, "first open failed: " + result.code);
        try (ParcelFileDescriptor peer = result.peer) {
            await(first.reading, "USB reader did not start");
            if (inFlight) {
                peer.socket().getOutputStream().write(0x5a);
                await(first.writing, "USB write did not start");
            }
            // The CLI can exit here. The same serial port cannot be re-leased before drain.
            peer.close();
            if (inFlight) {
                expectBusy(state, "leased while the old USB write was blocked");
                check(opens.get() == 1 && first.closing.getCount() == 1, "USB closed/reopened during write");
                boolean timesOut = mode == CloseCase.WRITE_TIMES_OUT;
                if (!timesOut) first.finishWrite.countDown();
                await(first.closing, "USB cleanup did not start after write stopped");
                check(first.writeTimedOut == timesOut, "incorrect USB write result before close");
                expectBusy(state, "leased while the old USB close was blocked");
                check(opens.get() == 1, "USB re-opened before close completed");
                first.finishClose.countDown();
            }
            BridgeState.OpenResult reopened = reopenWithinBudget(state);
            check(reopened.code == Wire.OK, "lease did not release within retry budget: " + reopened.code);
            try (ParcelFileDescriptor newPeer = reopened.peer) {
                check(opens.get() == 2 && first.closed.getCount() == 0 && !first.closedDuringIo,
                        "lease reopened before previous USB I/O and close completed");
                check(first.writes.get() == (inFlight ? 1 : 0), "unexpected USB write after peer close");
                newPeer.socket().setSoTimeout(1200);
                byte[] response = payload(37, 7);
                second.packets.add(response);
                expect(newPeer.socket().getInputStream(), response, second);
            }
            await(second.closed, "reopened USB session did not close");
        } finally {
            first.finishWrite.countDown();
            first.finishClose.countDown();
            state.stop();
        }
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "read":
                readsFullPacketFollowedByIdle(64);
                readsFullPacketFollowedByIdle(512);
                break;
            case "idle-close": closeThenReopen(CloseCase.IDLE); break;
            case "in-flight-close": closeThenReopen(CloseCase.WRITE_COMPLETES); break;
            case "write-timeout-close": closeThenReopen(CloseCase.WRITE_TIMES_OUT); break;
            default: throw new AssertionError("unknown test: " + args[0]);
        }
    }
}
