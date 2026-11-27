package io.github.eirawalker.usbserialbridge;

import static android.hardware.usb.UsbConstants.*;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;

import com.hoho.android.usbserial.driver.CdcAcmSerialDriver;
import com.hoho.android.usbserial.driver.CommonUsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** CDC ACM uses the pinned serial transport, but never its ordinal/heuristic interface selection. */
final class CdcSerialDriver implements UsbSerialDriver {
    private static final int ACM = CdcAcmSerialDriver.USB_SUBCLASS_ACM;
    private final UsbDevice device;
    private final List<UsbSerialPort> candidates = new ArrayList<>();

    CdcSerialDriver(UsbDevice device) {
        this.device = device;
        boolean hasData = false;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            if (dataShape(device.getInterface(i))) hasData = true;
        }
        if (!hasData) return;
        int portNumber = 0;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface view = device.getInterface(i);
            if (!isAcmClass(view) || view.getAlternateSetting() != 0) continue;
            if (controlShape(view)) candidates.add(new SerialPort(portNumber, view));
            portNumber++;
        }
    }

    @Override public UsbDevice getDevice() { return device; }
    @Override public List<UsbSerialPort> getPorts() { return candidates; }

    private final class SerialPort extends CommonUsbSerialPort {
        private final UsbInterface control;
        private UsbInterface data;
        private boolean controlClaimed;
        private boolean dataClaimed;

        SerialPort(int portNumber, UsbInterface control) {
            super(device, portNumber);
            this.control = control;
        }

        @Override public UsbSerialDriver getDriver() { return CdcSerialDriver.this; }

        @Override protected void openInt() throws IOException {
            data = new Associations(device, mConnection.getRawDescriptors()).dataFor(control);
            // Only the two interfaces proven to belong to this function may displace a kernel driver.
            controlClaimed = mConnection.claimInterface(control, true);
            require(controlClaimed, "could not claim control interface");
            dataClaimed = mConnection.claimInterface(data, true);
            require(dataClaimed, "could not claim data interface");
            mReadEndpoint = data.getEndpoint(0).getDirection() == USB_DIR_IN ? data.getEndpoint(0) : data.getEndpoint(1);
            mWriteEndpoint = data.getEndpoint(0).getDirection() == USB_DIR_OUT ? data.getEndpoint(0) : data.getEndpoint(1);
        }

        @Override protected void closeInt() {
            try {
                if (dataClaimed) mConnection.releaseInterface(data);
            } finally {
                dataClaimed = false;
                try {
                    if (controlClaimed) mConnection.releaseInterface(control);
                } finally {
                    controlClaimed = false;
                    data = null;
                    mReadEndpoint = null;
                    mWriteEndpoint = null;
                }
            }
        }

        @Override public void setParameters(int baud, int bits, int stop, @Parity int parity) throws IOException {
            if (baud <= 0 || bits < DATABITS_5 || bits > DATABITS_8 || parity < PARITY_NONE || parity > PARITY_SPACE) {
                throw new IllegalArgumentException("Invalid CDC line coding");
            }
            byte stopCode;
            switch (stop) {
                case STOPBITS_1: stopCode = 0; break;
                case STOPBITS_1_5: stopCode = 1; break;
                case STOPBITS_2: stopCode = 2; break;
                default: throw new IllegalArgumentException("Invalid CDC stop bits");
            }
            byte[] line = {(byte) baud, (byte) (baud >>> 8), (byte) (baud >>> 16), (byte) (baud >>> 24),
                           stopCode, (byte) parity, (byte) bits};
            // Host-to-device, class, interface recipient; wIndex is the proven COMM interface ID.
            require(mConnection.controlTransfer(0x21, 0x20, 0, control.getId(), line, line.length, 5000)
                    >= 0, "could not set line coding");
        }
    }

    private static boolean isAcmClass(UsbInterface view) {
        return view.getInterfaceClass() == USB_CLASS_COMM && view.getInterfaceSubclass() == ACM;
    }

    private static boolean serialProtocol(int protocol) {
        // CDC PSTN: no class protocol or one of the six defined AT-command protocols.
        // 0xff (vendor protocol) includes RNDIS devices using an ACM-looking class/subclass.
        return protocol >= 0 && protocol <= 6;
    }

    private static boolean controlShape(UsbInterface view) {
        return isAcmClass(view) && serialProtocol(view.getInterfaceProtocol())
                && view.getAlternateSetting() == 0 && view.getEndpointCount() == 1
                && view.getEndpoint(0).getDirection() == USB_DIR_IN && view.getEndpoint(0).getType() == USB_ENDPOINT_XFER_INT;
    }

    private static boolean usesCdcFunctionalDescriptors(UsbInterface view) {
        int cls = view.getInterfaceClass(), sub = view.getInterfaceSubclass(), protocol = view.getInterfaceProtocol();
        // In addition to Communications class, the Wireless and Miscellaneous RNDIS forms use CDC Unions.
        return cls == USB_CLASS_COMM || (cls == 0xe0 && sub == 1 && protocol == 3)
                || (cls == USB_CLASS_MISC && sub == 4 && protocol == 1);
    }

    private static boolean dataShape(UsbInterface view) {
        return view.getInterfaceClass() == USB_CLASS_CDC_DATA && view.getAlternateSetting() == 0
                && view.getEndpointCount() == 2 && view.getEndpoint(0).getType() == USB_ENDPOINT_XFER_BULK
                && view.getEndpoint(1).getType() == USB_ENDPOINT_XFER_BULK
                && view.getEndpoint(0).getDirection() != view.getEndpoint(1).getDirection();
    }

    private static void require(boolean valid, String message) throws IOException {
        if (!valid) throw new IOException("CDC ACM: " + message);
    }

    private static final class Group {
        final int first, count;
        final boolean acm;

        Group(int first, int count, boolean acm) {
            this.first = first;
            this.count = count;
            this.acm = acm;
        }
    }

    /** Read declarations on the same connection that will be used for claims, and bind them to Android's view. */
    private static final class Associations {
        private static final int DEVICE = 1, CONFIG = 2, INTERFACE = 4, ENDPOINT = 5, IAD = 11;
        private static final int CS_INTERFACE = 0x24, CALL_MANAGEMENT = 1, UNION = 6;

        private final Map<Integer, UsbInterface> primary = new HashMap<>();
        private final Set<Integer> alternate = new HashSet<>();
        private final Map<Integer, Group> groups = new HashMap<>();
        private final Map<Integer, Set<Integer>> unions = new HashMap<>();
        private final Map<Integer, Integer> callData = new HashMap<>();
        private final Map<Integer, Set<Integer>> endpointOwners = new HashMap<>();

        Associations(UsbDevice device, byte[] raw) throws IOException {
            require(raw != null && raw.length >= 27 && u(raw, 0) == 18 && u(raw, 1) == DEVICE
                    && u(raw, 17) == 1 && device.getConfigurationCount() == 1
                    && u(raw, 18) == 9 && u(raw, 19) == CONFIG && le16(raw, 20) == raw.length - 18
                    && u(raw, 23) == device.getConfiguration(0).getId()
                    && le16(raw, 8) == device.getVendorId() && le16(raw, 10) == device.getProductId()
                    && u(raw, 4) == device.getDeviceClass() && u(raw, 5) == device.getDeviceSubclass()
                    && u(raw, 6) == device.getDeviceProtocol(), "missing or inconsistent device/configuration descriptors");
            Map<Integer, UsbInterface> unchecked = new HashMap<>();
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface view = device.getInterface(i);
                require(unchecked.put(key(view.getId(), view.getAlternateSetting()), view) == null,
                        "duplicate Android interface");
            }
            UsbInterface view = null;
            int endpoint = 0;
            int firstAfterIad = -1;
            Set<Integer> addresses = new HashSet<>();
            Set<Integer> interfaceIds = new HashSet<>();
            for (int p = 27; p < raw.length;) {
                int length = u(raw, p);
                require(length >= 2 && length <= raw.length - p, "invalid descriptor length");
                int type = u(raw, p + 1);
                if (firstAfterIad != -1) {
                    require(type == INTERFACE && length == 9 && u(raw, p + 2) == firstAfterIad && u(raw, p + 3) == 0,
                            "IAD does not immediately precede its first interface");
                    firstAfterIad = -1;
                }
                if (type == IAD || type == INTERFACE) {
                    require(view == null || endpoint == view.getEndpointCount(), "missing endpoint descriptor");
                    view = null;
                    endpoint = 0;
                    addresses.clear();
                    if (type == IAD) {
                        require(length == 8, "invalid interface association descriptor");
                        firstAfterIad = u(raw, p + 2);
                        boolean acm = u(raw, p + 4) == USB_CLASS_COMM && u(raw, p + 5) == ACM
                                && serialProtocol(u(raw, p + 6));
                        addGroup(firstAfterIad, u(raw, p + 3), acm, interfaceIds);
                    } else {
                        require(length == 9, "invalid interface descriptor");
                        int id = u(raw, p + 2), setting = u(raw, p + 3);
                        view = unchecked.remove(key(id, setting));
                        require(view != null && view.getEndpointCount() == u(raw, p + 4)
                                && view.getInterfaceClass() == u(raw, p + 5)
                                && view.getInterfaceSubclass() == u(raw, p + 6)
                                && view.getInterfaceProtocol() == u(raw, p + 7), "raw/Android interface mismatch");
                        interfaceIds.add(id);
                        if (setting == 0) primary.put(id, view); else alternate.add(id);
                    }
                } else if (type == ENDPOINT) {
                    require(length >= 7 && view != null && endpoint < view.getEndpointCount(), "unexpected endpoint descriptor");
                    UsbEndpoint ep = view.getEndpoint(endpoint++);
                    int address = u(raw, p + 2);
                    require((address & 0x70) == 0 && (address & 0x0f) != 0 && addresses.add(address)
                            && address == ep.getAddress() && u(raw, p + 3) == ep.getAttributes()
                            && le16(raw, p + 4) == ep.getMaxPacketSize() && u(raw, p + 6) == ep.getInterval(),
                            "invalid or mismatched endpoint descriptor");
                    endpointOwners.computeIfAbsent(address, unused -> new HashSet<>()).add(view.getId());
                } else if (type == CS_INTERFACE && view != null && usesCdcFunctionalDescriptors(view)) {
                    addFunctional(view, raw, p, length);
                } else {
                    require(type != DEVICE && type != CONFIG, "unexpected nested configuration or device descriptor");
                }
                p += length;
            }
            require(firstAfterIad == -1 && (view == null || endpoint == view.getEndpointCount()) && unchecked.isEmpty()
                    && interfaceIds.size() == u(raw, 22) && primary.keySet().equals(interfaceIds)
                    && primary.keySet().containsAll(groups.keySet()), "incomplete USB interface layout");
        }

        private void addGroup(int first, int count, boolean acm, Set<Integer> seen) throws IOException {
            require(count > 0 && first + count <= 256, "invalid interface association range");
            Group group = new Group(first, count, acm);
            for (int i = first; i < first + count; i++) {
                require(!seen.contains(i) && groups.put(i, group) == null, "late or overlapping interface association");
            }
        }

        private void addFunctional(UsbInterface view, byte[] raw, int p, int length) throws IOException {
            require(length >= 3, "short CDC functional descriptor");
            int id = view.getId();
            if (u(raw, p + 2) == UNION) {
                require(length >= 5 && u(raw, p + 3) == id && !unions.containsKey(id), "invalid CDC Union");
                Set<Integer> members = new HashSet<>();
                for (int i = p + 4; i < p + length; i++) {
                    int member = u(raw, i);
                    require(member != id && members.add(member), "invalid CDC Union member");
                }
                unions.put(id, members);
            } else if (u(raw, p + 2) == CALL_MANAGEMENT && isAcmClass(view)) {
                require(length == 5 && !callData.containsKey(id), "invalid CDC Call Management");
                // If the device declares that call management uses a data interface, it must agree.
                callData.put(id, (u(raw, p + 3) & 2) != 0 ? u(raw, p + 4) : -1);
            }
        }

        UsbInterface dataFor(UsbInterface control) throws IOException {
            int controlId = control.getId();
            require(primary.get(controlId) == control && controlShape(control) && !alternate.contains(controlId),
                    "unsupported CDC control interface");
            Group group = groups.get(controlId);
            Set<Integer> union = unions.get(controlId);
            require(group != null || union != null, "CDC function has no explicit association");
            int dataId;
            if (group == null) {
                require(union.size() == 1, "CDC control does not own exactly one data interface");
                dataId = union.iterator().next();
            } else {
                require(group.acm && group.first == controlId && group.count == 2, "unsupported CDC interface association");
                dataId = controlId + 1;
            }
            Integer call = callData.get(controlId);
            require(groups.get(dataId) == group && (union == null || (union.size() == 1 && union.contains(dataId)))
                    && (call == null || call == -1 || call == dataId), "conflicting CDC associations");
            UsbInterface data = primary.get(dataId);
            require(data != null && dataShape(data) && !alternate.contains(dataId), "unsupported CDC data interface");
            for (Map.Entry<Integer, Set<Integer>> other : unions.entrySet()) {
                require(other.getKey() == controlId || (!other.getValue().contains(controlId) && !other.getValue().contains(dataId)),
                        "CDC interface is also claimed by another Union");
            }
            for (Map.Entry<Integer, Integer> other : callData.entrySet()) {
                require(other.getKey() == controlId || (other.getValue() != controlId && other.getValue() != dataId),
                        "CDC interface is also referenced by another control");
            }
            for (UsbInterface selected : new UsbInterface[]{control, data}) {
                for (int e = 0; e < selected.getEndpointCount(); e++) {
                    UsbEndpoint ep = selected.getEndpoint(e);
                    require(ep.getMaxPacketSize() > 0 && endpointOwners.get(ep.getAddress()).size() == 1,
                            "invalid or shared CDC endpoint");
                }
            }
            return data;
        }

        private static int key(int id, int alternate) { return (id << 8) | alternate; }
        private static int u(byte[] raw, int offset) { return raw[offset] & 0xff; }
        private static int le16(byte[] raw, int offset) { return u(raw, offset) | (u(raw, offset + 1) << 8); }
    }
}
