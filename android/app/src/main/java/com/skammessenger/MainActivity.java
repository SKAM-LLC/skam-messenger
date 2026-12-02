package com.skammessenger;

import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.widget.FrameLayout;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.splashscreen.SplashScreen;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.skammessenger.history.NativeAccountEntryCryptoCall;
import com.skammessenger.history.NativeAccountEntryPrivatePage;
import com.skammessenger.host.ModuleHost;
import com.skammessenger.host.SkamModule;

/**
 * SKAM's one screen. No WebView, no page and no
 * Capacitor any more - a plain activity that makes the app's modules (what were the Capacitor plugins) and hands them its
 * lifecycle; NativeTextPlugin starts the native session once they are bound.
 */
public class MainActivity extends AppCompatActivity {
    private ModuleHost host;
    /** The app's modules (Capacitor's bridge.getPlugin(id).instance). */
    public <T extends SkamModule> T module(Class<T> type) { return host == null ? null : host.module(type); }

    /** The native entry's barrier and its epoch (it was the page's; the native entry still keeps one at a time). */
    private final NativeAccountEntryPrivatePage nativeEntryPage = new NativeAccountEntryPrivatePage();
    public NativeAccountEntryPrivatePage getNativeEntryPage() { return nativeEntryPage; }
    /** A fresh native start (what a fresh page document was): every earlier entry's epoch ends. */
    void nativeEntryPageChanged() {
        try { nativeEntryPage.pageChanged(); }
        catch (RuntimeException failed) {
            // A failed cancellation leaves the gate closed; never reopen it optimistically.
            try { nativeEntryPage.close(); } catch (RuntimeException alsoIgnored) { }
        }
    }

    private NativeAccountEntryMount nativeEntryMount;
    /** A native gesture asks for the native account entry (an open that found the cutover unfinished). Main only. */
    boolean requestNativeEntry() {
        if (nativeEntryMount == null) nativeEntryMount = new NativeAccountEntryMount(this, nativeEntryPage);
        return nativeEntryMount.request();
    }
    NativeAccountEntryMount nativeEntryMountForTest() { return nativeEntryMount; }
    /** The native account entry is being mounted or is on screen (it owns the window until it releases). Main. */
    boolean nativeEntryShown() {
        NativeAccountEntryMount m = nativeEntryMount;
        return m != null && (m.getState() == NativeAccountEntryMount.State.ACQUIRING || m.getState() == NativeAccountEntryMount.State.MOUNTED);
    }
    /** A new account's or a restore's exact bootstrap (the vault's own create/unlock made it) opens the native first setup. */
    public void startNativeFirstSetup(NativeAccountEntryCryptoCall.FirstSetup exact) {
        try {
            requireNativeFirstSetup(exact);
            NativeTextPlugin text = module(NativeTextPlugin.class);
            if (text == null) throw new IllegalStateException("Unavailable");
            text.checkStoredNativeEntry(stored -> {
                try {
                    requireNativeFirstSetup(exact);
                    if (nativeEntryMount == null) nativeEntryMount = new NativeAccountEntryMount(this, nativeEntryPage);
                    if (stored || !nativeEntryMount.requestFirstSetup(exact)) throw new IllegalStateException("Unavailable");
                } catch (RuntimeException refused) { refuseNativeFirstSetup(exact); }
            }, () -> refuseNativeFirstSetup(exact));
        } catch (RuntimeException refused) { refuseNativeFirstSetup(exact); }
    }
    private void requireNativeFirstSetup(NativeAccountEntryCryptoCall.FirstSetup exact) {
        exact.requireCurrent();
        if (isFinishing() || isDestroyed() || !getLifecycle().getCurrentState()
                .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) throw new IllegalStateException("Unavailable");
    }
    private void refuseNativeFirstSetup(NativeAccountEntryCryptoCall.FirstSetup exact) {
        // Review 2026-10-27: a refused first setup never leaves the creation's picture over the app.
        runOnUiThread(() -> com.skammessenger.history.NativeCreatingCover.Companion.dropWhole(false));
        try {
            requireNativeFirstSetup(exact);
            android.widget.Toast.makeText(this, R.string.no_page_setup_stopped, android.widget.Toast.LENGTH_LONG).show();
        } catch (RuntimeException stale) { }
    }

    // Whether SKAM is in front right now (CallMessagingService: no system notice over an incoming call shown by the app).
    private static volatile boolean inForeground = false;
    public static boolean isInForeground() { return inForeground; }

    // A tapped message notification asks to open its chat (UI audit S11-02). Only chats this phone has itself shown a
    // notification for are accepted, so another app cannot make SKAM open an arbitrary conversation.
    static final String EXTRA_OPEN_CHAT = "com.skammessenger.OPEN_CHAT";
    private static volatile String pendingChat;
    static synchronized String takePendingChat() { String chat = pendingChat; pendingChat = null; return chat; }
    private void capturePendingChat(Intent intent) {
        String chat = intent == null ? null : intent.getStringExtra(EXTRA_OPEN_CHAT);
        if (chat != null && PushPrivacy.CHAT.matcher(chat).matches() && PushPrivacy.wasPosted(this, chat)) pendingChat = chat;
    }

    /** The base under every native screen. */
    private FrameLayout base;
    /** The theme just chosen: the base takes its ground too, or the old
     * colour shows wherever a screen over it is see-through for a moment (a slide, the glass bar). Main. */
    public void groundChanged() {
        if (base != null) base.setBackground(new ColorDrawable(com.skammessenger.chats.SkamTheme.INSTANCE.current(this).getGround()));
    }

    /** ScreenCapturePlugin's part that did not need the page: hidden from the recents' pictures while it is chosen so. */
    private boolean recentsHidden;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        // The splash (AppTheme.NoActionBarLaunch) hands over to AppTheme.NoActionBar, as Capacitor's activity did.
        SplashScreen.installSplashScreen(this);
        // The crash trap first: a native crash ends the whole process (CrashTrap).
        CrashTrap.INSTANCE.install(getApplicationContext());
        super.onCreate(savedInstanceState);
        // The base under every native screen: the theme's ground, opaque (the screens over it look for it, as for the page).
        base = new FrameLayout(this);
        groundChanged();
        setContentView(base);
        // The modules, in Capacitor's old order; their launchers are registered here, before the activity starts.
        host = new ModuleHost(this);
        host.add(new CallRtcPlugin());
        host.add(new WalletPlugin());
        host.add(new CryptoPlugin());
        host.add(new NetPlugin());
        NativeTextPlugin text = host.add(new NativeTextPlugin());
        PushPrivacyPlugin push = host.add(new PushPrivacyPlugin());
        host.loadAll();
        // Native installation-token snapshot only; never chooses a slot/account or registers a route.
        NativePushTokenInbox.captureCurrent(getApplicationContext());
        module(WalletPlugin.class).usePrivatePage();
        text.useNativeEntryPage(nativeEntryPage);
        push.bindPageLifecycle();
        capturePendingChat(getIntent());
        // Screenshots and recording are allowed unless the user turned them off (ScreenCapturePolicy).
        if (!ScreenCapturePolicy.INSTANCE.allowed(this)) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        recentsHidden = ScreenCapturePolicy.INSTANCE.hideFromRecents(this);
        // Edge to edge: the screens draw under the status and navigation bars, which are see-through.
        // The bars' see-through colour is the theme's (AppTheme.NoActionBar; Play Console 2026-11-17, edge to edge).
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().getDecorView().setBackgroundColor(Color.BLACK);
        WindowInsetsControllerCompat insetsController = new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
        // Light icons from the first frame: SKAM's look is dark (UI audit S2-10).
        insetsController.setAppearanceLightStatusBars(false);
        insetsController.setAppearanceLightNavigationBars(false);
        // Last: the native session starts on the next turn of Main, every module in place.
        text.bindPageLifecycle();
    }

    @Override public void onStart() { super.onStart(); if (host != null) host.onStart(); }

    @Override
    public void onResume() {
        super.onResume();
        inForeground = true;
        ScreenCapturePolicy.INSTANCE.reapply(this, false, recentsHidden);
        if (host != null) host.onResume();
    }

    @Override
    public void onPause() {
        super.onPause();
        inForeground = false;
        ScreenCapturePolicy.INSTANCE.reapply(this, true, recentsHidden);
        if (host != null) host.onPause();
    }

    @Override public void onStop() { if (host != null) host.onStop(); super.onStop(); }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        capturePendingChat(intent);
        if (host != null) host.onNewIntent(intent);
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (host != null) host.onConfigurationChanged(config);
    }

    @Override
    public void onDestroy() {
        try {
            try { nativeEntryPage.close(); } catch (RuntimeException ignored) { }
            if (host != null) host.onDestroy();
        } finally { super.onDestroy(); }
    }
}
