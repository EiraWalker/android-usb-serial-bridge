package io.github.eirawalker.usbserialbridge.termux;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exercises the real stream implementation on a host JVM, without Binder or USB. */
public final class SerialStreamTest {
    private static final byte[] BINARY = {0, 1, 2, 3, 4, 5, 6, 7, 13, 0x1d, (byte) 0x80, (byte) 0xff};
    private static final byte[] KEYS = {'X', '\b', 'Q', 0x7f, '\r', '\n', 3, 0x1b, '[', '3', '~',
            (byte) 0xe4, (byte) 0xb8, (byte) 0xad};
    private static final byte[] INTERACTIVE = {'X', '\b', 'Q', '\b', '\n', '\n', 3, 0x1b, '[', '3', '~',
            (byte) 0xe4, (byte) 0xb8, (byte) 0xad};
    private static final byte[] DISPLAY = {0x1b, '[', '1', 'D', 0x1b, '[', 'J', '\r', '\n', 0x7f,
            (byte) 0xff, (byte) 0xe4, (byte) 0xb8, (byte) 0xad};

    public static void main(String[] args) throws Exception {
        copiesFirstByteAndAllPayloadBytes();
        fullDuplex(false, false);
        fullDuplex(true, false);
        fullDuplex(false, true);
        fullDuplex(true, true);
        System.out.println("Serial stream: 5 tests passed");
    }

    private static void copiesFirstByteAndAllPayloadBytes() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        SerialStream.copy(new ByteArrayInputStream(BINARY), output);
        require(Arrays.equals(output.toByteArray(), BINARY), "COPY consumed or altered serial bytes");
    }

    private static void fullDuplex(boolean wake, boolean miniterm) throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        CountDownLatch sawBoardBytes = new CountDownLatch(1);
        try (PipedInputStream board = new PipedInputStream(); PipedOutputStream peer = new PipedOutputStream(board)) {
            peer.write(DISPLAY);
            peer.flush();
            // The client does not reach EOF until it has received the board data, so both
            // directions must progress. The peer hasn't sent any protocol/readiness prefix.
            InputStream client = new InputStream() {
                private int offset;
                @Override public int read() throws IOException {
                    if (offset < KEYS.length) return KEYS[offset++] & 0xff;
                    try {
                        if (!sawBoardBytes.await(2, TimeUnit.SECONDS)) throw new IOException("No board bytes");
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IOException(failure);
                    }
                    return -1;
                }
            };
            ByteArrayOutputStream clientOutput = new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] buffer, int offset, int length) {
                    received.write(buffer, offset, length);
                    if (received.size() >= DISPLAY.length) sawBoardBytes.countDown();
                }
            };
            SerialStream.relay(client, clientOutput, board, sent, wake, miniterm);
        }
        require(Arrays.equals(received.toByteArray(), DISPLAY), "RELAY altered board bytes");
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        if (wake) expected.write(13);
        expected.write(miniterm ? INTERACTIVE : KEYS);
        require(Arrays.equals(sent.toByteArray(), expected.toByteArray()), "RELAY changed wake or client bytes");
    }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }
}
