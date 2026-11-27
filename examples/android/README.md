# Native Android client example

`BridgeClient.java` uses public Android APIs only. Add it and the repository's shared `Wire.java` to your application, then merge the manifest's `<queries>` block into your app. No USB, internet, or Termux permission is needed by this client. The user must approve your app package in USB Serial Bridge, enable the port and grant the broker access to the serial device, and keep the broker's foreground service active.

From a worker thread, connect and use the returned rows to populate your port picker:

```java
BridgeClient bridge = BridgeClient.connect(context);
List<BridgeClient.Port> ports = bridge.list();
// Display each row and keep the Port object associated with the user's selection.
```

Then open the selected row on a worker thread. The returned descriptor is ready now: the first byte is data from the device, not a status or framing byte. Baud here is `115200` with `8N1`.

```java
try (ParcelFileDescriptor channel = bridge.open(selectedPort, 115200)) {
    // Both views share this one descriptor; the outer try closes the session.
    FileInputStream rx = new FileInputStream(channel.getFileDescriptor());
    FileOutputStream tx = new FileOutputStream(channel.getFileDescriptor());
    // Optional: tx.write(requestBytes);  // bytes specific to your device protocol
    byte[] buffer = new byte[4096];
    for (int count; (count = rx.read(buffer)) != -1; ) {
        consumeBytes(buffer, count);      // implement for your application
    }
}
```

Use separate workers if your application must read and write concurrently; close the owning descriptor when finished. Handle `BridgeClient.BrokerStatus` using the numeric codes in [Binder v1](../../docs/binder-v1.md), and handle missing provider, denied access, or broker death by prompting the user before reconnecting. Port names are opaque and valid only for the current attachment. In deployments that must authenticate a specific broker build, verify the expected signing certificate as part of your package identity check.
