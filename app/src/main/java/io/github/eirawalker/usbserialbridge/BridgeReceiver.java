package io.github.eirawalker.usbserialbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/** Bootstrap for a local shell without a ContentResolver. No USB or caller authorization here. */
public final class BridgeReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Wire.ACTION.equals(intent.getAction())) return;
        Parcel offer = Parcel.obtain();
        try {
            Bundle extras = intent.getExtras();
            IBinder callback = extras == null ? null : extras.getBinder(Wire.CALLBACK_KEY);
            if (callback == null) return;
            offer.writeInterfaceToken(Wire.OFFER);
            offer.writeStrongBinder(new BridgeBinder(context));
            callback.transact(IBinder.FIRST_CALL_TRANSACTION, offer, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException | RuntimeException deadOrMalformedCallback) {
            // The receiver is public; stale or invalid callbacks are ordinary input failures.
        } finally {
            offer.recycle();
        }
    }
}
