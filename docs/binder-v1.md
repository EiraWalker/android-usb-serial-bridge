# Binder v1

The broker lives in Android package `io.github.eirawalker.usbserialbridge`. USB needs Android USB host support; the optional BLE operation needs Android BLE support. The local client-to-broker path uses Binder and a connected descriptor, not a TCP listener. USB does not need Bluetooth pairing. The broker does not interpret serial commands.

## Bootstrap

- Native Android callers use `ContentResolver.call(content://io.github.eirawalker.usbserialbridge.bridge, "getBridge", null, null)` and read the `bridge` Binder from the returned Bundle. Declare provider visibility in the caller's manifest. Verify the resolved provider's package in your integration. Dispatch blocking work off the UI thread.
- The Termux CLI uses the explicit `io.github.eirawalker.usbserialbridge.BRIDGE` broadcast addressed to `BridgeReceiver`, with a callback Binder in `callback`. The response is an oneway transaction (code `1`, descriptor `io.github.eirawalker.usbserialbridge.IBridgeOffer.v1`) containing the endpoint Binder. The CLI accepts it only from the broker installation UID pinned at setup. This bootstrap may be restricted by Android/OEM background policy; keep the normal broker foreground service active. Endpoint discovery does not grant permission or enumerate devices.
- The endpoint evaluates Android's kernel-supplied calling UID on **every** transaction against approved packages in the same profile. Apps sharing an Android UID are not distinguishable by Binder; authorization must account for that relationship rather than trusting a client-supplied package name.

## Calls

Each client writes the interface token `io.github.eirawalker.usbserialbridge.ISerialBroker.v1`. Each synchronous response starts with the Android exception header followed by an integer status. A status other than `0` does not return a device list or stream.

| Code | Operation | Request after token | Reply body after `OK` |
| --- | --- | --- | --- |
| 1 | `LIST` | none | Bundle of parallel arrays; one row per candidate serial port. |
| 2 | `OPEN` | `String deviceName`, then `int port`, `int baud`, `int dataBits`, `int stopBits`, `int parity` | One `ParcelFileDescriptor`. |
| 3 | `BLE_OPEN` | `String address` (six uppercase hexadecimal pairs separated by `:`); no trailing fields | One `ParcelFileDescriptor`. Unsupported by 0.2.0 brokers. |

List fields: `devices` (String[] display labels), `names` (String[] current Android attachment names, opaque and potentially repeated), `vid` and `pid` (int[]), `ports` (int[] zero-based port indices), `granted` (int[]; 0 or 1). Treat attachment names as ephemeral. An attached device can disappear or change between listing and opening.

`LIST` identifies CDC candidates from Android's interface view. Only `OPEN`, after USB consent, can check the connection's raw descriptors. An ambiguous candidate can appear in `LIST` and still be rejected without claiming either interface.

Serial values: stop bits `1` = one, `2` = two, `3` = 1.5; parity `0` = none, `1` = odd, `2` = even, `3` = mark, `4` = space. Driver/device restrictions can be narrower than the contract; unsupported parameter combinations fail rather than silently substituting settings.

Status: `0 OK`, `1 DENIED`, `2 NOT_RUNNING`, `3 NO_DEVICE`, `4 NO_PERMISSION`, `5 BUSY`, `6 IO_ERROR`, `7 BAD_ARGUMENT`. `NO_PERMISSION` covers both missing Android USB access and a port not enabled in the broker. In the broker UI, request Android USB access first and then enable the desired port. `BUSY` does not change the existing stream. No operation requests Android permission for a caller.

The descriptor is a connected bidirectional byte stream, already ready once returned: **no length frame, ready marker, commands, or encoding**. For CDC ACM, the broker validates the descriptor association before claiming interfaces and rejects ambiguous layouts instead of guessing. Closing the descriptor starts lease cleanup; the broker can return `BUSY` until its workers have stopped. An approved client is responsible for not handing a connected descriptor to untrusted apps. Multiple approved clients are allowed, but streams are never multiplexed on the same port or BLE session.

## BLE GATT profile

`BLE_OPEN` uses the same Binder authorization as USB. The Android side connects only to an explicitly selected BLE device and sets up its GATT profile before returning a descriptor. Android Nearby devices access and normal Bluetooth pairing are distinct from broker client approval. An old broker refuses the new Binder operation; there is no fallback to USB, plaintext Wi-Fi or an unsecured BLE characteristic.

| UUID | Direction and operation |
| --- | --- |
| `f47a0001-9a68-43a9-b55c-1498452a18e9` | Service |
| `f47a0002-9a68-43a9-b55c-1498452a18e9` | Host → board, write with response, 1–20 raw bytes |
| `f47a0003-9a68-43a9-b55c-1498452a18e9` | Board → host, indications, 1–20 raw bytes; enable CCC with `0x0002` |
| `f47a0004-9a68-43a9-b55c-1498452a18e9` | Host → board, write with response, exact byte `0x01` to start after CCC |

The Zephyr peripheral gates the shell on authenticated LE Secure Connections. START is internal to the GATT setup and never enters the board's command stream. The stream has no GATT headers, markers, line conversion or local echo. The BLE descriptor reports post-open failures out of band; clients of that operation can call `ParcelFileDescriptor.checkError()` before closing it.

Additional `BLE_OPEN` status codes: `8` setup timeout, `9` connect failed, `10` unexpected GATT profile, `11` indication subscription failed, `12` START failed, `13` pairing or security failed. These do not change USB `LIST` or `OPEN`.
