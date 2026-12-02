package com.skammessenger;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

// Здесь живёт ТОЛЬКО "Отклонить". "Принять" раньше тоже шло через этот
// ресивер (чтобы самим погасить уведомление) — и молча не работало:
// Android 12+ запрещает "трамплины" (уведомление -> ресивер -> запуск
// приложения), в логах "Indirect notification activity start (trampoline)
// blocked" + "Background activity launch blocked", уведомление гасло, а
// приложение так и не открывалось. Теперь "Принять" — прямой
// activity-PendingIntent (см. CallMessagingService), а уведомление
// снимается уже изнутри приложения (см. CallRtcPlugin).
//
// "Отклонить": приложение может быть полностью закрыто в этот момент, а
// ключи шифрования разблокируются только паролем внутри самого
// приложения — по-честному отправить подписанный "reject" собеседнику
// отсюда нечем. Просто гасим своё уведомление; звонящий всё равно узнает
// об отказе по истечении собственного таймера ожидания ответа (см.
// calls.js:startCall).
public class CallActionReceiver extends BroadcastReceiver {
    public static final String ACTION_DECLINE = "com.skammessenger.CALL_DECLINE";
    public static final String ACTION_EXPIRE = "com.skammessenger.CALL_EXPIRE";
    public static final String EXTRA_NOTIFICATION_ID = "notificationId";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        // The server's decline request may outlive onReceive by a few seconds: the receiver stays alive for it.
        if (ACTION_DECLINE.equals(intent.getAction())) { PendingResult pending = goAsync(); IncomingCallUi.decline(context, intent, pending::finish); }
        else if (ACTION_EXPIRE.equals(intent.getAction())) {
            String ref = intent.getStringExtra(IncomingCallUi.REF);
            if (IncomingCallState.validRef(ref)) IncomingCallUi.expire(context, ref, intent.getStringExtra(IncomingCallUi.TOKEN));
        }
    }
}
