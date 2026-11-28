package io.github.eirawalker.usbserialbridge.termux;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class SerialStream {
    private SerialStream() { }

    static void relay(InputStream stdin, OutputStream stdout, InputStream boardIn,
                      OutputStream boardOut, boolean wake, boolean miniterm) throws IOException, InterruptedException {
        if (wake) {
            boardOut.write('\r');
            boardOut.flush();
        }
        // Independent directions avoid a blocked output pipe starving input. The CLI owner
        // closes the descriptor and exits when either peer reaches EOF or a copy fails.
        ExecutorService workers = Executors.newFixedThreadPool(2, work -> {
            Thread thread = new Thread(work, "usb-serial-relay");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ExecutorCompletionService<Void> result = new ExecutorCompletionService<>(workers);
            result.submit(() -> { copy(stdin, boardOut, miniterm); return null; });
            result.submit(() -> { copy(boardIn, stdout); return null; });
            result.take().get();
        } catch (ExecutionException failure) {
            throw new IOException("Serial relay ended", failure.getCause());
        } finally {
            workers.shutdownNow();
        }
    }

    static void copy(InputStream source, OutputStream sink) throws IOException {
        copy(source, sink, false);
    }

    private static void copy(InputStream source, OutputStream sink, boolean miniterm) throws IOException {
        byte[] buffer = new byte[4096];
        for (int count; (count = source.read(buffer)) != -1; ) {
            if (count == 0) continue;
            if (miniterm) {
                // Termux supplies bytes, not key events. Match pySerial miniterm's LF Enter
                // and POSIX Backspace before writing to the board; never touch board output.
                for (int i = 0; i < count; i++) {
                    if (buffer[i] == '\r') buffer[i] = '\n';
                    else if (buffer[i] == 0x7f) buffer[i] = '\b';
                }
            }
            sink.write(buffer, 0, count);
            sink.flush();
        }
    }
}
