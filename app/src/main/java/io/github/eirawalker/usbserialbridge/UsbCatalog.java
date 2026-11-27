package io.github.eirawalker.usbserialbridge;

import static android.hardware.usb.UsbConstants.*;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import com.hoho.android.usbserial.driver.CdcAcmSerialDriver;
import com.hoho.android.usbserial.driver.Ch34xSerialDriver;
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver;
import com.hoho.android.usbserial.driver.FtdiSerialDriver;
import com.hoho.android.usbserial.driver.ProlificSerialDriver;
import com.hoho.android.usbserial.driver.UsbId;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Active attachments and serial candidates. No connection is opened here. */
final class UsbCatalog {
    static final class Port {
        final UsbDevice device;
        final int index;
        final String label;
        final boolean granted;
        final UsbSerialPort serial;
        private final long generation;

        Port(UsbDevice device, int index, String label, boolean granted, UsbSerialPort serial,
             long generation) {
            this.device = device;
            this.index = index;
            this.label = label;
            this.granted = granted;
            this.serial = serial;
            this.generation = generation;
        }

        String key() {
            return device.getDeviceName() + ':' + index;
        }

        boolean sameAttachment(Port other) {
            return other != null && generation == other.generation && index == other.index
                    && device.getDeviceName().equals(other.device.getDeviceName());
        }
    }

    private static final class Attachment {
        final long generation;
        final String signature;

        Attachment(long generation, String signature) {
            this.generation = generation;
            this.signature = signature;
        }
    }

    private final UsbManager usb;
    private final UsbSerialProber prober;
    private final Map<String, Attachment> seen = new HashMap<>();
    private long generation;

    UsbCatalog(UsbManager usb) {
        this.usb = usb;
        prober = UsbSerialProber.getDefaultProber();
    }

    void invalidate(String name) {
        seen.remove(name);
    }

    List<Port> snapshot() {
        ArrayList<Port> result = new ArrayList<>();
        if (usb == null) return result;
        Map<String, UsbDevice> current = usb.getDeviceList();
        seen.keySet().retainAll(current.keySet());
        for (UsbDevice device : current.values()) {
            try {
                inspect(device, result);
            } catch (RuntimeException malformedDevice) {
                // A malformed or disappearing device should not hide ports on the rest of the bus.
                invalidate(device.getDeviceName());
            }
        }
        result.sort(Comparator.comparing((Port p) -> p.device.getDeviceName()).thenComparingInt(p -> p.index));
        return result;
    }

    private void inspect(UsbDevice device, List<Port> result) {
        if (device.getConfigurationCount() != 1 || device.getInterfaceCount() == 0) return;
        UsbSerialDriver driver = prober.probeDevice(device);
        if (driver == null) return;
        String signature = signature(device);
        String name = device.getDeviceName();
        Attachment attachment = seen.get(name);
        if (attachment == null || !signature.equals(attachment.signature)) {
            attachment = new Attachment(++generation, signature);
            seen.put(name, attachment);
        }
        boolean cdc = driver instanceof CdcAcmSerialDriver;
        List<UsbSerialPort> ports = cdc ? new CdcSerialDriver(device).getPorts() : driver.getPorts();
        boolean granted = usb.hasPermission(device);
        String label = label(device);
        for (int i = 0; i < ports.size(); i++) {
            UsbSerialPort serial = ports.get(i);
            if (cdc || usable(driver, device, i)) {
                result.add(new Port(device, cdc ? serial.getPortNumber() : i, label, granted, serial,
                        attachment.generation));
            }
        }
    }

    private static String label(UsbDevice device) {
        String ids = String.format(Locale.ROOT, "%04x:%04x", device.getVendorId(), device.getProductId());
        String product = device.getProductName();
        if (product == null || product.isEmpty()) return "USB serial (" + ids + ")";
        String clean = product.replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
        if (clean.isEmpty()) return "USB serial (" + ids + ")";
        return clean.substring(0, Math.min(96, clean.length())) + " (" + ids + ")";
    }

    private static String signature(UsbDevice d) {
        StringBuilder s = new StringBuilder().append(d.getVendorId()).append(':').append(d.getProductId())
                .append(':').append(d.getDeviceClass()).append(':').append(d.getDeviceSubclass())
                .append(':').append(d.getDeviceProtocol()).append(':').append(d.getVersion()).append(';');
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            s.append(f.getId()).append(':').append(f.getAlternateSetting()).append(':')
                    .append(f.getInterfaceClass()).append(':').append(f.getInterfaceSubclass())
                    .append(':').append(f.getInterfaceProtocol()).append(';');
            for (int j = 0; j < f.getEndpointCount(); j++) {
                UsbEndpoint e = f.getEndpoint(j);
                s.append(e.getAddress()).append(':').append(e.getAttributes()).append(':')
                        .append(e.getMaxPacketSize()).append(';');
            }
        }
        return s.toString();
    }

    private static boolean usable(UsbSerialDriver driver, UsbDevice d, int index) {
        UsbInterface f = d.getInterface(index);
        if (f.getAlternateSetting() != 0 || f.getId() != index || !bulkPair(f)) return false;
        if (driver instanceof Cp21xxSerialDriver) {
            return f.getInterfaceClass() == USB_CLASS_VENDOR_SPEC && f.getEndpointCount() == 2;
        }
        if (driver instanceof FtdiSerialDriver) {
            // MPSSE/JTAG can use UART-shaped interfaces (including single-channel FT232H);
            // the probe table and endpoint classes cannot tell those channels apart.
            return d.getInterfaceCount() == 1 && d.getProductId() != UsbId.FTDI_FT232H
                    && f.getInterfaceClass() == USB_CLASS_VENDOR_SPEC
                    && f.getEndpointCount() == 2 && is(f.getEndpoint(0), USB_DIR_IN, USB_ENDPOINT_XFER_BULK)
                    && is(f.getEndpoint(1), USB_DIR_OUT, USB_ENDPOINT_XFER_BULK);
        }
        if (driver instanceof Ch34xSerialDriver) {
            // This driver claims ALL interfaces when it opens. Admit the normal single-interface UART only.
            return d.getInterfaceCount() == 1 && f.getInterfaceClass() == USB_CLASS_VENDOR_SPEC
                    && f.getEndpointCount() == 3 && has(f, USB_DIR_IN, USB_ENDPOINT_XFER_INT);
        }
        if (driver instanceof ProlificSerialDriver) {
            return (f.getInterfaceClass() == USB_CLASS_VENDOR_SPEC || f.getInterfaceClass() == USB_CLASS_COMM)
                    && address(f, 0x83, USB_ENDPOINT_XFER_BULK) && address(f, 0x02, USB_ENDPOINT_XFER_BULK)
                    && address(f, 0x81, USB_ENDPOINT_XFER_INT);
        }
        return false;
    }
    private static boolean bulkPair(UsbInterface f) {
        return has(f, USB_DIR_IN, USB_ENDPOINT_XFER_BULK) && has(f, USB_DIR_OUT, USB_ENDPOINT_XFER_BULK);
    }

    private static boolean has(UsbInterface f, int direction, int type) {
        for (int i = 0; i < f.getEndpointCount(); i++) if (is(f.getEndpoint(i), direction, type)) return true;
        return false;
    }

    private static boolean address(UsbInterface f, int addr, int type) {
        for (int i = 0; i < f.getEndpointCount(); i++) {
            UsbEndpoint e = f.getEndpoint(i);
            if (e.getAddress() == addr && e.getType() == type) return true;
        }
        return false;
    }

    private static boolean is(UsbEndpoint e, int direction, int type) {
        return e.getDirection() == direction && e.getType() == type;
    }
}
