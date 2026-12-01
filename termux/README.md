# Termux client

After installing the trusted Android broker, use Termux Python 3.11+ and the `usb-serial-binder.jar` from the same build. The bootstrap targets the standard `com.termux` package in the same Android profile as the broker. USB does not need Termux:API, root, network access, runtime ADB, or a pairing code. For BLE, the Android Bluetooth stack handles the board's secure pairing.

## One-time setup

Use the Android package manager through your trusted installer to obtain the numeric **UID** (not PID) assigned to the exact package `io.github.eirawalker.usbserialbridge` in the profile containing Termux. Verify the package and installation before writing that UID. Do not use a UID learned from a Binder response. If your installer uses wired ADB, it can query `cmd package list packages -U --user USER_ID io.github.eirawalker.usbserialbridge` and use only the exact package's `uid:` value. This is installation metadata, not a shared secret or a code entered when opening USB.

Run the following in Termux, from a directory containing the repository source and matching build output. `BROKER_APP_UID` is supplied by the trusted setup step above, not hardcoded in the repository.

```sh
(
    set -eu
    : "${BROKER_APP_UID:?trusted installer must supply the broker UID}"
    umask 077
    lib="$HOME/.local/lib/usb-serial"
    mkdir -p "$lib"
    test ! -L "$lib"
    test -O "$lib"
    chmod 0700 "$lib"
    stage=$(mktemp -d "$lib/.install.XXXXXX")
    trap 'rm -rf -- "$stage"' EXIT
    install -m 0400 build/dist/usb-serial-binder.jar "$stage/usb-serial-binder.jar"
    printf '%s\n' "$BROKER_APP_UID" > "$stage/usb-serial.uid"
    { printf '#!%s/bin/python3\n' "$PREFIX"; tail -n +2 termux/usb-serial; } > "$stage/usb-serial"
    chmod 0700 "$stage/usb-serial"
    for name in usb-serial.uid usb-serial-binder.jar usb-serial; do
        mv -fT -- "$stage/$name" "$lib/$name"
    done
)
# First install only:
ln -sT "$HOME/.local/lib/usb-serial/usb-serial" "$PREFIX/bin/usb-serial"
```

Keep all three files in the private Termux directory, not shared storage. Refresh the metadata from the installer after reinstalling the broker or moving profiles. Approve Termux in USB Serial Bridge. For the intended USB device, select **Request USB access** and grant Android's permission, then select **Enable port**. Enabling a port starts the foreground broker service.

## Commands

```sh
usb-serial list
usb-serial doctor
usb-serial open
usb-serial open --device '<name from list>' --port 1 --baud 9600
usb-serial open --miniterm --escape   # interactive LF Enter, direct output, Ctrl+] to exit
usb-serial ble --device '02:A1:B2:C3:D4:E5' --miniterm --escape   # replace with selected BLE address
```

`list` prints one row per port. The `DEVICE` column is the attachment name, not the friendly label; quote it when passing it to `--device` (use `--device='...'` if it begins with `-`). Attachment names can change after unplugging. The port defaults to `0`, and the baud rate defaults to `115200` (`8N1`). Without `--device` the CLI selects the sole attached supported serial device; it refuses to choose among multiple devices.

The attachment name identifies an Android USB host device. It is not a Linux serial tty: the Termux client uses the Binder stream even when Android doesn't give Termux an accessible `/dev/tty*` node.

`doctor` checks whether Termux can reach the broker, which candidate ports Android exposes, and whether any has Android USB permission. It never opens a port, changes permission, or sends bytes. Exit `0` means at least one candidate has Android USB permission; it does not verify that the service is enabled, that a port is free, or that the device responds.

Plain `open` relays raw bytes between stdin/stdout and the descriptor, without a ready byte, line conversion, or command parsing. `--wake` explicitly prepends one carriage return (`0x0d`) after opening. For a scripted request/reply, keep stdin open until the expected reply arrives: either side reaching EOF ends the session.

For a real Termux terminal, `--miniterm` matches the keyboard behavior of pySerial miniterm's direct/LF mode: Enter sends LF (`0x0a`) and Backspace sends BS (`0x08`) even if Termux emits DEL (`0x7f`). A PTY supplies bytes rather than key events, so this also maps literal CR and DEL in pasted input. Received bytes, including ANSI cursor/erase, CR/LF, and UTF-8, are passed through without decoding or local echo. The board edits its own line. Avoid connecting untrusted serial output directly to a terminal.

`--escape` independently makes **Ctrl+]** exit locally instead of sending `0x1d`. Both options require a terminal on stdin. The launcher sets raw mode and restores it on exit; there is no miniterm settings menu. Use plain `open` for literal CR, DEL or Ctrl+] bytes, and press Enter yourself after opening unless you explicitly need `--wake`.

If Android or an OEM stops the background service, reopen USB Serial Bridge, request USB access again if needed, and select **Enable port**. If a fresh service still doesn't answer, check Termux approval and the installed UID. Some builds restrict the hidden `app_process` bootstrap; a regular Android client can use the public provider route instead.

## Zephyr over Bluetooth LE

1. Use a BLE-capable broker and matching Termux launcher and JAR. If you already installed the optional `zephyr-shell` shortcut, update it to the matching version too. Enable Bluetooth, grant the broker **Nearby devices** access, select the exact board address in USB Serial Bridge, and start or resume the broker's foreground service from the app.
2. On the board's USB shell, run `board ble` to arm pairing. Keep that USB console available for the passkey.
3. In Termux, run `zephyr-shell ble --device '<selected MAC address>'` (or `usb-serial ble --miniterm --escape --device '<selected MAC address>'`). If Android prompts for pairing as the session opens, use the passkey shown on the board's USB console, not in the Termux command.

BLE requires an explicit colon-separated MAC address and never falls back to USB. The `zephyr-shell` shortcut uses LF/BS and exits on **Ctrl+]**. Plain `usb-serial ble --device ...` relays bytes exactly, without a wake byte, status prefix, or line conversion; BLE does not accept USB baud, port, or wake options. `list` and `doctor` still check USB only.
