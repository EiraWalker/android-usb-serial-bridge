package io.github.eirawalker.usbserialbridge;

import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;

/** The discovery handle conveys no authority; authorization occurs on every operation. */
final class BridgeBinder extends Binder {
    private final Context context;

    BridgeBinder(Context context) {
        this.context = context.getApplicationContext();
        attachInterface(null, Wire.DESCRIPTOR);
    }

    @Override protected boolean onTransact(int operation, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (operation != Wire.LIST && operation != Wire.OPEN && operation != Wire.BLE_OPEN) {
            return super.onTransact(operation, data, reply, flags);
        }
        data.enforceInterface(Wire.DESCRIPTOR);
        if (reply == null || (flags & FLAG_ONEWAY) != 0) return false;
        final int uid = Binder.getCallingUid();
        final long token = Binder.clearCallingIdentity();
        try {
            BridgeState state = BridgeState.get(context);
            if (!state.permits(uid)) return status(reply, Wire.DENIED);
            if (operation == Wire.LIST) {
                if (data.dataAvail() != 0) return status(reply, Wire.BAD_ARGUMENT);
                Bundle rows = state.listFor(uid);
                if (rows == null) return status(reply, Wire.DENIED);
                status(reply, Wire.OK);
                reply.writeBundle(rows);
                return true;
            }

            BridgeState.OpenResult result;
            if (operation == Wire.BLE_OPEN) {
                String address = readBleAddress(data);
                if (address == null) return status(reply, Wire.BAD_ARGUMENT);
                result = state.openBle(uid, address);
            } else {
                OpenRequest request = OpenRequest.read(data);
                if (request == null) return status(reply, Wire.BAD_ARGUMENT);
                result = state.open(uid, request.name, request.port, request.baud,
                        request.bits, request.stop, request.parity);
            }
            try {
                status(reply, result.code);
                if (result.peer != null) result.peer.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            } finally {
                SerialRelay.close(result.peer);
            }
            return true;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static String readBleAddress(Parcel data) {
        try {
            String address = data.readString();
            return data.dataAvail() == 0 && Wire.validBleAddress(address) ? address : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static boolean status(Parcel reply, int code) {
        reply.writeNoException();
        reply.writeInt(code);
        return true;
    }

    private static final class OpenRequest {
        final String name;
        final int port, baud, bits, stop, parity;

        OpenRequest(String name, int port, int baud, int bits, int stop, int parity) {
            this.name = name;
            this.port = port;
            this.baud = baud;
            this.bits = bits;
            this.stop = stop;
            this.parity = parity;
        }

        static OpenRequest read(Parcel data) {
            try {
                String name = data.readString();
                if (name == null || name.isEmpty() || name.length() > 255 || data.dataAvail() != 5 * Integer.BYTES) {
                    return null;
                }
                int port = data.readInt();
                int baud = data.readInt();
                int bits = data.readInt();
                int stop = data.readInt();
                int parity = data.readInt();
                return port < 0 || !Wire.validSerial(baud, bits, stop, parity) ? null
                        : new OpenRequest(name, port, baud, bits, stop, parity);
            } catch (RuntimeException malformed) {
                return null;
            }
        }
    }
}
