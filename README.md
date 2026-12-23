# Android USB Serial Bridge

A local Android USB host broker for Termux and other Android apps, with an optional Zephyr BLE GATT transport. It hands an authorized client a raw byte stream; it does not interpret shell commands. No root, runtime ADB, Wi-Fi, TCP listener, pairing code, or PIN is needed for USB.

## Device and client model

- USB support uses the pinned `usb-serial-for-android` driver prober: CDC ACM, FTDI, CP210x, CH34x, and PL2303. The broker validates CDC interface associations before opening them. A host regression covers interface selection for the ESP32-S3 `303a:1001` Serial/JTAG layout without claiming its JTAG interface. This is not a claim of Android hardware acceptance for that board or for every listed driver family. See the [physical acceptance matrix](tests/android-probe/README.md).
- Android owns the USB permission and may revoke it when a board is disconnected. Open the broker, select/authorize the serial port and keep its foreground service active. Approve clients by package from the broker UI. There is no user-facing pairing or verification code.
- A serial port is an exclusive byte stream. Several apps can be approved, but a second client on the same port receives `BUSY` rather than interleaving command bytes with someone else's session. Other free ports can be opened independently.
- Detach, broker stop, permission loss, or client close ends the stream. After Android or the OEM stops the service, resume from the app. This project does not disable battery policy, bypass the install UI, or auto-grant USB permission.

## Build

Use Python 3.11+, a JDK with `javac`, and Android SDK platform 36 / Build Tools 36.0.0. For example, after installing Android's command-line tools:

```sh
sdkmanager 'platforms;android-36' 'build-tools;36.0.0'
python3 build.py --sdk "$ANDROID_HOME"
```

`build/dist/` contains an aligned **unsigned** APK and the Termux Binder JAR; sign the APK using Android `apksigner` and a local development keystore before installation. Do not commit your keystore or publish personal device configuration. The dependency archive and compile-only annotations are SHA-256 pinned. `--driver` and `--annotation` accept identical local artifacts for offline builds. The upstream serial-driver MIT notice is included in the APK.

## Termux

Install the client files described under `termux/`. After starting the Android broker and granting USB permission, use:

```sh
usb-serial list
usb-serial open --baud 115200
```

For interactive use like `pyserial-miniterm … --filter direct --eol LF`, run `usb-serial open --miniterm --escape`. Enter sends LF, Backspace sends BS, and the terminal renders the board's ANSI sequences without local echo. Ctrl+] exits locally. If more than one device is attached, select the exact device name and port index from `list` with `--device` and `--port`. Plain `usb-serial open` remains byte-exact.

To make Zephyr USB a one-command shortcut, install the optional wrapper from the checkout into an unused path in Termux:

```sh
test ! -e "$PREFIX/bin/zephyr-shell" && install -m 0700 integrations/zephyr/zephyr-shell "$PREFIX/bin/zephyr-shell"
zephyr-shell        # USB; zephyr-shell usb is equivalent
zephyr-shell list   # show candidate USB serial ports
zephyr-shell doctor # check USB setup without sending data
zephyr-shell ble --device '<address shown on the board>'
```

On USB the shortcut selects the interactive mode above. It sends no startup bytes; press Enter if the board is waiting for input, or use `zephyr-shell usb --wake` if the board specifically expects a startup CR. `zephyr-shell wifi` is optional: it runs a separately installed and configured `zephyr-lan` executable. This repository does not provide that LAN client or manage its credentials. The wrapper never switches transports on its own.

BLE requires the matching Zephyr firmware and Android Nearby devices permission. On the board, arm BLE over native USB with `board ble`; select its displayed address in the app's **Zephyr BLE shell** screen. The Termux command starts the connection and Android asks for the passkey shown over USB. The firmware requires authenticated LE Secure Connections; older Android public APIs do not independently attest the current link's L4 security. This is not Classic Bluetooth SPP, nor a generic unencrypted BLE UART. See [the BLE wire contract](docs/binder-v1.md#ble-gatt-profile) and [Termux setup](termux/README.md).

Termux's command-line processes need an app-UID Binder bootstrap and locally installed, non-secret package identity metadata. See the client setup instructions; the default interactive Android USB path does not depend on ADB running. Standard Android apps can use the provider and Binder contract directly without the Termux launcher. See [the protocol](docs/binder-v1.md) and `examples/`.

## License

MITNC-1.0 for original project material. See [LICENSE](LICENSE) and [third-party notices](THIRD_PARTY.md).
