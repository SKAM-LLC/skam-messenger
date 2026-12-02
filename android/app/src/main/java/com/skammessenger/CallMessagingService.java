package com.skammessenger;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import com.google.firebase.messaging.RemoteMessage;

// Входящий звонок летит "голым" data-сообщением без notification-блока
// (см. server/push.js) — именно поэтому этот код вообще получает шанс
// отработать: если бы был notification-блок, Android при свёрнутом
// приложении показал бы системную плашку САМ, минуя onMessageReceived
// полностью (так и устроены "сообщения" — там этого достаточно). Для
// звонка этого мало — нужен полноэкранный попап с кнопками, как в
// Телеграме, а не строчка в шторке, поэтому строим его вручную.
// Раньше это было голое data-сообщение и уже ловило баги на агрессивной
// экономии батареи (Xiaomi/Samsung и т.п. могут не разбудить процесс на
// голый data-пуш) — теперь, когда приложение явно исключено из
// оптимизации батареи (см. README/деплой), риск сильно ниже. Для
// остальных типов (сообщения) поведение не трогаем.
// Firebase's own service - the push plugin that passed the rest to the page
// is gone with the page.
public class CallMessagingService extends com.google.firebase.messaging.FirebaseMessagingService {
    @Override public void onNewToken(@androidx.annotation.NonNull String token) {
        // Installation-wide native snapshot only; no slot/account, connection or registration here.
        NativePushTokenInbox.record(getApplicationContext(), token);
        super.onNewToken(token); // Never log the token.
    }

    private static final String TAG = "SKAM-Call";
    // ВАЖНО: у уже созданного канала настройки (звук, громкость, поток) menять
    // нельзя — система их игнорирует до переустановки приложения. Поэтому при
    // смене параметров канала меняем и его ID: старый "calls" звучал тихим
    // уведомлением, новый звонит РИНГТОНОМ по громкости звонка (см. ниже).
    static final String CHANNEL_ID = "calls_v2";
    static final int NOTIFICATION_ID = 7001;
    static final int MESSAGE_NOTIFICATION_ID = 7100;
    static final String MESSAGE_CHANNEL_ID = MessageSound.MESSAGES;
    static String messageTag(String chat) { return "skam-message:" + chat; }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage remoteMessage) {
        if (!dispatch(getApplicationContext(), remoteMessage.getData(), remoteMessage.getSentTime(), remoteMessage.getTtl()))
            super.onMessageReceived(remoteMessage);
    }

    /** A wake from the phone's own channel (KeepAliveService) - the same handling as a Firebase one. Main. */
    static void handleWake(Context ctx, java.util.Map<String, String> data) {
        try { dispatch(ctx, data, System.currentTimeMillis(), 0); } catch (RuntimeException e) { Log.w(TAG, "channel wake not handled: " + e.getClass().getSimpleName()); }
    }

    /** One wake's data, from Firebase or the phone's own channel; false: a legacy notification message the plugin shows. */
    static boolean dispatch(Context ctx, java.util.Map<String, String> data, long sentTime, int providerTtl) {
        String type = data.get("type");
        // A native sealed wake is retained without opening any slot or using its keys.
        // Always consume this discriminator, including malformed input: no legacy/JS fallback.
        if ("message-v2".equals(type)) {
            NativePushWake.receive(ctx, data, MainActivity.isInForeground());
            // The closed app receives the queue itself while its opener lasts.
            if (!MainActivity.isInForeground()) BackgroundIntake.INSTANCE.kick(ctx);
            return true;
        }
        // The server's «receive the rest» after a background run that left messages behind.
        if ("intake-more".equals(type)) {
            Log.w(TAG, "background intake: the server asks for the rest");
            if (!MainActivity.isInForeground()) BackgroundIntake.INSTANCE.kick(ctx);
            return true;
        }
        // An account unused for most of its chosen time (server/account-away.js): the phone says it a week before.
        if ("away".equals(type)) {
            com.skammessenger.chats.AwayNotice.show(ctx, data);
            return true;
        }
        // A new post of «S.K.A.M - news» (its title only, public words): shown by the app itself.
        if ("official".equals(type)) {
            com.skammessenger.chats.NewsNotice.show(ctx, data);
            return true;
        }
        Log.d(TAG, "onMessageReceived: incoming call=" + "call".equals(type));
        if ("call".equals(type)) {
            // Приложение открыто, человек в нём и связь с сервером есть —
            // карточка звонка и так сейчас появится сама (см.
            // calls.js:handleCallSignal по WebSocket). Показывать поверх неё
            // ещё и системную плашку незачем. Пункт 61 (2026-10-14): на экране
            // кода, после блокировки или пока связь восстанавливается сокета
            // нет, звонок до страницы не дойдёт — тогда плашка нужна, как для
            // свёрнутого приложения, иначе звонок 45 с не звонит нигде.
            if (MainActivity.isInForeground() && NetPlugin.signedIn()) {
                Log.d(TAG, "onMessageReceived: приложение на переднем плане и на связи, системную плашку не показываем");
                return true;
            }
            String ref = data.get(IncomingCallUi.REF);
            long expiresAt, remainingMs;
            try {
                String expiry = data.get(IncomingCallUi.EXPIRY);
                String remaining = data.get(IncomingCallUi.REMAINING);
                if (remaining == null) {
                    // Legacy push: local identity only, never matches a decrypted
                    // invite and therefore only opens the app for manual acceptance.
                    ref = java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "");
                    expiresAt = Math.max(1, sentTime) + IncomingCallState.TTL_MS;
                    remainingMs = IncomingCallState.TTL_MS;
                } else {
                    expiresAt = Long.parseLong(expiry);
                    remainingMs = Long.parseLong(remaining);
                    if (remainingMs <= 0 || remainingMs > IncomingCallState.TTL_MS) return true;
                }
                // FCM enforces transit/queue TTL. getSentTime() is an epoch on a
                // different clock; subtracting the phone wall clock can falsely
                // expire a new call. Decrypted WS binding further shortens this.
                if (providerTtl > 0) remainingMs = Math.min(remainingMs, providerTtl * 1000L);
            } catch (NumberFormatException error) { return true; }
            // The caller's name, when the wake names the caller sealed for this phone.
            if (IncomingCallState.validRef(ref)) IncomingCallCaller.remember(ref, callerName(ctx, data));
            showIncomingCallNotification(ctx, ref, expiresAt, remainingMs);
            return true;
        }
        // A sealed message push (UI audit S11-02): this phone names the sender itself; Google saw only ciphertext.
        String box = data.get("box");
        if ("message".equals(type) && box != null) {
            if (MainActivity.isInForeground()) return true;   // the open app shows it itself
            showMessageNotification(ctx, box);
            return true;
        }
        // Сообщение при ОТКРЫТОМ приложении: его и так покажет сам мессенджер
        // (баннер внутри, см. notifications.js по WebSocket) — системная
        // плашка сверху была бы дублем. Когда приложение свёрнуто/убито,
        // сюда вообще не попадаем: у пуша о сообщении есть notification-блок
        // (см. server/push.js), и Android рисует плашку сам, минуя этот код.
        if (MainActivity.isInForeground()) {
            Log.d(TAG, "onMessageReceived: приложение открыто, системную плашку сообщения не показываем");
            return true;
        }
        return false;
    }

    /** The caller a call wake names, sealed for this phone: a v2 hint under the notification slot's route key, or a legacy box
     * under this phone's notification key; the name from this phone's own copy of the names. Null when it cannot say. */
    private static String callerName(Context ctx, java.util.Map<String, String> data) {
        String hint = data.get("hint");
        if (hint != null) return NativePushNames.callerName(ctx, hint);
        String box = data.get("box");
        if (box == null) return null;
        org.json.JSONObject meta = PushPrivacy.openCall(ctx, box);
        if (meta == null) return null;
        String name = PushPrivacy.names(ctx).optString(meta.optString("s", ""), "");
        return name.isEmpty() ? null : name;
    }

    private static void showMessageNotification(Context ctx, String box) {
        if (Build.VERSION.SDK_INT >= 33 && ActivityCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
        org.json.JSONObject meta = PushPrivacy.open(ctx, box);
        org.json.JSONObject names = PushPrivacy.names(ctx);
        String sender = meta == null ? "" : meta.optString("s", "");
        boolean group = meta != null && meta.has("g");
        String chat = meta == null ? null : group ? "group:" + meta.optLong("g") : "dm:" + sender;
        String who = names.optString(sender, "");
        String title, text;
        // Texts follow the phone's language (res/values-*/calls.xml).
        if (chat == null) { title = "SKAM"; text = ctx.getString(R.string.msg_new); }
        else if (group) {
            String groupName = names.optString("g:" + meta.optLong("g"), "");
            title = groupName.isEmpty() ? ctx.getString(R.string.msg_group) : groupName;
            text = (who.isEmpty() ? ctx.getString(R.string.msg_new) : ctx.getString(R.string.msg_new_from, who));
        } else {
            title = who.isEmpty() ? ctx.getString(R.string.msg_new) : who;
            text = who.isEmpty() ? ctx.getString(R.string.msg_from_new_peer) : ctx.getString(R.string.msg_new);
        }
        NotificationManager manager = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        MessageSound.messages(ctx, manager);
        String tag = chat == null ? "skam-message:unknown" : messageTag(chat);
        // A second message from the same chat updates the same line instead of stacking.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) for (android.service.notification.StatusBarNotification shown : manager.getActiveNotifications())
            if (tag.equals(shown.getTag())) { text = group && !who.isEmpty() ? ctx.getString(R.string.msg_new_many_from, who) : ctx.getString(R.string.msg_new_many); break; }
        Intent open = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (chat != null) { open.putExtra(MainActivity.EXTRA_OPEN_CHAT, chat); PushPrivacy.rememberPosted(ctx, chat); }
        PendingIntent tap = PendingIntent.getActivity(ctx, tag.hashCode(), open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        // On a locked screen that hides private content, only "SKAM · Новое сообщение" is shown.
        android.app.Notification hidden = new NotificationCompat.Builder(ctx, MESSAGE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_skam).setContentTitle("SKAM").setContentText(ctx.getString(R.string.msg_new)).build();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, MESSAGE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_skam)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSound(MessageSound.uri(ctx)) // Android 7 (no channels)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setAutoCancel(true)
            .setContentIntent(tap);
        manager.notify(tag, MESSAGE_NOTIFICATION_ID, builder.build());
    }

    private static void showIncomingCallNotification(Context ctx, String ref, long expiresAt, long remainingMs) {
        Log.d(TAG, "showIncomingCallNotification: building notification");
        IncomingCallState.Session session = IncomingCallUi.begin(ctx, ref, expiresAt, remainingMs, false);
        if (session == null || session.consumed) return;
        IncomingRingtone.stop();
        NotificationManager manager = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID);
            if (channel == null) {
                channel = new NotificationChannel(CHANNEL_ID, ctx.getString(R.string.call_channel_incoming), NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(ctx.getString(R.string.call_channel_sound));
                channel.enableVibration(true);
                channel.setVibrationPattern(new long[] { 0, 800, 600, 800, 600, 800 });
                // Звоним РИНГТОНОМ, а не звуком уведомления: USAGE_NOTIFICATION_RINGTONE
                // проигрывается через поток звонка (громкость звонка/рингтона на
                // телефоне), а не через тихий поток уведомлений — раньше при
                // максимальной громкости телефона звонок было почти не слышно
                // ровно поэтому.
                android.media.AudioAttributes attrs = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                channel.setSound(
                    android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE),
                    attrs
                );
                channel.setBypassDnd(true);
                manager.createNotificationChannel(channel);
                // Старый тихий канал больше не нужен — иначе он останется
                // висеть в настройках уведомлений отдельным пунктом.
                manager.deleteNotificationChannel("calls");
            }
        }

        android.app.Notification notification = notification(ctx, session);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ActivityCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "showIncomingCallNotification: нет POST_NOTIFICATIONS, пропускаем");
            return; // разрешения нет — звук пуш всё равно проиграл (см. push.js), молча пропускаем баннер
        }
        Log.d(TAG, "showIncomingCallNotification: notify() вызван");
        IncomingCallUi.notifyIfCurrent(ctx, session, notification);
    }

    /** The body/fullscreen route only shows controls; Accept is a distinct one-shot action. */
    static android.app.Notification notification(Context ctx, IncomingCallState.Session session) {
        // getString(R.string.call_accept) — разворачиваем приложение на передний план С extra
        // "acceptCall": CallRtcPlugin его читает (load()/handleOnNewIntent)
        // и сообщает JS, а calls.js уже сам жмёт "принять" по-настоящему —
        // никакого второго нажатия внутри приложения больше не требуется.
        Intent openIntent = IncomingCallUi.intent(ctx, MainActivity.class, session, "accept");
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        openIntent.putExtra("acceptCall", true);
        PendingIntent acceptPending = PendingIntent.getActivity(
            ctx, 0, openIntent,
            PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent declineIntent = IncomingCallUi.intent(ctx, CallActionReceiver.class, session, "decline");
        declineIntent.setAction(CallActionReceiver.ACTION_DECLINE);
        PendingIntent declinePending = PendingIntent.getBroadcast(
            ctx, 0, declineIntent,
            PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        // Кнопка getString(R.string.call_accept) — СТРОГО getActivity() напрямую на MainActivity.
        // Раньше она шла через CallActionReceiver (чтобы самим погасить
        // уведомление) — и это молча не работало: Android 12+ блокирует
        // "трамплины" (уведомление -> ресивер -> startActivity), в логах
        // "Indirect notification activity start (trampoline) blocked" +
        // "Background activity launch blocked", уведомление гасло, а
        // приложение не открывалось. Прямой activity-PendingIntent из
        // уведомления — единственный разрешённый путь: тап человека даёт
        // приложению право подняться на передний план. Уведомление гасим
        // уже изнутри (см. CallRtcPlugin — он его снимает, увидев extra).
        PendingIntent acceptActionPending = acceptPending;

        // Полноэкранный попап (IncomingCallActivity) — то, что реально
        // выезжает само поверх экрана, даже заблокированного. Кнопки на
        // самой плашке (ниже) — запасной путь на случай, если система
        // full-screen intent не покажет (например, второй активный вызов).
        Intent fullScreenIntent = IncomingCallUi.intent(ctx, IncomingCallActivity.class, session, "show");
        fullScreenIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent fullScreenPending = PendingIntent.getActivity(
            ctx, 0, fullScreenIntent,
            PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        // The caller's name when the wake named it.
        String caller = IncomingCallCaller.name(session.ref);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_call_notification)
            .setColor(0xFF21409A) // фирменный синий приложения
            // An unknown caller is said so, never "SKAM" alone.
            .setContentTitle(caller != null ? caller : ctx.getString(R.string.call_unknown_caller))
            .setContentText(ctx.getString(R.string.call_notification_title))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            // Keep the waiting call reachable if its screen is closed with Back.
            // Accept, decline, remote end and the original timeout explicitly remove it.
            .setAutoCancel(false)
            .setTimeoutAfter(Math.max(1, IncomingCallState.remaining(session, android.os.SystemClock.elapsedRealtime())))
            // Opening the notification must never request an answer.
            .setContentIntent(fullScreenPending)
            .setFullScreenIntent(fullScreenPending, true)
            .addAction(0, ctx.getString(R.string.call_decline), declinePending)
            .addAction(0, ctx.getString(R.string.call_accept), acceptActionPending)
            // До Android 8 канала нет вообще, звук/поток берутся отсюда —
            // ставим тот же рингтон и тот же поток звонка, чтобы на старых
            // прошивках звонок был так же громким, как на новых.
            .setSound(
                android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE),
                android.media.AudioManager.STREAM_RING
            )
            .setVibrate(new long[] { 0, 800, 600, 800, 600, 800 });
        return builder.build();
    }
}
