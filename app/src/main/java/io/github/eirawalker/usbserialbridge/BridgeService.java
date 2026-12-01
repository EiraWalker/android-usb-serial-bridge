package io.github.eirawalker.usbserialbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/** Keeps explicitly enabled, Android-authorized ports available to local Binder clients. */
public final class BridgeService extends Service {
    private static final String CHANNEL = "serial_bridge";
    private static final String STOP = Wire.PACKAGE + ".STOP";
    private static final int NOTIFICATION_ID = 1;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BridgeState state;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (state.maintain()) {
                handler.postDelayed(this, 1500);
            } else {
                state.stop();
                stopSelf();
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        state = BridgeState.get(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if ((intent != null && STOP.equals(intent.getAction())) || !state.hasEnabledTransport()) {
            state.stop();
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            state.foregroundStarted();
            handler.removeCallbacks(tick);
            handler.post(tick);
        } catch (RuntimeException grantLostOrStartDisallowed) {
            state.stop();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(tick);
        if (state.isRunning()) state.stop();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(
                CHANNEL, "USB serial bridge", NotificationManager.IMPORTANCE_LOW));
        PendingIntent show = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, BridgeService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("USB Serial Bridge is running")
                .setContentText("Approved apps can open enabled USB ports or the selected BLE board")
                .setContentIntent(show)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "Stop bridge", stop).build())
                .build();
    }
}
