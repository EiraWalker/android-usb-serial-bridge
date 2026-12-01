package io.github.eirawalker.usbserialbridge.termux;

import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import io.github.eirawalker.usbserialbridge.Wire;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** app_process entry point, running under the existing Termux app UID. */
public final class TermuxBridge {
    private static final String TERMUX_PACKAGE = "com.termux";
    private static final String RECEIVER = Wire.PACKAGE + ".BridgeReceiver";
    private static final int PER_USER_RANGE = 100_000;
    // Allow the broker's 60-second BLE setup after up to 6 seconds of discovery.
    private static final long BLE_SETUP_SECONDS = 70;
    private static final int DATA_BITS = 8;
    private static final int STOP_BITS = 1;
    private static final int PARITY = 0;

    private TermuxBridge() { }

    public static void main(String[] args) {
        boolean ble = args.length >= 2 && "ble".equals(args[1]);
        try (ParcelFileDescriptor stream = start(args, ble)) {
            if (stream != null) {
                FileDescriptor fd = stream.getFileDescriptor();
                boolean wake = !ble && Boolean.parseBoolean(args[5]);
                boolean miniterm = args.length == (ble ? 4 : 7);
                try {
                    SerialStream.relay(new FileInputStream(FileDescriptor.in), new FileOutputStream(FileDescriptor.out),
                            new FileInputStream(fd), new FileOutputStream(fd), wake, miniterm);
                } finally {
                    if (ble && stream.canDetectErrors()) {
                        try {
                            stream.checkError();
                        } catch (IOException failure) {
                            throw new BridgeFailure("BLE stream error reported by the broker. Check Bluetooth, the board and the foreground service.");
                        }
                    }
                }
            }
        } catch (BridgeFailure failure) {
            fail(failure.getMessage());
        } catch (TimeoutException failure) {
            fail(ble ? "BLE setup timed out. Check the selected device, pairing and the bridge foreground service."
                    : "The broker did not respond. Open USB Serial Bridge and start or resume its foreground service.");
        } catch (ReflectiveOperationException | LinkageError failure) {
            fail("This Android build did not allow the app_process Binder bootstrap. Use the Android client example instead.");
        } catch (SecurityException failure) {
            fail("Android denied Binder access. Check the installed broker, Termux approval and UID metadata.");
        } catch (Exception failure) {
            fail((ble ? "The BLE Binder connection or byte stream ended (" : "The Binder connection or serial stream ended (")
                    + failure.getClass().getSimpleName() + ").");
        }
        System.exit(0);
    }

    private static ParcelFileDescriptor start(String[] args, boolean ble) throws Exception {
        boolean listing = args.length == 2 && "list".equals(args[1]);
        boolean openShape = args.length == 6 || (args.length == 7 && "miniterm".equals(args[6]));
        if (ble) {
            if (args.length != 3 && !(args.length == 4 && "miniterm".equals(args[3]))) {
                throw new BridgeFailure("Invalid launcher arguments. Run usb-serial ble --help.");
            }
            if (!Wire.validBleAddress(args[2])) {
                throw new BridgeFailure("Invalid BLE address. Pass the address selected in USB Serial Bridge.");
            }
        } else if (!listing && (!openShape || !"open".equals(args[1])
                || !("true".equals(args[5]) || "false".equals(args[5])))) {
            throw new BridgeFailure("Invalid launcher arguments. Run usb-serial --help.");
        }
        int ownUid = Process.myUid();
        int expectedUid = Integer.parseInt(args[0]);
        int appId = expectedUid % PER_USER_RANGE;
        if (expectedUid == ownUid || expectedUid / PER_USER_RANGE != ownUid / PER_USER_RANGE
                || appId < 10_000 || appId > 19_999) {
            throw new BridgeFailure("Invalid broker UID metadata. See the Termux installation instructions.");
        }
        FutureTask<ParcelFileDescriptor> work = new FutureTask<>(() -> {
            IBinder broker = connect(expectedUid, ownUid / PER_USER_RANGE);
            if (listing) {
                list(broker).print();
                return null;
            }
            if (ble) return openBle(broker, args[2]);
            int port = Integer.parseInt(args[3]);
            int baud = Integer.parseInt(args[4]);
            if (port < 0 || !Wire.validSerial(baud, DATA_BITS, STOP_BITS, PARITY)) {
                throw new BridgeFailure("Invalid port or baud rate. Run usb-serial open --help.");
            }
            String device = args[2].isEmpty() ? list(broker).selectSingleDevice(port) : args[2];
            return open(broker, device, port, baud);
        });
        Thread initial = new Thread(work, "usb-serial-connect");
        initial.setDaemon(true);
        initial.start();
        try {
            return work.get(ble ? BLE_SETUP_SECONDS : 15, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof LinkageError) throw (LinkageError) cause;
            throw failure;
        }
    }

    private static IBinder connect(int expectedUid, int user) throws Exception {
        ArrayBlockingQueue<IBinder> reply = new ArrayBlockingQueue<>(1);
        IBinder callback = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel ignored, int flags) {
                if (code != IBinder.FIRST_CALL_TRANSACTION || (flags & IBinder.FLAG_ONEWAY) == 0
                        || Binder.getCallingUid() != expectedUid) return false;
                data.enforceInterface(Wire.OFFER);
                IBinder endpoint = data.readStrongBinder();
                return endpoint != null && !(endpoint instanceof Binder) && data.dataAvail() == 0
                        && reply.offer(endpoint);
            }
        };
        Intent request = new Intent(Wire.ACTION).setClassName(Wire.PACKAGE, RECEIVER)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        Bundle extras = new Bundle();
        extras.putBinder(Wire.CALLBACK_KEY, callback);
        request.putExtras(extras);
        sendBootstrap(request, user);
        IBinder endpoint = reply.poll(6, TimeUnit.SECONDS);
        if (endpoint == null) {
            throw new BridgeFailure("No reply from the pinned broker UID. Open USB Serial Bridge, check Termux approval, "
                    + "and refresh UID metadata if the app or Android profile changed.");
        }
        return endpoint;
    }

    private static void sendBootstrap(Intent request, int user) throws ReflectiveOperationException, BridgeFailure {
        // This process has no registered ActivityThread. AMS checks that our UID owns the
        // creator package; send via IActivityManager rather than PendingIntent.send().
        int broadcast = 1; // ActivityManager.INTENT_SENDER_BROADCAST
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT;
        Object manager = ActivityManager.class.getMethod("getService").invoke(null);
        Class<?> am = Class.forName("android.app.IActivityManager");
        Object target;
        try {
            Method get = am.getMethod("getIntentSenderWithFeature", int.class, String.class, String.class,
                    IBinder.class, String.class, int.class, Intent[].class, String[].class,
                    int.class, Bundle.class, int.class);
            target = get.invoke(manager, broadcast, TERMUX_PACKAGE, null, null, null,
                    Process.myPid(), new Intent[]{request}, null, flags, null, user);
        } catch (NoSuchMethodException absent) {
            Method get = am.getMethod("getIntentSender", int.class, String.class,
                    IBinder.class, String.class, int.class, Intent[].class, String[].class,
                    int.class, Bundle.class, int.class);
            target = get.invoke(manager, broadcast, TERMUX_PACKAGE, null, null,
                    Process.myPid(), new Intent[]{request}, null, flags, null, user);
        }
        if (!(target instanceof IInterface)) throw new BridgeFailure("Android did not create a broker broadcast.");
        Class<?> sender = Class.forName("android.content.IIntentSender");
        Class<?> receiver = Class.forName("android.content.IIntentReceiver");
        int result;
        try {
            Class<?> application = Class.forName("android.app.IApplicationThread");
            Method send = am.getMethod("sendIntentSender", application, sender, IBinder.class, int.class,
                    Intent.class, String.class, receiver, String.class, Bundle.class);
            result = (Integer) send.invoke(manager, null, target, null, 0, null, null, null, null, null);
        } catch (NoSuchMethodException older) {
            Method send = am.getMethod("sendIntentSender", sender, IBinder.class, int.class,
                    Intent.class, String.class, receiver, String.class, Bundle.class);
            result = (Integer) send.invoke(manager, target, null, 0, null, null, null, null, null);
        }
        if (result < 0) throw new BridgeFailure("Android declined the broker broadcast. Check the installed apps.");
    }

    private static PortList list(IBinder broker) throws Exception {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(Wire.DESCRIPTOR);
            transact(broker, Wire.LIST, request, reply);
            Bundle rows = reply.readBundle();
            if (rows == null || reply.dataAvail() != 0) throw new BridgeFailure("Malformed serial port list.");
            return new PortList(rows.getStringArray("devices"), rows.getStringArray("names"),
                    rows.getIntArray("vid"), rows.getIntArray("pid"), rows.getIntArray("ports"),
                    rows.getIntArray("granted"));
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    private static ParcelFileDescriptor open(IBinder broker, String name, int port, int baud) throws Exception {
        Parcel request = Parcel.obtain();
        try {
            request.writeInterfaceToken(Wire.DESCRIPTOR);
            request.writeString(name);
            request.writeInt(port);
            request.writeInt(baud);
            request.writeInt(DATA_BITS);
            request.writeInt(STOP_BITS);
            request.writeInt(PARITY);
            return openStream(broker, Wire.OPEN, request);
        } finally {
            request.recycle();
        }
    }

    private static ParcelFileDescriptor openBle(IBinder broker, String address) throws Exception {
        Parcel request = Parcel.obtain();
        try {
            request.writeInterfaceToken(Wire.DESCRIPTOR);
            request.writeString(address);
            return openStream(broker, Wire.BLE_OPEN, request);
        } catch (RemoteException failure) {
            throw new BridgeFailure("The BLE Binder request failed. Check that USB Serial Bridge is running and supports BLE.");
        } finally {
            request.recycle();
        }
    }

    private static ParcelFileDescriptor openStream(IBinder broker, int operation, Parcel request) throws Exception {
        Parcel reply = Parcel.obtain();
        try {
            transact(broker, operation, request, reply);
            ParcelFileDescriptor fd = ParcelFileDescriptor.CREATOR.createFromParcel(reply);
            if (reply.dataAvail() != 0) {
                fd.close();
                throw new BridgeFailure("Malformed serial descriptor reply.");
            }
            return fd;
        } finally {
            reply.recycle();
        }
    }

    private static void transact(IBinder broker, int operation, Parcel request, Parcel reply) throws Exception {
        if (!broker.transact(operation, request, reply, 0)) {
            if (operation == Wire.BLE_OPEN) {
                throw new BridgeFailure("The installed broker does not support BLE. Update USB Serial Bridge and its Termux client.");
            }
            throw new BridgeFailure("The installed broker does not handle this protocol version.");
        }
        reply.readException();
        int status = reply.readInt();
        switch (status) {
            case Wire.OK: return;
            case Wire.DENIED: throw new BridgeFailure("Approve Termux in USB Serial Bridge, then retry.");
            case Wire.NOT_RUNNING: throw new BridgeFailure("Open USB Serial Bridge and start or resume its foreground service.");
            default: break;
        }
        throw new BridgeFailure(operation == Wire.BLE_OPEN ? bleError(status) : usbError(status));
    }

    private static String usbError(int status) {
        switch (status) {
            case Wire.NO_DEVICE: return "No matching serial port. Attach a supported device and run usb-serial list.";
            case Wire.NO_PERMISSION: return "Enable the port and grant Android USB access in USB Serial Bridge, then retry.";
            case Wire.BUSY: return "The USB serial port is busy. Close the other session and retry.";
            case Wire.IO_ERROR: return "The broker could not open the USB serial port. Check the cable, device and settings.";
            case Wire.BAD_ARGUMENT: return "The broker rejected these serial settings. Check usb-serial open --help.";
            default: return "Unknown broker status: " + status;
        }
    }

    private static String bleError(int status) {
        switch (status) {
            case Wire.NO_DEVICE: return "No matching selected BLE device. Check Bluetooth and select the exact board in USB Serial Bridge.";
            case Wire.NO_PERMISSION: return "Grant Nearby devices access to USB Serial Bridge and enable Bluetooth, then retry.";
            case Wire.BUSY: return "The BLE shell is busy. Close the other session and retry.";
            case Wire.IO_ERROR: return "The broker could not open the BLE shell. Check Bluetooth, the selected board and pairing.";
            case Wire.BAD_ARGUMENT: return "The broker rejected the BLE address. Check usb-serial ble --help.";
            case Wire.BLE_TIMEOUT: return "BLE setup timed out. Check the board and complete Android pairing promptly when prompted.";
            case Wire.BLE_CONNECT_FAILED: return "The broker could not connect to the selected BLE device. Check Bluetooth and the board.";
            case Wire.BLE_PROFILE_MISMATCH: return "The selected device does not expose the expected BLE shell profile. Check the board firmware.";
            case Wire.BLE_SUBSCRIBE_FAILED: return "The broker could not enable BLE shell notifications. Check the selected board and retry.";
            case Wire.BLE_START_FAILED: return "The broker could not start the BLE shell relay. Reopen USB Serial Bridge and retry.";
            case Wire.BLE_SECURITY_FAILED: return "BLE pairing or link security failed. Check the board pairing window and Android pairing prompt.";
            default: return "Unknown BLE broker status: " + status;
        }
    }

    private static final class BridgeFailure extends IOException {
        private static final long serialVersionUID = 1L;
        BridgeFailure(String message) { super(message); }
    }

    private static final class PortList {
        private final String[] labels;
        private final String[] names;
        private final int[] vid;
        private final int[] pid;
        private final int[] ports;
        private final int[] granted;

        PortList(String[] labels, String[] names, int[] vid, int[] pid, int[] ports, int[] granted)
                throws BridgeFailure {
            if (labels == null || names == null || vid == null || pid == null || ports == null || granted == null
                    || labels.length != names.length || vid.length != names.length || pid.length != names.length
                    || ports.length != names.length || granted.length != names.length) {
                throw new BridgeFailure("Malformed serial port list columns.");
            }
            for (int i = 0; i < names.length; i++) {
                if (labels[i] == null || names[i] == null || names[i].isEmpty() || ports[i] < 0
                        || vid[i] < 0 || vid[i] > 0xffff || pid[i] < 0 || pid[i] > 0xffff
                        || (granted[i] != 0 && granted[i] != 1)) {
                    throw new BridgeFailure("Malformed serial port list row.");
                }
            }
            this.labels = labels;
            this.names = names;
            this.vid = vid;
            this.pid = pid;
            this.ports = ports;
            this.granted = granted;
        }

        String selectSingleDevice(int port) throws BridgeFailure {
            if (names.length == 0) throw new BridgeFailure("No supported USB serial device is attached.");
            boolean hasPort = false;
            for (int i = 0; i < names.length; i++) {
                if (!names[0].equals(names[i])) {
                    throw new BridgeFailure("Multiple devices are attached. Run usb-serial list and pass --device.");
                }
                if (ports[i] == port) hasPort = true;
            }
            if (!hasPort) throw new BridgeFailure("No such port on the attached device. Run usb-serial list.");
            return names[0];
        }

        void print() {
            System.out.println("DEVICE\tPORT\tVID:PID\tUSB-GRANTED\tLABEL");
            for (int i = 0; i < names.length; i++) {
                System.out.printf(Locale.ROOT, "%s\t%d\t%04x:%04x\t%s\t%s%n", forDisplay(names[i]), ports[i],
                        vid[i], pid[i], granted[i] == 1 ? "yes" : "no", forDisplay(labels[i]));
            }
        }

        // USB product strings are untrusted terminal input; never print control characters.
        private static String forDisplay(String value) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\\') text.append("\\\\");
                else if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) {
                    text.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                } else text.append(c);
            }
            return text.toString();
        }
    }

    private static void fail(String message) {
        System.err.println("usb-serial: " + message);
        System.exit(1);
    }
}
