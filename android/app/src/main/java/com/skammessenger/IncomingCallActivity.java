package com.skammessenger;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.graphics.Typeface;
import androidx.core.content.res.ResourcesCompat;
import androidx.appcompat.app.AppCompatActivity;

// Полноэкранный попап входящего звонка — как в Телеграме: разворачивается
// сам, даже поверх заблокированного экрана (её запускает CallMessagingService
// через full-screen intent на CallStyle-уведомлении). "Принять" открывает
// основное приложение — там уже привычная карточка звонка с настоящим
// приёмом WebRTC; сама эта Activity к сигналингу отношения не имеет,
// она только про то, чтобы человек вообще ЗАМЕТИЛ звонок.
public class IncomingCallActivity extends AppCompatActivity {
    private String callRef;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!bindIntent(getIntent())) return;
        IncomingCallUi.attach(this);
        Log.d("SKAM-Call", "IncomingCallActivity.onCreate запущена");

        // showWhenLocked/turnScreenOn в манифесте достаточно для API 27+;
        // для более старых версий дублируем теми же флагами окна.
        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        );

        setContentView(R.layout.activity_incoming_call);
        float density = getResources().getDisplayMetrics().density;
        View root = findViewById(R.id.incoming_call_root);
        // The theme read here: a call can open SKAM cold, before anything else read it (UI audit 2026-11-01).
        root.setBackground(new CallScreenDrawable(CallScreenDrawable.Kind.BACKGROUND, this));
        applyHandwriting(root, Typeface.create("sans-serif", Typeface.NORMAL));
        // The call's own near-black under the see-through bars (the theme's window ground, AppTheme.IncomingCall) until the
        // tone draws the screen under them (UI audit 2026-11-01; Play Console 2026-11-17, edge to edge).
        root.setAlpha(0f);
        root.animate().alpha(1f).setDuration(220).start();
        findViewById(R.id.call_avatar).setBackground(new CallScreenDrawable(CallScreenDrawable.Kind.AVATAR));
        showCaller();
        for (int id : new int[] { R.id.btn_accept, R.id.btn_decline }) {
            View button = findViewById(id);
            button.setBackgroundTintList(null);
            button.setStateListAnimator(null);
            button.setBackground(new CallScreenDrawable(id == R.id.btn_accept ? CallScreenDrawable.Kind.ACCEPT : CallScreenDrawable.Kind.DECLINE));
        }

        findViewById(R.id.btn_accept).setOnClickListener(v -> {
            IncomingCallState.Session session = IncomingCallUi.current(this, getIntent());
            if (session == null) { finish(); return; }
            // Fold5 2026-11-19: «Принять» on a locked phone opened SKAM under the lock screen and closed this screen - the person
            // saw only the lock screen, nothing asked to unlock, and the caller got «не отвечает». Android's own unlock (the
            // fingerprint or the phone's code) is asked here first; the call is taken once the phone is open, and a cancelled
            // unlock leaves this screen as it was.
            android.app.KeyguardManager keyguard = getSystemService(android.app.KeyguardManager.class);
            if (Build.VERSION.SDK_INT >= 26 && keyguard != null && keyguard.isKeyguardLocked()) {
                keyguard.requestDismissKeyguard(this, new android.app.KeyguardManager.KeyguardDismissCallback() {
                    @Override public void onDismissSucceeded() { acceptNow(); }
                    @Override public void onDismissError() { acceptNow(); }
                });
                return;
            }
            acceptNow();
        });

        findViewById(R.id.btn_decline).setOnClickListener(v -> { IncomingCallUi.decline(this, getIntent()); finish(); });
    }

    /** «Принять»: the app opens with the call to take (its controller answers it there). */
    private void acceptNow() {
        if (isFinishing() || isDestroyed()) return;
        IncomingCallState.Session session = IncomingCallUi.current(this, getIntent());
        if (session == null) { finish(); return; }
        Intent openIntent = IncomingCallUi.intent(this, MainActivity.class, session, "accept");
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        // См. CallRtcPlugin.EXTRA_ACCEPT_CALL — без этого попап просто
        // открывал приложение, а сам звонок так и продолжал звонить,
        // ожидая ВТОРОГО нажатия "принять" уже внутри.
        openIntent.putExtra("acceptCall", true);
        startActivity(openIntent);
        finish(); // MainActivity consumes the one-shot action and hides its notification.
    }

    /** Who calls, when the wake named the caller; otherwise an unknown caller, as the tone styling
     * shows. */
    private void showCaller() {
        String caller = IncomingCallCaller.name(callRef);
        showName(caller != null ? caller : getString(R.string.call_unknown_caller));
    }
    /** The name on the screen - also one learned while it shows (IncomingCallUi.named). */
    void showName(String identity) {
        TextView name = findViewById(R.id.call_name), avatar = findViewById(R.id.call_avatar);
        if (name == null || avatar == null || identity == null || identity.isEmpty()) return;
        name.setText(identity);
        avatar.setText(identity.substring(0, identity.offsetByCodePoints(0, 1)).toUpperCase());
    }

    private boolean bindIntent(Intent intent) {
        IncomingCallState.Session session = IncomingCallUi.current(this, intent);
        if (session == null) { finish(); return false; }
        callRef = session.ref;
        IncomingCallUi.arm(this, session);
        return true;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (IncomingCallUi.current(this, intent) == null) {
            // A delayed fullscreen Intent from A must not close an active B.
            if (IncomingCallUi.current(this, getIntent()) == null) finish();
            return;
        }
        setIntent(intent);
        bindIntent(intent); // singleInstance reuses the Activity; buttons read the new exact session.
        showCaller();
    }

    String displayedRef() { return callRef; }
    @Override protected void onResume() {
        super.onResume();
        if (IncomingCallUi.current(this, getIntent()) == null) finish();
    }
    @Override protected void onDestroy() { IncomingCallUi.detach(this); super.onDestroy(); }

    private void applyHandwriting(View view, Typeface font) {
        if (view instanceof TextView) ((TextView) view).setTypeface(font);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) applyHandwriting(group.getChildAt(i), font);
        }
    }

}
