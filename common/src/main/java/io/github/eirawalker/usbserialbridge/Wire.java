package io.github.eirawalker.usbserialbridge;

/** Version 1 of the local Binder interface. No commands or connection codes are interpreted. */
public final class Wire {
    private Wire() { }

    public static final String PACKAGE = "io.github.eirawalker.usbserialbridge";
    public static final String AUTHORITY = PACKAGE + ".bridge";
    public static final String DESCRIPTOR = PACKAGE + ".ISerialBroker.v1";
    public static final String OFFER = PACKAGE + ".IBridgeOffer.v1";
    public static final String ACTION = PACKAGE + ".BRIDGE";
    public static final String BINDER_KEY = "bridge";
    public static final String CALLBACK_KEY = "callback";
    public static final String GET_BRIDGE = "getBridge";

    public static final int LIST = 1;
    public static final int OPEN = 2;
    public static final int BLE_OPEN = 3; // IBinder.FIRST_CALL_TRANSACTION + 2
    public static final int OK = 0;
    public static final int DENIED = 1;
    public static final int NOT_RUNNING = 2;
    public static final int NO_DEVICE = 3;
    public static final int NO_PERMISSION = 4;
    public static final int BUSY = 5;
    public static final int IO_ERROR = 6;
    public static final int BAD_ARGUMENT = 7;
    // BLE_OPEN only. USB status numbers and parcel layouts are unchanged.
    public static final int BLE_TIMEOUT = 8;
    public static final int BLE_CONNECT_FAILED = 9;
    public static final int BLE_PROFILE_MISMATCH = 10;
    public static final int BLE_SUBSCRIBE_FAILED = 11;
    public static final int BLE_START_FAILED = 12;
    public static final int BLE_SECURITY_FAILED = 13;

    public static boolean validBleAddress(String address) {
        if (address == null || address.length() != 17) return false;
        for (int i = 0; i < 17; i++) {
            char c = address.charAt(i);
            if (i % 3 == 2 ? c != ':' : !(c >= '0' && c <= '9' || c >= 'A' && c <= 'F')) return false;
        }
        return true;
    }

    public static boolean validSerial(int baud, int bits, int stop, int parity) {
        return baud >= 50 && baud <= 4_000_000 && bits >= 5 && bits <= 8
                && stop >= 1 && stop <= 3 && parity >= 0 && parity <= 4;
    }
}
