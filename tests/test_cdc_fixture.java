package io.github.eirawalker.usbserialbridge;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

final class CdcCatalogFixture {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static byte[] hex(String text) {
        String[] tokens = text.trim().split("\\s+");
        byte[] bytes = new byte[tokens.length];
        for (int i = 0; i < tokens.length; i++) bytes[i] = (byte) Integer.parseInt(tokens[i], 16);
        return bytes;
    }

    private static byte[] raw(String device, int count, String interfaces) {
        byte[] body = hex(interfaces);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] header = hex(device);
        all.write(header, 0, header.length);
        byte[] config = {9, 2, (byte) (9 + body.length), (byte) ((9 + body.length) >> 8),
                         (byte) count, 1, 0, (byte) 0x80, 50};
        all.write(config, 0, config.length);
        all.write(body, 0, body.length);
        return all.toByteArray();
    }

    private static final String GENERIC = "12 01 00 02 00 00 00 40 34 12 78 56 01 01 00 00 00 01";
    private static final String IAD = "08 0b 00 02 02 02 01 00";
    private static final String CONTROL_HEAD = "09 04 00 00 01 02 02 01 00";
    private static final String CONTROL_EP = "07 05 81 03 10 00 0a";
    private static final String CONTROL = CONTROL_HEAD + " " + CONTROL_EP;
    private static final String UNION = "05 24 06 00 01";
    private static final String DATA = "09 04 01 00 02 0a 00 00 00 07 05 02 02 40 00 00 07 05 82 02 40 00 00";
    private static final UsbInterface CONTROL_VIEW = new UsbInterface(0, 0, 2, 2, 1, new UsbEndpoint(0x81, 3, 16, 10));
    private static final UsbInterface DATA_VIEW = new UsbInterface(1, 0, 10, 0, 0,
            new UsbEndpoint(0x02, 2, 64, 0), new UsbEndpoint(0x82, 2, 64, 0));

    private static final String CONTROL_2_HEAD = "09 04 02 00 01 02 02 01 00";
    private static final String CONTROL_2_EP = "07 05 83 03 10 00 0a";
    private static final UsbInterface CONTROL_2_VIEW = new UsbInterface(2, 0, 2, 2, 1, new UsbEndpoint(0x83, 3, 16, 10));
    private static final String DATA_3 = "09 04 03 00 02 0a 00 00 00 07 05 04 02 40 00 00 07 05 84 02 40 00 00";
    private static final UsbInterface DATA_3_VIEW = new UsbInterface(3, 0, 10, 0, 0,
            new UsbEndpoint(0x04, 2, 64, 0), new UsbEndpoint(0x84, 2, 64, 0));

    private static List<UsbCatalog.Port> candidates(UsbDevice device) {
        return new UsbCatalog(new UsbManager(device)).snapshot();
    }

    private static void rejected(String name, UsbCatalog.Port candidate, UsbDeviceConnection connection) throws Exception {
        try {
            candidate.serial.open(connection);
        } catch (IOException denied) {
            check(connection.claimed.isEmpty() && connection.released.isEmpty(),
                    name + " touched USB interfaces: " + connection.claimed);
            System.out.println("PASS " + name + ": no claims or releases");
            return;
        }
        try {
            throw new AssertionError(name + " opened USB and claimed " + connection.claimed);
        } finally {
            candidate.serial.close();
        }
    }

    private static void opened(String name, UsbCatalog.Port candidate, byte[] raw, int controlId, int dataId,
                               int in, int out) throws Exception {
        UsbDeviceConnection connection = new UsbDeviceConnection(raw);
        candidate.serial.open(connection);
        try {
            check(connection.claimed.equals(Arrays.asList(controlId, dataId)), name + " claimed " + connection.claimed);
            check(candidate.serial.getReadEndpoint().getAddress() == in
                    && candidate.serial.getWriteEndpoint().getAddress() == out, name + " picked unexpected endpoints");
            candidate.serial.setParameters(115200, 8, 1, 0);
            check(connection.requestType == 0x21 && connection.request == 0x20 && connection.recipient == controlId
                    && Arrays.equals(connection.payload, hex("00 c2 01 00 00 00 08")), name + " has incorrect line coding");
            candidate.serial.setParameters(57600, 5, 3, 2);
            check(connection.recipient == controlId && Arrays.equals(connection.payload, hex("00 e1 00 00 01 02 05")),
                    name + " encoded 5E1.5 incorrectly");
        } finally {
            candidate.serial.close();
        }
        check(connection.released.equals(Arrays.asList(dataId, controlId)) && connection.closed,
                name + " released " + connection.released);
        System.out.println("PASS " + name + ": exact claims " + connection.claimed + " / control recipient " + controlId);
    }

    private static void espressif() throws Exception {
        // Descriptor fields transcribed from Espressif's 303a:1001 OpenOCD fixture, not a hardware test:
        // espressif/openocd-esp32@738381627b7319bcd14e9e35e4c3af9d2496ff3a:
        // doc/usb_adapters/esp_usb_jtag/303a_1001_esp_usb_jtag.txt
        byte[] raw = hex("12 01 00 02 ef 02 01 40 3a 30 01 10 01 01 01 02 03 01 "
                + "09 02 62 00 03 01 00 c0 fa 08 0b 00 02 02 02 00 00 "
                + "09 04 00 00 01 02 02 00 00 05 24 00 10 01 04 24 02 02 05 24 06 00 01 05 24 01 03 01 "
                + "07 05 82 03 40 00 01 09 04 01 00 02 0a 02 00 00 07 05 01 02 40 00 01 07 05 81 02 40 00 01 "
                + "09 04 02 00 02 ff ff 01 00 07 05 02 02 40 00 01 07 05 83 02 40 00 01");
        UsbDevice device = new UsbDevice(0x303a, 0x1001, 0xef, 2, 1,
                new UsbInterface(0, 0, 2, 2, 0, new UsbEndpoint(0x82, 3, 64, 1)),
                new UsbInterface(1, 0, 10, 2, 0, new UsbEndpoint(0x01, 2, 64, 1), new UsbEndpoint(0x81, 2, 64, 1)),
                new UsbInterface(2, 0, 0xff, 0xff, 1, new UsbEndpoint(0x02, 2, 64, 1), new UsbEndpoint(0x83, 2, 64, 1)));
        List<UsbCatalog.Port> rows = candidates(device);
        check(rows.size() == 1 && rows.get(0).index == 0, "ESP USB Serial/JTAG must offer one CDC candidate, not JTAG");
        opened("Espressif 303a:1001, leaves JTAG interface 2 untouched", rows.get(0), raw, 0, 1, 0x81, 0x01);
    }

    public static void main(String[] args) throws Exception {
        UsbDevice generic = new UsbDevice(0x1234, 0x5678, 0, 0, 0, CONTROL_VIEW, DATA_VIEW);
        UsbCatalog.Port port = candidates(generic).get(0);
        rejected("equal counts without association", port, new UsbDeviceConnection(raw(GENERIC, 2, CONTROL + " " + DATA)));
        rejected("no raw descriptors", port, new UsbDeviceConnection(null));
        byte[] validUnion = raw(GENERIC, 2, String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP, DATA));
        rejected("truncated configuration", port, new UsbDeviceConnection(Arrays.copyOf(validUnion, validUnion.length - 1)));
        rejected("zero-length descriptor", port, new UsbDeviceConnection(raw(GENERIC, 2, CONTROL + " 00 " + DATA)));
        rejected("raw and Android endpoints disagree", port, new UsbDeviceConnection(raw(GENERIC, 2,
                String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP.replace("81", "83"), DATA))));
        rejected("wrong device on connection", port, new UsbDeviceConnection(raw(GENERIC.replace("34 12", "34 56"), 2,
                String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP, DATA))));
        rejected("overlapping IAD", port, new UsbDeviceConnection(raw(GENERIC, 2, String.join(" ", IAD, IAD, CONTROL, DATA))));
        rejected("Call Management alone", port, new UsbDeviceConnection(raw(GENERIC, 2,
                String.join(" ", CONTROL_HEAD, "05 24 01 03 01", CONTROL_EP, DATA))));
        rejected("Call Management conflicts with Union", port, new UsbDeviceConnection(raw(GENERIC, 2,
                String.join(" ", CONTROL_HEAD, UNION, "05 24 01 03 07", CONTROL_EP, DATA))));
        opened("Union without IAD", port, validUnion, 0, 1, 0x82, 0x02);
        opened("IAD without Union", port, raw(GENERIC, 2, String.join(" ", IAD, CONTROL, DATA)), 0, 1, 0x82, 0x02);

        byte[] crossed = raw(GENERIC, 4, String.join(" ", CONTROL_HEAD, "05 24 06 00 03", CONTROL_EP, DATA,
                CONTROL_2_HEAD, "05 24 06 02 01", CONTROL_2_EP, DATA_3));
        List<UsbCatalog.Port> rows = candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0,
                CONTROL_VIEW, DATA_VIEW, CONTROL_2_VIEW, DATA_3_VIEW));
        check(rows.size() == 2 && rows.get(0).index == 0 && rows.get(1).index == 1, "CDC candidate numbering");
        opened("crossed ordinal layout, first explicit Union", rows.get(0), crossed, 0, 3, 0x84, 0x04);
        opened("crossed ordinal layout, second explicit Union", rows.get(1), crossed, 2, 1, 0x82, 0x02);
        rejected("IAD and Union disagree", rows.get(0), new UsbDeviceConnection(raw(GENERIC, 4,
                String.join(" ", IAD, CONTROL_HEAD, "05 24 06 00 03", CONTROL_EP, DATA, CONTROL_2_HEAD, CONTROL_2_EP, DATA_3))));
        rejected("two Unions refer to the same data interface", rows.get(0), new UsbDeviceConnection(raw(GENERIC, 4,
                String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP, DATA, CONTROL_2_HEAD, "05 24 06 02 01", CONTROL_2_EP, DATA_3))));
        rejected("wrong Union owner", rows.get(0), new UsbDeviceConnection(raw(GENERIC, 4,
                String.join(" ", CONTROL_HEAD, "05 24 06 02 01", CONTROL_EP, DATA, CONTROL_2_HEAD, CONTROL_2_EP, DATA_3))));

        UsbInterface dataAlt = new UsbInterface(1, 1, 10, 0, 0);
        UsbCatalog.Port withAlt = candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0, CONTROL_VIEW, DATA_VIEW, dataAlt)).get(0);
        rejected("selected data has an alternate setting", withAlt, new UsbDeviceConnection(raw(GENERIC, 2,
                String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP, DATA, "09 04 01 01 00 0a 00 00 00"))));
        UsbCatalog.Port extraData = candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0, CONTROL_VIEW, DATA_VIEW, DATA_3_VIEW)).get(0);
        opened("unrelated CDC Data interface is left alone", extraData, raw(GENERIC, 3,
                String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP, DATA, DATA_3)), 0, 1, 0x82, 0x02);
        rejected("unrelated function's IAD owns data", extraData, new UsbDeviceConnection(raw(GENERIC, 3,
                String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP, "08 0b 01 01 ff 00 00 00", DATA, DATA_3))));
        check(candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0, CONTROL_VIEW)).isEmpty(), "legacy fallback must not be offered");
        System.out.println("PASS legacy single-interface fallback is not offered");

        UsbDeviceConnection failData = new UsbDeviceConnection(validUnion);
        failData.failClaim = 1;
        try {
            port.serial.open(failData);
            throw new AssertionError("expected data claim to fail");
        } catch (IOException expected) {
            check(failData.claimed.equals(Arrays.asList(0, 1)) && failData.released.equals(Arrays.asList(0)) && failData.closed,
                    "failed data claim did not release only the acquired control interface");
            System.out.println("PASS failed data claim releases only acquired control interface");
        }
        espressif();
        otherFunctions();
    }

    private static void otherFunctions() throws Exception {
        String vendor = "09 04 04 00 00 ff 00 00 00";
        UsbInterface vendorView = new UsbInterface(4, 0, 0xff, 0, 0);
        UsbCatalog.Port port = candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0, CONTROL_VIEW, DATA_VIEW, vendorView)).get(0);
        rejected("IAD does not immediately precede its first interface", port,
                new UsbDeviceConnection(raw(GENERIC, 3, String.join(" ", IAD, vendor, CONTROL, DATA))));

        String rndis = "09 04 02 00 01 e0 01 03 00 05 24 06 02 01 " + CONTROL_2_EP;
        UsbInterface rndisView = new UsbInterface(2, 0, 0xe0, 1, 3, new UsbEndpoint(0x83, 3, 16, 10));
        UsbCatalog.Port withRndis = candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0, CONTROL_VIEW, DATA_VIEW, rndisView)).get(0);
        rejected("RNDIS Union competes for CDC data", withRndis,
                new UsbDeviceConnection(raw(GENERIC, 3, String.join(" ", CONTROL_HEAD, UNION, CONTROL_EP, DATA, rndis))));

        UsbInterface vendorProtocol = new UsbInterface(0, 0, 2, 2, 0xff, new UsbEndpoint(0x81, 3, 16, 10));
        check(candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0, vendorProtocol, DATA_VIEW)).isEmpty(),
                "vendor-protocol CDC control must not be offered as serial");
        System.out.println("PASS vendor-protocol CDC control is not offered as serial");

        UsbInterface unusableControl = new UsbInterface(0, 0, 2, 2, 1);
        List<UsbCatalog.Port> rows = candidates(new UsbDevice(0x1234, 0x5678, 0, 0, 0,
                unusableControl, DATA_VIEW, CONTROL_2_VIEW, DATA_3_VIEW));
        check(rows.size() == 1 && rows.get(0).index == 1, "filtering a control must not renumber the next one");
        opened("filtered earlier ACM does not renumber or block later valid ACM", rows.get(0),
                raw(GENERIC, 4, String.join(" ", "09 04 00 00 00 02 02 01 00", DATA,
                        CONTROL_2_HEAD, "05 24 06 02 03", CONTROL_2_EP, DATA_3)), 2, 3, 0x84, 0x04);
    }
}
