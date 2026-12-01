package io.github.eirawalker.usbserialbridge;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.hardware.usb.UsbManager;
import android.os.Binder;
import android.os.Build;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.ParcelUuid;
import android.system.Os;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Exercise production Binder, GATT and relay through host boundaries. */
final class BleSessionHostTest {
    private static final String ADDRESS = "12:34:AB:CD:00:FF";
    private static final ParcelUuid SERVICE = new ParcelUuid(UUID.fromString("f47a0001-9a68-43a9-b55c-1498452a18e9"));
    private final Context context = new Context(new UsbManager(() -> null));
    private final BridgeState state = BridgeState.get(context);
    private final BridgeBinder binder = new BridgeBinder(context);
    private final BluetoothDevice device = new BluetoothDevice(ADDRESS);
    private final BluetoothGatt gatt = device.connection;

    public static void main(String[] args) throws Exception {
        require(Wire.BLE_OPEN == 3 && Wire.LIST == 1 && Wire.OPEN == 2, "transaction numbers");
        BleSessionHostTest test = new BleSessionHostTest();
        String caseName = args[0];
        if (caseName.startsWith("stream-")) test.stream(Integer.parseInt(caseName.substring(7)));
        else if (caseName.equals("bad-indication") || caseName.equals("stalled-output")) test.indicationError(caseName);
        else test.failure(caseName);
    }

    private void stream(int api) throws Exception {
        Build.VERSION.SDK_INT = api;
        expect(2, ADDRESS);
        state.foregroundStarted();
        expect(3, ADDRESS);
        require(BleTarget.fromScan(advert(SERVICE, false)) == null, "non-connectable result");
        require(BleTarget.fromScan(advert(new ParcelUuid(UUID.randomUUID()), true)) == null, "other service");
        select();
        for (String bad : new String[]{null, "", "12:34:ab:CD:00:FF", " " + ADDRESS, "12-34-AB-CD-00-FF", ADDRESS + "\n"}) {
            expect(7, (Object) bad);
        }
        expect(7);
        expect(7, ADDRESS, 0);
        expect(7, 42);
        expect(3, "AA:BB:CC:DD:EE:FF");
        Binder.uid.set(10002);
        try { expect(1, ADDRESS); } finally { Binder.uid.set(10001); }
        context.nearby = false;
        expect(4, ADDRESS);
        context.nearby = true;
        require(device.connects == 0, "selection/blocked calls touched GATT");

        gatt.holdCcc = true;
        device.bond = BluetoothDevice.BOND_BONDING;
        FutureTask<Parcel> pending = openAsync();
        require(gatt.subscribing.await(2, TimeUnit.SECONDS) && !pending.isDone(), "returned before CCC and START");
        expect(5, ADDRESS);
        assertReply(invoke(1), 0, 3);
        gatt.completeCcc();
        require(!pending.isDone(), "returned before bond");
        device.bond = BluetoothDevice.BOND_BONDED;
        try (ParcelFileDescriptor peer = success(pending.get(2, TimeUnit.SECONDS))) {
            require(gatt.events.equals(Arrays.asList("connect", "discover", "local-indications", "CCC", "START")), "wrong order " + gatt.events);
            InputStream input = prompt(peer);
            byte[] emitted = new byte[]{27, '[', 'A', 0, '\r', '\n', 0x7f, (byte) 0xff};
            gatt.indication(emitted);
            require(Arrays.equals(emitted, read(input, emitted.length)), "transformed board indication");
            byte[] bytes = new byte[43];
            for (int i = 0; i < bytes.length; ++i) bytes[i] = (byte) (i * 17);
            gatt.holdWrite = true;
            peer.socket().getOutputStream().write(bytes);
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            while (captured.size() < bytes.length) {
                byte[] chunk = gatt.writes.poll(1, TimeUnit.SECONDS);
                require(chunk != null && chunk.length >= 1 && chunk.length <= 20, "missing/bad ATT write");
                captured.write(chunk);
                require(gatt.writes.poll(60, TimeUnit.MILLISECONDS) == null, "next write before response");
                gatt.writeAck();
            }
            require(Arrays.equals(bytes, captured.toByteArray()), "client stream changed");
            gatt.holdClose = true;
            peer.close();
            expect(5, ADDRESS);
        } finally { gatt.holdClose = false; }
        require(gatt.closed.await(2, TimeUnit.SECONDS), "GATT did not close");
        gatt.holdCcc = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        Parcel reopened;
        do {
            reopened = invoke(3, ADDRESS);
            if (!reopened.entries.get(1).equals(5)) break;
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        success(reopened).close();
        require(device.connects == 2, "reconnect failed after cleanup");
    }

    private void failure(String problem) throws Exception {
        Build.VERSION.SDK_INT = 36;
        select();
        state.foregroundStarted();
        int expected;
        switch (problem) {
            case "connect": gatt.connectionStatus = 133; expected = 9; break;
            case "profile": gatt.tx.properties |= 16; expected = 10; break;
            case "subscribe": gatt.descriptorStatus = 1; expected = 11; break;
            case "security": gatt.descriptorStatus = 5; expected = 13; break;
            case "unbonded": device.bond = BluetoothDevice.BOND_NONE; expected = 13; break;
            case "start": gatt.startStatus = 1; expected = 12; break;
            case "timeout": gatt.advanceClock = true; expected = 8; break;
            case "revoked": gatt.holdCcc = true; expected = 1; break;
            default: throw new AssertionError(problem);
        }
        if (problem.equals("revoked")) {
            FutureTask<Parcel> pending = openAsync();
            require(gatt.subscribing.await(2, TimeUnit.SECONDS), "no pending session");
            state.revoke("approved-fixture");
            assertReply(pending.get(2, TimeUnit.SECONDS), expected, 2);
        } else expect(expected, ADDRESS);
        require(gatt.closed.await(2, TimeUnit.SECONDS), "failed GATT not closed");
        require(gatt.events.contains("START") == problem.equals("start") && gatt.writes.isEmpty(),
                "unexpected START/RX: " + gatt.events);
    }

    private void indicationError(String problem) throws Exception {
        Build.VERSION.SDK_INT = 36;
        select();
        state.foregroundStarted();
        try (ParcelFileDescriptor peer = success(invoke(3, ADDRESS))) {
            InputStream input = prompt(peer);
            boolean stall = problem.equals("stalled-output");
            if (stall) {
                Os.stallWrite = true;
                try { for (int i = 0; i < 300; ++i) gatt.indication(new byte[20]); }
                finally { Os.stallWrite = false; }
            } else gatt.indication(new byte[21]);
            require(input.read() == -1, "diagnostic in raw data or not closed");
            try { peer.checkError(); throw new AssertionError("truncation reported as ordinary EOF"); }
            catch (IOException reported) {
                require(reported.getMessage().contains(stall ? "buffer filled" : "indication length"), reported.toString());
            }
        }
        require(gatt.closed.await(2, TimeUnit.SECONDS), "broken GATT did not close");
    }

    private void select() {
        BleTarget target = BleTarget.fromScan(advert(SERVICE, true));
        require(target != null && state.selectBle(target), "valid scan was not selectable");
    }

    private ScanResult advert(ParcelUuid service, boolean connectable) {
        return new ScanResult(device, new ScanRecord(Collections.singletonList(service)), connectable);
    }

    private FutureTask<Parcel> openAsync() {
        FutureTask<Parcel> pending = new FutureTask<>(() -> invoke(3, ADDRESS));
        new Thread(pending, "host-ble-binder").start();
        return pending;
    }

    private Parcel invoke(int code, Object... fields) throws Exception {
        Parcel data = new Parcel(), reply = new Parcel();
        data.entries.add(Wire.DESCRIPTOR);
        data.entries.addAll(Arrays.asList(fields));
        require(binder.onTransact(code, data, reply, 0), "unhandled transaction");
        require(Binder.getCallingUid() != 1, "identity not restored");
        return reply;
    }

    private void expect(int code, Object... fields) throws Exception { assertReply(invoke(3, fields), code, 2); }

    private static ParcelFileDescriptor success(Parcel reply) {
        assertReply(reply, 0, 3);
        return (ParcelFileDescriptor) reply.entries.get(2);
    }

    private static void assertReply(Parcel reply, int code, int size) {
        require(reply.entries.size() == size && reply.entries.get(0).equals(0) && reply.entries.get(1).equals(code),
                "expected status " + code + " got " + reply.entries);
    }

    private static InputStream prompt(ParcelFileDescriptor peer) throws IOException {
        peer.socket().setSoTimeout(1500);
        InputStream in = peer.socket().getInputStream();
        require(Arrays.equals(BluetoothGatt.PROMPT, read(in, BluetoothGatt.PROMPT.length)), "START prompt changed/lost");
        return in;
    }

    private static byte[] read(InputStream in, int size) throws IOException {
        byte[] bytes = new byte[size];
        for (int offset = 0; offset < size;) {
            int n = in.read(bytes, offset, size - offset);
            require(n > 0, "early EOF");
            offset += n;
        }
        return bytes;
    }

    private static void require(boolean pass, String why) { if (!pass) throw new AssertionError(why); }
}
