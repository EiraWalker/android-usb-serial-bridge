package io.github.eirawalker.usbserialbridge.example;

import android.content.Context;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import io.github.eirawalker.usbserialbridge.Wire;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Native Android Binder client. Call from a worker thread; no Termux or hidden APIs required. */
public final class BridgeClient {
    private final IBinder endpoint;

    private BridgeClient(IBinder endpoint) {
        this.endpoint = endpoint;
    }

    public static BridgeClient connect(Context context) throws IOException {
        ProviderInfo provider = context.getPackageManager().resolveContentProvider(Wire.AUTHORITY, 0);
        if (provider == null || !Wire.PACKAGE.equals(provider.packageName)
                || !Wire.AUTHORITY.equals(provider.authority)) {
            throw new IOException("Expected USB Serial Bridge provider is not installed or visible.");
        }
        final Bundle offer;
        try {
            offer = context.getContentResolver().call(Uri.parse("content://" + Wire.AUTHORITY),
                    Wire.GET_BRIDGE, null, null);
        } catch (IllegalArgumentException | SecurityException unavailable) {
            throw new IOException("USB Serial Bridge provider is no longer available to this app.", unavailable);
        }
        IBinder endpoint = offer == null ? null : offer.getBinder(Wire.BINDER_KEY);
        if (endpoint == null) {
            throw new IOException("No broker endpoint. Open USB Serial Bridge and approve this application.");
        }
        return new BridgeClient(endpoint);
    }

    public List<Port> list() throws IOException, RemoteException {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(Wire.DESCRIPTOR);
            transact(Wire.LIST, request, reply);
            Bundle rows = reply.readBundle();
            if (rows == null || reply.dataAvail() != 0) throw new IOException("Invalid LIST reply.");
            String[] labels = rows.getStringArray("devices");
            String[] names = rows.getStringArray("names");
            int[] vid = rows.getIntArray("vid");
            int[] pid = rows.getIntArray("pid");
            int[] ports = rows.getIntArray("ports");
            int[] granted = rows.getIntArray("granted");
            if (labels == null || names == null || vid == null || pid == null || ports == null || granted == null
                    || labels.length != names.length || vid.length != names.length || pid.length != names.length
                    || ports.length != names.length || granted.length != names.length) {
                throw new IOException("Invalid LIST columns.");
            }
            List<Port> result = new ArrayList<>(names.length);
            for (int i = 0; i < names.length; i++) {
                if (labels[i] == null || names[i] == null || names[i].isEmpty() || ports[i] < 0
                        || vid[i] < 0 || vid[i] > 0xffff || pid[i] < 0 || pid[i] > 0xffff
                        || (granted[i] != 0 && granted[i] != 1)) throw new IOException("Invalid LIST row.");
                result.add(new Port(labels[i], names[i], vid[i], pid[i], ports[i], granted[i] == 1));
            }
            return Collections.unmodifiableList(result);
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    /** Returns an immediately usable duplex stream. The caller owns and must close it. */
    public ParcelFileDescriptor open(Port selected, int baud) throws IOException, RemoteException {
        if (selected == null || !Wire.validSerial(baud, 8, 1, 0)) {
            throw new IllegalArgumentException("Select a listed port and a supported baud rate.");
        }
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(Wire.DESCRIPTOR);
            request.writeString(selected.deviceName);
            request.writeInt(selected.portIndex);
            request.writeInt(baud);
            request.writeInt(8);
            request.writeInt(1);
            request.writeInt(0);
            transact(Wire.OPEN, request, reply);
            ParcelFileDescriptor channel = ParcelFileDescriptor.CREATOR.createFromParcel(reply);
            if (reply.dataAvail() != 0) {
                channel.close();
                throw new IOException("Invalid OPEN reply.");
            }
            return channel;
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    private void transact(int operation, Parcel request, Parcel reply) throws IOException, RemoteException {
        if (!endpoint.transact(operation, request, reply, 0)) throw new IOException("Unknown broker operation.");
        reply.readException();
        int status = reply.readInt();
        if (status != Wire.OK) throw new BrokerStatus(status);
    }

    public static final class Port {
        public final String label;
        public final String deviceName;
        public final int vendorId;
        public final int productId;
        public final int portIndex;
        public final boolean granted;

        private Port(String label, String deviceName, int vendorId, int productId, int portIndex, boolean granted) {
            this.label = label;
            this.deviceName = deviceName;
            this.vendorId = vendorId;
            this.productId = productId;
            this.portIndex = portIndex;
            this.granted = granted;
        }
    }

    public static final class BrokerStatus extends IOException {
        private static final long serialVersionUID = 1L;
        public final int code;

        private BrokerStatus(int code) {
            super("USB Serial Bridge status " + code);
            this.code = code;
        }
    }
}
