package com.skammessenger;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** One bounded native notification; no peer identity, SDP or decrypted content. */
final class IncomingCallUi {
    static final String REF = "callRef", TOKEN = "callActionToken", EXPIRY = "callExpiresAt";
    static final String REMAINING = "callRemainingMs", DEADLINE = "deadlineElapsed", BOOT = "deadlineBoot";
    static final String ACCEPT = "acceptCall";
    private static final String STORE = "skam-incoming-call";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<IncomingCallActivity> visible = new WeakReference<>(null);
    private static WeakReference<CallRtcPlugin> listener = new WeakReference<>(null);
    private static boolean activeCall;
    private static final String PROCESS_BOOT = "process-" + UUID.randomUUID();

    static String bootId(Context context) {
        try { return "boot-" + Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT); }
        catch (Settings.SettingNotFoundException | SecurityException error) {
            // If this device hides BOOT_COUNT, reuse only within this process;
            // never treat an elapsed deadline from a previous boot as live.
            return PROCESS_BOOT;
        }
    }

    private static IncomingCallState load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE);
        IncomingCallState state = new IncomingCallState();
        if (!bootId(context).equals(prefs.getString(BOOT, null))) return state;
        String ref = prefs.getString(REF, null), token = prefs.getString(TOKEN, null);
        if (IncomingCallState.validRef(ref) && IncomingCallState.validExpiry(prefs.getLong(EXPIRY, 0)) && token != null)
            state.current = new IncomingCallState.Session(ref, prefs.getLong(EXPIRY, 0), prefs.getLong(DEADLINE, 0), token,
                prefs.getBoolean("bound", false), prefs.getBoolean("consumed", false));
        for (String entry : prefs.getStringSet("retired", new HashSet<>())) {
            String[] parts = entry.split(":", 2);
            if (parts.length == 2 && IncomingCallState.validRef(parts[0])) {
                try { state.retired.put(parts[0], Long.parseLong(parts[1])); } catch (NumberFormatException ignored) {}
            }
        }
        return state;
    }
    private static void save(Context context, IncomingCallState state) {
        SharedPreferences.Editor editor = context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear();
        editor.putString(BOOT, bootId(context));
        if (state.current != null) {
            IncomingCallState.Session session = state.current;
            editor.putString(REF, session.ref).putString(TOKEN, session.token).putLong(EXPIRY, session.expiresAt)
                .putLong(DEADLINE, session.deadline)
                .putBoolean("bound", session.bound).putBoolean("consumed", session.consumed);
        }
        Set<String> retired = new HashSet<>();
        state.retired.forEach((ref, expires) -> retired.add(ref + ":" + expires));
        editor.putStringSet("retired", retired);
        // Persist before dispatching an Activity/listener, including cold start.
        if (!editor.commit()) throw new IllegalStateException("Cannot persist incoming call state");
    }
    static synchronized IncomingCallState.Session begin(Context context, String ref, long expiresAt, long remainingMs, boolean bound) {
        if (!bound && activeCall) return null;
        long now = SystemClock.elapsedRealtime();
        if (bound && IncomingCallState.validRef(ref) && IncomingCallState.validExpiry(expiresAt) && remainingMs > 0 && remainingMs <= IncomingCallState.TTL_MS) {
            // A decline can already be durable while the WebView decrypts the
            // invitation. Its authoritative WS lifetime only shortens that action.
            SharedPreferences pending = context.getSharedPreferences(STORE + "-decline", Context.MODE_PRIVATE);
            if (bootId(context).equals(pending.getString(BOOT, null)) && ref.equals(pending.getString(REF, null)) && expiresAt == pending.getLong(EXPIRY, 0)) {
                long deadline = Math.min(pending.getLong(DEADLINE, 0), now + remainingMs);
                if (!pending.edit().putLong(DEADLINE, deadline).commit()) throw new IllegalStateException("Cannot persist incoming call action");
            }
        }
        IncomingCallState state = load(context);
        String previous = state.current != null ? state.current.ref : null;
        IncomingCallState.Session session = state.begin(ref, expiresAt, remainingMs, UUID.randomUUID().toString(), bound, now);
        save(context, state);
        if (previous != null && (state.current == null || !previous.equals(state.current.ref))) hide(context, previous);
        if (session != null) {
            scheduleExpiry(context.getApplicationContext(), session);
        }
        return session;
    }
    static Intent intent(Context context, Class<?> target, IncomingCallState.Session session, String action) {
        // Extras alone do not distinguish PendingIntents. Never retarget an old
        // notification's Accept to a newer invite through UPDATE_CURRENT.
        return new Intent(context, target).setData(Uri.parse("skam-call:" + action + ":" + session.token))
            .putExtra(REF, session.ref).putExtra(TOKEN, session.token).putExtra(EXPIRY, session.expiresAt);
    }
    static synchronized IncomingCallState.Session current(Context context, Intent intent) {
        if (intent == null) return null;
        IncomingCallState state = load(context);
        return state.match(intent.getStringExtra(REF), intent.getStringExtra(TOKEN), SystemClock.elapsedRealtime());
    }
    static synchronized boolean hasCurrent(Context context) {
        IncomingCallState state = load(context);
        state.prune(SystemClock.elapsedRealtime());
        return state.current != null;
    }
    static synchronized IncomingCallState.Session pendingAccept(Context context, IncomingCallState.Session pending) {
        if (pending == null) return null;
        IncomingCallState state = load(context);
        state.prune(SystemClock.elapsedRealtime());
        IncomingCallState.Session current = state.current;
        return current != null && current.consumed && current.ref.equals(pending.ref) && current.token.equals(pending.token) && current.expiresAt == pending.expiresAt
            ? current : null;
    }
    static synchronized IncomingCallState.Session takeAccept(Context context, Intent intent) {
        if (intent == null) return null;
        boolean requested = intent.getBooleanExtra(ACCEPT, false);
        String ref = intent.getStringExtra(REF), token = intent.getStringExtra(TOKEN);
        // BridgeActivity can deliver the same launch Intent through load + onNewIntent.
        intent.removeExtra(ACCEPT); intent.removeExtra(REF); intent.removeExtra(TOKEN); intent.removeExtra(EXPIRY);
        if (!requested) return null;
        IncomingCallState state = load(context);
        String previous = state.current != null ? state.current.ref : null;
        IncomingCallState.Session session = state.accept(ref, token, SystemClock.elapsedRealtime());
        save(context, state);
        if (session != null) hide(context, session.ref);
        else if (previous != null && state.current == null) hide(context, previous);
        return session;
    }
    static synchronized void finish(Context context, String ref) {
        IncomingCallState state = load(context);
        boolean wasCurrent = state.current != null && state.current.ref.equals(ref);
        state.finish(ref, SystemClock.elapsedRealtime());
        save(context, state);
        if (wasCurrent) hide(context, ref);
        else closeActivity(ref);
    }
    static void decline(Context context, Intent intent) { decline(context, intent, null); }
    /** Besides the decline the app sends end to end once it is opened, the server is told at once with this
     * phone's decline-only Keystore key (calls/CallDeclineKey) - the caller sees «отклонено» even while this phone is locked.
     * [done] runs after that request (a receiver's goAsync finish), or at once when there is no call to decline. */
    static void decline(Context context, Intent intent, Runnable done) {
        String ref = null;
        try { ref = declineLocal(context, intent); }
        finally {
            if (ref != null) com.skammessenger.calls.CallDeclineKey.declineInBackground(ref, done);
            else if (done != null) done.run();
        }
    }
    private static synchronized String declineLocal(Context context, Intent intent) {
        IncomingCallState.Session session = current(context, intent);
        if (session == null) return null;
        if (!context.getSharedPreferences(STORE + "-decline", Context.MODE_PRIVATE).edit()
            .clear().putString(REF, session.ref).putLong(EXPIRY, session.expiresAt)
            .putLong(DEADLINE, session.deadline).putString(BOOT, bootId(context)).commit())
            throw new IllegalStateException("Cannot persist incoming call action");
        finish(context, session.ref);
        CallRtcPlugin plugin = listener.get();
        if (plugin != null) plugin.incomingDeclineAvailable();
        return session.ref;
    }
    static synchronized void listen(CallRtcPlugin plugin) {
        listener = new WeakReference<>(plugin);
    }
    static synchronized IncomingCallState.Session takeDecline(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(STORE + "-decline", Context.MODE_PRIVATE);
        String ref = prefs.getString(REF, null);
        long expiresAt = prefs.getLong(EXPIRY, 0);
        long deadline = prefs.getLong(DEADLINE, 0);
        boolean sameBoot = bootId(context).equals(prefs.getString(BOOT, null));
        if (!prefs.edit().clear().commit()) throw new IllegalStateException("Cannot consume incoming call action");
        return sameBoot && IncomingCallState.validRef(ref) && IncomingCallState.validExpiry(expiresAt) && IncomingCallState.validDeadline(deadline, SystemClock.elapsedRealtime())
            ? new IncomingCallState.Session(ref, expiresAt, deadline, "", false, true) : null;
    }
    static synchronized void expire(Context context, String ref, String token) {
        IncomingCallState state = load(context);
        // An alarm from A must never cancel B, even after process death.
        SharedPreferences prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE);
        if (!ref.equals(prefs.getString(REF, null)) || token == null || !token.equals(prefs.getString(TOKEN, null))) return;
        state.finish(ref, SystemClock.elapsedRealtime()); save(context, state); hide(context, ref);
    }
    static synchronized void setActive(boolean active) { activeCall = active; }
    static synchronized void notifyIfCurrent(Context context, IncomingCallState.Session session, Notification notification) {
        IncomingCallState state = load(context);
        if (activeCall || state.match(session.ref, session.token, SystemClock.elapsedRealtime()) == null) return;
        if (Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(context,
            android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        try {
            androidx.core.app.NotificationManagerCompat.from(context).notify(CallMessagingService.NOTIFICATION_ID, notification);
            // The push's line shows the call now: SKAM's own line for it (calls/SocketCallNotice), if up first, goes (review 2026-11-04).
            final Context app = context.getApplicationContext();
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> com.skammessenger.calls.SocketCallNotice.INSTANCE.hide(app));
        } catch (SecurityException denied) {
            // Permission can be revoked between the check and notification delivery.
            android.util.Log.w("IncomingCallUi", "Notification permission unavailable");
        }
    }
    /** The name learned once the call's invite came - the
     * waiting notification (without ringing again) and its call screen say it now. */
    static synchronized void named(Context context, String ref, String name) {
        if (!IncomingCallState.validRef(ref) || name == null || name.trim().isEmpty()) return;
        IncomingCallCaller.remember(ref, name);
        IncomingCallState state = load(context);
        state.prune(SystemClock.elapsedRealtime());
        IncomingCallState.Session session = state.current;
        if (session != null && ref.equals(session.ref) && !session.consumed) {
            Notification notification = CallMessagingService.notification(context, session);
            notification.flags |= Notification.FLAG_ONLY_ALERT_ONCE;
            notifyIfCurrent(context, session, notification);
        }
        IncomingCallActivity shown = visible.get();
        if (shown != null && ref.equals(shown.displayedRef())) MAIN.post(() -> shown.showName(name));
    }
    static synchronized void attach(IncomingCallActivity activity) {
        visible = new WeakReference<>(activity);
        // onCreate attaches before inflating the layout and binding its existing action listeners.
        MAIN.post(() -> styleIncomingCall(activity));
    }
    static synchronized void detach(IncomingCallActivity activity) { if (visible.get() == activity) visible.clear(); }
    static synchronized void arm(Context context, IncomingCallState.Session session) {
        // Re-arm persisted notifications/Activities after process death. Keep the
        // original local deadline; opening the Activity does not start a fresh TTL.
        scheduleExpiry(context.getApplicationContext(), session);
    }
    private static void styleIncomingCall(IncomingCallActivity activity) {
        if (!activity.isFinishing() && !activity.isDestroyed()) applyTone(activity);
    }
    private static int dp(Context context, float value) {
        return Math.round(value * .88f * context.getResources().getDisplayMetrics().density);
    }
    private static void toneText(android.widget.TextView text, int font, float size, int color) {
        text.setTypeface(com.skammessenger.wallet.AppFonts.INSTANCE.get(text.getContext(), font));
        text.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, size * .88f);
        text.setTextColor(color);text.setIncludeFontPadding(false);text.setLetterSpacing(-.011f);
        androidx.core.widget.TextViewCompat.setLineHeight(text,
            Math.round(size * .88f * text.getResources().getDisplayMetrics().scaledDensity * 1.3f));
    }
    private static void applyTone(IncomingCallActivity activity) {
        android.view.View root = activity.findViewById(R.id.incoming_call_root);
        if (root == null || Boolean.TRUE.equals(root.getTag(R.id.call_tone_applied))) return;
        root.setTag(R.id.call_tone_applied, true);
        root.animate().cancel();root.setAlpha(1f); // Immediate controls; no new motion, including reduced motion.
        root.setBackground(new CallScreenDrawable(CallScreenDrawable.Kind.BACKGROUND, activity));
        android.view.Window window = activity.getWindow();
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false); // the bars are see-through by the theme
        if (Build.VERSION.SDK_INT >= 29) {
            window.setStatusBarContrastEnforced(false);window.setNavigationBarContrastEnforced(false);
        }
        androidx.core.view.WindowInsetsControllerCompat bars = new androidx.core.view.WindowInsetsControllerCompat(window, root);
        bars.setAppearanceLightStatusBars(false);bars.setAppearanceLightNavigationBars(false);
        android.widget.LinearLayout body = activity.findViewById(R.id.incoming_call_body);
        body.setPadding(0, dp(activity, 48), 0, dp(activity, 72));
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            androidx.core.graphics.Insets safe = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            body.setPadding(safe.left, Math.max(dp(activity, 48), safe.top), safe.right, Math.max(dp(activity, 72), safe.bottom));
            return insets;
        });
        androidx.core.view.ViewCompat.requestApplyInsets(root);
        activity.findViewById(R.id.call_top_space).setVisibility(android.view.View.GONE);
        android.widget.TextView security = activity.findViewById(R.id.call_security);
        body.removeView(security);
        android.widget.LinearLayout.LayoutParams top = new android.widget.LinearLayout.LayoutParams(-2, -2);
        top.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        body.addView(security, 0, top);
        security.setMinimumHeight(dp(activity, 44));security.setGravity(android.view.Gravity.CENTER);security.setText(R.string.call_tone_encrypted);
        toneText(security, R.font.tone_golos_medium, 13f, 0xb8f5f5f7);
        CallScreenDrawable lock = new CallScreenDrawable(CallScreenDrawable.Kind.LOCK);
        lock.setBounds(0, 0, dp(activity, 13), dp(activity, 13));
        security.setCompoundDrawablesRelative(lock, null, null, null);security.setCompoundDrawablePadding(dp(activity, 6));
        android.widget.TextView avatar = activity.findViewById(R.id.call_avatar);
        android.widget.LinearLayout.LayoutParams avatarSize = new android.widget.LinearLayout.LayoutParams(dp(activity, 120), dp(activity, 120));
        avatarSize.topMargin = dp(activity, 92);avatar.setLayoutParams(avatarSize);
        avatar.setBackground(new CallScreenDrawable(CallScreenDrawable.Kind.AVATAR));
        toneText(avatar, R.font.tone_golos_semibold, 46f, android.graphics.Color.WHITE);
        // The caller's name when the wake named it sealed for this phone; otherwise an unknown
        // caller, never "SKAM".
        String caller = IncomingCallCaller.name(activity.displayedRef());
        String identity = caller != null ? caller : activity.getString(R.string.call_unknown_caller);
        avatar.setText(identity.substring(0, identity.offsetByCodePoints(0, 1)).toUpperCase());
        avatar.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        android.widget.TextView name = activity.findViewById(R.id.call_name);
        name.setText(identity);name.setGravity(android.view.Gravity.CENTER);
        toneText(name, R.font.tone_golos_medium, 34f, 0xfff5f5f7);name.setLetterSpacing(-.03f);
        name.setMaxLines(2);name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        android.widget.LinearLayout.LayoutParams nameSize = new android.widget.LinearLayout.LayoutParams(-1, -2);
        nameSize.topMargin = dp(activity, 28);nameSize.setMarginStart(dp(activity, 24));nameSize.setMarginEnd(dp(activity, 24));
        name.setLayoutParams(nameSize);
        android.widget.TextView status = new android.widget.TextView(activity);
        status.setId(R.id.call_status);status.setText(R.string.call_tone_incoming_audio);status.setGravity(android.view.Gravity.CENTER);
        toneText(status, R.font.tone_golos_regular, 17f, 0xb8f5f5f7);status.setFontFeatureSettings("tnum");
        android.widget.LinearLayout.LayoutParams statusSize = new android.widget.LinearLayout.LayoutParams(-1, -2);
        statusSize.topMargin = dp(activity, 10);statusSize.setMarginStart(dp(activity, 24));statusSize.setMarginEnd(dp(activity, 24));
        body.addView(status, body.indexOfChild(name) + 1, statusSize);
        android.widget.LinearLayout actions = activity.findViewById(R.id.call_actions);
        actions.setPadding(dp(activity, 44), 0, dp(activity, 44), 0);
        for (int id : new int[]{R.id.call_decline_column, R.id.call_accept_column}) {
            android.widget.LinearLayout column = activity.findViewById(id);
            column.setLayoutParams(new android.widget.LinearLayout.LayoutParams(dp(activity, 72), -2));
            column.setMinimumWidth(dp(activity, 72));
        }
        actions.addView(new android.view.View(activity), 1, new android.widget.LinearLayout.LayoutParams(0, 0, 1f));
        for (int id : new int[]{R.id.btn_decline, R.id.btn_accept}) {
            android.view.View button = activity.findViewById(id);
            button.setLayoutParams(new android.widget.LinearLayout.LayoutParams(dp(activity, 72), dp(activity, 72)));
            CallScreenDrawable disc = new CallScreenDrawable(id == R.id.btn_accept ? CallScreenDrawable.Kind.ACCEPT : CallScreenDrawable.Kind.DECLINE);
            android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
            mask.setShape(android.graphics.drawable.GradientDrawable.OVAL);mask.setColor(android.graphics.Color.WHITE);
            button.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33ffffff), disc, mask));
        }
        for (int id : new int[]{R.id.call_decline_label, R.id.call_accept_label}) {
            android.widget.TextView label = activity.findViewById(id);
            toneText(label, R.font.tone_golos_medium, 12.5f, 0xc7f5f5f7);
            android.widget.LinearLayout.LayoutParams labelSize = (android.widget.LinearLayout.LayoutParams) label.getLayoutParams();
            labelSize.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT;labelSize.topMargin = dp(activity, 8);
            label.setGravity(android.view.Gravity.CENTER);
            label.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            label.requestLayout();
        }
    }
    private static void closeActivity(String ref) {
        MAIN.post(() -> {
            IncomingCallActivity activity = visible.get();
            if (activity != null && ref.equals(activity.displayedRef())) activity.finish();
        });
    }
    private static void hide(Context context, String ref) {
        IncomingRingtone.stop();
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(CallMessagingService.NOTIFICATION_ID);
        closeActivity(ref);
    }
    private static void scheduleExpiry(Context context, IncomingCallState.Session session) {
        long remaining = Math.max(1, IncomingCallState.remaining(session, SystemClock.elapsedRealtime()));
        // Handler delay is monotonic: clock correction must not leave UI behind.
        MAIN.postDelayed(() -> expire(context, session.ref, session.token), remaining);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // NotificationCompat.setTimeoutAfter is a no-op before API 26.
            Intent intent = intent(context, CallActionReceiver.class, session, "expire").setAction(CallActionReceiver.ACTION_EXPIRE);
            PendingIntent pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_CANCEL_CURRENT);
            AlarmManager alarm = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarm != null) alarm.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + remaining, pending);
        }
    }
}
