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
    public static final int OK = 0;
    public static final int DENIED = 1;
    public static final int NOT_RUNNING = 2;
    public static final int NO_DEVICE = 3;
    public static final int NO_PERMISSION = 4;
    public static final int BUSY = 5;
    public static final int IO_ERROR = 6;
    public static final int BAD_ARGUMENT = 7;

    public static boolean validSerial(int baud, int bits, int stop, int parity) {
        return baud >= 50 && baud <= 4_000_000 && bits >= 5 && bits <= 8
                && stop >= 1 && stop <= 3 && parity >= 0 && parity <= 4;
    }
}
