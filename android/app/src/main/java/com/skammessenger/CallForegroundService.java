package com.skammessenger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

// Держит процесс живым, пока разговор реально идёт — без этого Android
// (особенно агрессивный Samsung, как на тестовом телефоне) может прибить
// фоновый процесс, если во время звонка свернуть приложение: разговор
// просто обрывается. Стартует/останавливается из JS вместе со сменой
// статуса звонка на "active"/завершением — см. calls.js и
// CallRtcPlugin.startCallForeground/stopCallForeground.
//
// Стартуем ТОЛЬКО когда звонок уже "active" (не на "ringing") — иначе на
// Android 14+ startForeground() с типом microphone падает с
// SecurityException, если RECORD_AUDIO ещё не выдан (на входящий звонок
// разрешение спрашивается только в момент принятия, см.
// CallRtcPlugin.hasMicPermission). К моменту "active" WebRTC уже реально
// захватил микрофон — разрешение гарантированно уже есть.
public class CallForegroundService extends Service {
    private static final String TAG = "SKAM-CallFg";
    // The ongoing call's notice stays in the shade
    // without a heads-up or a sound, on a quiet channel of its own (the ringing of an incoming call keeps its own channel).
    private static final String CHANNEL_ID = "call_ongoing";
    private static final int NOTIFICATION_ID = 7002;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String peerName = intent != null ? intent.getStringExtra("peerName") : null;
        if (peerName == null || peerName.isEmpty()) peerName = getString(R.string.call_peer);

        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID);
            if (channel == null) {
                channel = new NotificationChannel(CHANNEL_ID, getString(R.string.call_ongoing_channel), NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                channel.enableVibration(false);
                channel.setSound(null, null);
                manager.createNotificationChannel(channel);
            }
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_call_notification)
            .setColor(0xFF21409A)
            .setContentTitle(getString(R.string.call_active_title, peerName))
            .setContentText(getString(R.string.call_notification_return))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(openPending)
            .build();

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            // Не даём этому уронить сам звонок — без foreground-защиты он
            // просто чуть более уязвим к фоновым ограничениям, не более того.
            Log.e(TAG, "startForeground failed", e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
