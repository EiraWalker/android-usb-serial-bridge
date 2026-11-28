# Physical acceptance matrix

Host tests do not establish Android Binder, USB authorization or real serial data transfer. Use a real Android USB host, a known-good OTG data cable, and a board or loopback adapter. Record the Android build, VID/PID and driver family for each exercised case. A successful ESP32-S3 test does not make FTDI, CP210x, CH34x or PL2303 hardware tested.

## Independent Android client

Build the opt-in test APK with `python3 build.py --probe-only --sdk "$ANDROID_HOME"`, then sign `build/usb-serial-probe-unsigned.apk` with a local development key. It runs as `io.github.eirawalker.usbserialbridge.probe`, a separate app UID from both broker and Termux. The probe has no USB or network permissions. It can list devices, open/close the sole granted port at 115200 8N1 without sending serial bytes, or request `OPEN` on a listed device that has not been granted to the broker.

| Case | Expected evidence |
| --- | --- |
| Probe not approved | No device list and no serial descriptor. |
| Probe approved, target has no USB permission | Keep the service running with a different granted USB device and attach the target without granting it. Select **Test OPEN without USB access**. Require `OPEN: NO_PERMISSION (expected)`, no descriptor, and no permission prompt. `NOT_RUNNING` alone does not pass this case. |
| Probe approved, port enabled with normal Android consent | `LIST OK` and `OPEN OK` in the probe. |
| Termux holding that port | Probe `OPEN` returns `BUSY`; the original Termux stream still works. |
| Termux releases the port | Probe `OPEN` succeeds; its descriptor closes without writing bytes. |
| Probe revoked while Termux remains approved | Probe requests fail, Termux can still open the port. |

## Termux and board

1. After setup, verify `usb-serial list` reports the current board and port. Start `zephyr-shell usb` (the shortcut for `usb-serial open --miniterm --escape`). It sends no startup bytes. If there is no `zephyr>` prompt, press Enter once and record whether that was necessary. Type `board ping <fresh-test-text>` with an extra last character, erase it using Backspace, and press Enter. Verify that the board redraw renders normally rather than printing ANSI escapes, there's no duplicate local echo, and the exact corresponding `PONG` arrives. Then query `board status`.
2. Verify Ctrl-] exits Termux and the lease is released. Try an immediate reopen; if it returns `BUSY` during cleanup, retry within three seconds on an otherwise idle device and record the observed delay. Record whether the device requires ordinary Android USB permission again after detach/replug. Verify no data goes to a newly attached board through a stale descriptor.
3. Where available, repeat with a hardware TX↔RX serial loopback and send arbitrary bytes including `00`, `ff` and CR. Use plain `usb-serial open` without `--miniterm`, `--wake` or `--escape`, or use a native client, so that key handling does not affect the binary test.
4. Stop the broker; clients must not open a port or trigger USB permission. Resume through the broker app and repeat. Separately report OEM/background or lock-screen limits; do not change system battery policy to manufacture a pass.
