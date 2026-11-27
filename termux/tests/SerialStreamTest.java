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

    public static void main(String[] args) throws Exception {
        copiesFirstByteAndAllPayloadBytes();
        fullDuplexWithOptionalWake(false);
        fullDuplexWithOptionalWake(true);
        System.out.println("Serial stream: 3 tests passed");
    }

    private static void copiesFirstByteAndAllPayloadBytes() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        SerialStream.copy(new ByteArrayInputStream(BINARY), output);
        require(Arrays.equals(output.toByteArray(), BINARY), "COPY consumed or altered serial bytes");
    }

    private static void fullDuplexWithOptionalWake(boolean wake) throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        CountDownLatch sawBoardBytes = new CountDownLatch(1);
        try (PipedInputStream board = new PipedInputStream(); PipedOutputStream peer = new PipedOutputStream(board)) {
            peer.write(BINARY);
            peer.flush();
            // The client does not reach EOF until it has received the board data, so both
            // directions must progress. The peer hasn't sent any protocol/readiness prefix.
            InputStream client = new InputStream() {
                private int offset;
                @Override public int read() throws IOException {
                    if (offset < BINARY.length) return BINARY[offset++] & 0xff;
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
                    if (received.size() >= BINARY.length) sawBoardBytes.countDown();
                }
            };
            SerialStream.relay(client, clientOutput, board, sent, wake);
        }
        require(Arrays.equals(received.toByteArray(), BINARY), "RELAY altered board bytes");
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        if (wake) expected.write(13);
        expected.write(BINARY);
        require(Arrays.equals(sent.toByteArray(), expected.toByteArray()), "RELAY changed wake or client bytes");
    }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }
}
