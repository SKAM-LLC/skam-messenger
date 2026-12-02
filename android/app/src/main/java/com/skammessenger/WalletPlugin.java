package com.skammessenger;

import android.content.Intent;
import android.app.Activity;
import androidx.activity.result.ActivityResult;
import com.skammessenger.host.JSObject;
import org.json.JSONObject;
import com.skammessenger.wallet.WalletGiftProfile;
import java.util.concurrent.atomic.AtomicBoolean;
import android.os.Build;
import com.skammessenger.host.SkamModule;
import com.skammessenger.host.ModuleCall;
import com.skammessenger.wallet.WalletActivity;
import com.skammessenger.history.NativeAccountEntryWalletCall;

/** Native wallet navigation and explicitly approved public gift metadata only. */
public class WalletPlugin extends SkamModule {
    private final java.util.concurrent.atomic.AtomicReference<android.os.CancellationSignal> entryPrompt=new java.util.concurrent.atomic.AtomicReference<>();
    private final AtomicBoolean giftActive = new AtomicBoolean(false);
    private final AtomicBoolean potActive = new AtomicBoolean(false);
    // Wallet visits' launches and lease releases run here, off the UI thread.
    private final java.util.concurrent.ExecutorService sdkWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private NativeTextPlugin nativeText() { return module(NativeTextPlugin.class); }
    /** Mount stage 4 (private merged build): MainActivity protects Wallet, so a call reaches this plugin only as a typed
     * private call; a restored or ordinary call in an activity result is then not this page's. */
    private volatile boolean privateRoutes = false;
    public void usePrivatePage() { privateRoutes = true; }
    /** The page's answer for one Wallet call: the ordinary ModuleCall (as before), or a typed private call's port, forked
     * from its Work in the original body and answered once by the actor that finishes (the prompt, the SDK or pot worker,
     * the activity result). A typed refusal carries native words only (publicWords). */
    private interface Answer { void ok(JSObject data); void fail(String message,String code); void refuse(Exception e,String fallback,String code); }
    private final java.util.Set<NativeAccountEntryWalletCall> unanswered = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    /** Native screens' own calls still waiting for their answer (NativeWalletCall). */
    private final java.util.Set<NativeWalletCall> nativeUnanswered = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static boolean ownCall(ModuleCall call) { return call instanceof NativeAccountEntryWalletCall || call instanceof NativeWalletCall; }
    private Answer answer(ModuleCall call) {
        if (call instanceof NativeWalletCall) {
            final NativeWalletCall own = (NativeWalletCall) call;
            nativeUnanswered.add(own);
            return new Answer() {
                public void ok(JSObject data) { nativeUnanswered.remove(own); own.ok(data); }
                public void fail(String message,String code) { nativeUnanswered.remove(own); own.fail(message,code); }
                public void refuse(Exception e,String fallback,String code) {
                    if(e instanceof com.skammessenger.history.NativeAccountEntryWalletIngress.PublicWalletFailure){
                        com.skammessenger.history.NativeAccountEntryWalletIngress.PublicWalletFailure mine=(com.skammessenger.history.NativeAccountEntryWalletIngress.PublicWalletFailure)e;
                        fail(mine.getPublicMessage(),code!=null?code:mine.getCode());
                    } else fail(publicWords(e,fallback),code);
                }
            };
        }
        if (call instanceof NativeAccountEntryWalletCall) {
            final NativeAccountEntryWalletCall typed = (NativeAccountEntryWalletCall) call;
            typed.hold(); unanswered.add(typed);
            return new Answer() {
                public void ok(JSObject data) { unanswered.remove(typed); typed.ok(data); }
                public void fail(String message,String code) { unanswered.remove(typed); typed.fail(message,code); }
                public void refuse(Exception e,String fallback,String code) {
                    // The call's own account refusal (ownerKey) keeps its words and code.
                    if(e instanceof com.skammessenger.history.NativeAccountEntryWalletIngress.PublicWalletFailure){
                        com.skammessenger.history.NativeAccountEntryWalletIngress.PublicWalletFailure own=(com.skammessenger.history.NativeAccountEntryWalletIngress.PublicWalletFailure)e;
                        fail(own.getPublicMessage(),code!=null?code:own.getCode());
                    } else fail(publicWords(e,fallback),code);
                }
            };
        }
        return new Answer() {
            public void ok(JSObject data) { if (data == null) call.resolve(); else call.resolve(data); }
            public void fail(String message,String code) { if (code == null) call.reject(message); else call.reject(message,code); }
            public void refuse(Exception e,String fallback,String code) { fail(e.getMessage(),code); }
        };
    }
    /** An exception's own text reaches the private page only when it is one of the wallet's Russian sentences (no Latin
     * words beyond a few names, no quotes, braces or payload); anything else becomes the route's fixed sentence. */
    static String publicWords(Exception e,String fallback) {
        String m = e == null ? null : e.getMessage();
        if (m == null || m.isEmpty() || m.length() > 240) return fallback;
        String rest = m.replaceAll("\\b(SKAM|USDT|TRON|TRX|BTC|ETH|PIN|Android|Nile|v2)\\b", "");
        return rest.matches("[А-ЯЁа-яё0-9 ,.:;!?«»()—–-]*") && m.matches("(?s).*[А-ЯЁа-яё].*") ? m : fallback;
    }
    /** An activity result's call: with the private page only a typed call answers (a restored or ordinary one is dropped);
     * the typed call leaves the bridge's saved calls once answered. */
    private ModuleCall visitCall(ModuleCall call) { return privateRoutes && !ownCall(call) ? null : call; }
    private void released(ModuleCall call) {
        // No saved calls without the bridge: an answered call simply ends.
    }
    /** A native screen's own Wallet call (NativeWalletCall: the account captured natively, the
     * answer to native code), run on the plugin's thread as the page's calls are, through the same routes and checks. */
    public void nativeCall(final NativeWalletCall call) {
        execute(() -> {
            try {
                switch (call.getMethodName()) {
                    case "open": open(call); break;
                    case "openSecuritySettings": openSecuritySettings(call); break;
                    case "giftSettings": giftSettings(call); break;
                    case "sendGift": sendGift(call); break;
                    case "potAction": potAction(call); break;
                    default: call.fail(com.skammessenger.history.NativeAccountEntryWalletIngress.UNAVAILABLE,null);
                }
            } catch (Exception e) {
                nativeUnanswered.remove(call);
                call.fail(publicWords(e,com.skammessenger.history.NativeAccountEntryWalletIngress.UNAVAILABLE),null);
            }
        });
    }
    /** Capacitor's startActivityForResult with a named @ActivityCallback, through the host (one system window at a time; no
     * call is saved into the activity's state - a private call's options, an account's gifts or pot, never were). */
    private void startActivityForResult(ModuleCall call, Intent intent, String callback) {
        startForResult(intent, r -> { activityResult(callback, call, r); return kotlin.Unit.INSTANCE; });
    }
    private void activityResult(String callback, ModuleCall call, ActivityResult r) {
        switch (callback) {
            case "payoutResult": payoutResult(call, r); break;
            case "walletResult": walletResult(call, r); break;
            case "giftResult": giftResult(call, r); break;
            case "potResult": potResult(call, r); break;
            default: throw new IllegalArgumentException("No such result: " + callback);
        }
    }
    /** The vault opened after this
     * window's onStart does not count it visible, and refuses the wallet's foreground handoff. A person's tap in this window
     * started the call, so - as for the system pickers - the window is noted on Main before any visit is issued. */
    private void noteWindowVisible(){
        final Activity activity=getActivity();
        if(activity==null)return;
        final java.util.concurrent.CountDownLatch noted=new java.util.concurrent.CountDownLatch(1);
        activity.runOnUiThread(() -> { try { com.skammessenger.wallet.WalletOpenGate.noteWindowVisible(nativeText(),activity); } catch(Exception ignored) { } finally { noted.countDown(); } });
        try { noted.await(2,java.util.concurrent.TimeUnit.SECONDS); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    public void open(ModuleCall call) {
        noteWindowVisible();
        final Answer a=answer(call);
        if(!Store.INSTANCE.wallet(getContext())){a.fail("NOT_IN_THIS_BUILD","unavailable");return;}
        if(giftActive.get()||potActive.get()){a.fail("Сначала закройте текущую операцию кошелька",null);return;}
        if (Build.VERSION.SDK_INT < 30) { a.fail("Кошелёк требует Android 11 или новее",null); return; }
        final String externalOwner;
        try { externalOwner=owner(call); } catch(Exception e) { a.fail("Разблокируйте мессенджер",null); return; }
        // The open account's own wallet only; native says which account
        // is open, never the caller.
        final String open=com.skammessenger.wallet.WalletGiftsV2.openAccount(nativeText());
        if(!externalOwner.equals(open)){a.fail("Аккаунт сменился. Откройте кошелёк заново",null);return;}
        // Capture only the original native source here, on the plugin worker, before UI/authentication.
        // This does not issue a wallet lease or approve a spend.
        final com.skammessenger.wallet.WalletForegroundGrant.Captured walletSource;
        try { walletSource=captureWallet(call,externalOwner); }
        catch(Exception e){android.util.Log.w("SKAM","wallet account check failed: "+e.getClass().getSimpleName()+" "+e.getMessage());a.fail("Аккаунт сменился. Откройте кошелёк заново",null);return;}
        // The wallet opens with the account's SKAM PIN, or its own SKAM fingerprint when that is
        // on - never the phone's screen lock - and never without a PIN. Once opened it stays open until SKAM restarts or the
        // wallet's lock button. The PIN arrives from the native code pad; it is checked here, off Main.
        final javax.crypto.Cipher walletFinger;
        final String typed=call.getString("code");
        call.getData().remove("code");
        // Secrets review 2026-10-20 (point 50): the code typed on the native pad waits natively under this handle.
        final String referenced=call.getString("codeHandle");
        call.getData().remove("codeHandle");
        // Review 2026-10-20 (1): a reference that arrived in the plain field is one too - never checked as typed text.
        final String codeHandle=referenced!=null?referenced:(typed!=null&&typed.startsWith("#h:")?typed:null);
        final char[] padCode=codeHandle==null?null:com.skammessenger.history.NativeTypedCode.take(codeHandle);
        final String plainCode=codeHandle==null?typed:null;
        if(codeHandle!=null&&padCode==null){a.fail("Введите ПИН-код SKAM","CODE_REQUIRED");return;}
        if(!com.skammessenger.wallet.WalletOpenGate.pinEnabled(nativeText(),externalOwner)){
            if(padCode!=null)java.util.Arrays.fill(padCode,'\0');
            a.fail("Без ПИН-кода SKAM кошелёк не открывается. Включите его в настройках безопасности.","PIN_REQUIRED");return;
        }
        if(com.skammessenger.wallet.WalletOpenGate.isUnlocked(externalOwner)){if(padCode!=null)java.util.Arrays.fill(padCode,'\0');walletFinger=null;}
        else if(plainCode!=null||padCode!=null){
            final String verdict=com.skammessenger.wallet.WalletOpenGate.verifyCode(nativeText(),externalOwner,padCode!=null?padCode:plainCode.toCharArray());
            if(verdict.equals("wrong")){a.fail("Неверный ПИН-код","WRONG_CODE");return;}
            if(verdict.equals("backoff")){a.fail("Слишком много попыток. Подождите и попробуйте снова.","BACKOFF");return;}
            if(verdict.equals("no-pin")){a.fail("Без ПИН-кода SKAM кошелёк не открывается. Включите его в настройках безопасности.","PIN_REQUIRED");return;}
            if(!verdict.equals("ok")){a.fail("Аккаунт сменился. Откройте кошелёк заново",null);return;}
            walletFinger=null;
        } else if(call.getBoolean("finger",false)){
            walletFinger=com.skammessenger.wallet.WalletOpenGate.beginBiometric(nativeText(),externalOwner);
            if(walletFinger==null){a.fail("Введите ПИН-код SKAM","CODE_REQUIRED");return;}
        } else {
            // The code pad shows the fingerprint over it (as the lock screen) - it asks for the fingerprint
            // itself (finger:true) when this account's SKAM fingerprint is on.
            final boolean fingerOn=com.skammessenger.wallet.WalletOpenGate.beginBiometric(nativeText(),externalOwner)!=null;
            a.fail("Введите ПИН-код SKAM",fingerOn?"CODE_OR_FINGER":"CODE_REQUIRED");return;
        }
        final Activity activity=getActivity();
        if(activity==null||activity.isFinishing()||activity.isDestroyed()){a.fail("Открытие отменено","CANCELLED");return;}
        final android.os.CancellationSignal promptAttempt=new android.os.CancellationSignal();
        if(!entryPrompt.compareAndSet(null,promptAttempt)){a.fail("Кошелёк уже открывается",null);return;}
        try {activity.runOnUiThread(() -> {
            if(entryPrompt.get()!=promptAttempt)return;
            if(activity!=getActivity()||activity.isFinishing()||activity.isDestroyed()||promptAttempt.isCanceled()){
                if(finishEntryPrompt(promptAttempt))a.fail("Открытие отменено","CANCELLED");return;
            }
            try {walletSource.requireCurrentIdentity();if(!externalOwner.equals(owner(call)))throw new IllegalStateException("Account changed");}
            catch(Exception stale){if(finishEntryPrompt(promptAttempt))a.fail("Аккаунт сменился. Откройте кошелёк заново",null);return;}
            final Runnable proceed=() -> {
                if(activity!=getActivity()||activity.isFinishing()||activity.isDestroyed()||promptAttempt.isCanceled()){a.fail("Открытие отменено","CANCELLED");return;}
                try {
                    if(!externalOwner.equals(owner(call)))throw new IllegalStateException();
                    openV2Wallet(call,a,externalOwner,walletSource);
                }catch(Exception ignored){a.fail("Не удалось открыть кошелёк",null);}
            };
            // QA builds open the wallet without the fingerprint prompt (the code above is still checked).
            if(walletFinger==null||QaAccessMode.enabled(getContext())){if(finishEntryPrompt(promptAttempt))proceed.run();return;}
            // This account's own SKAM fingerprint (its record's key), never the phone's PIN: «Ввести ПИН-код» asks the SKAM PIN.
            try {
                new android.hardware.biometrics.BiometricPrompt.Builder(activity)
                    .setTitle(activity.getString(R.string.wallet_open_title))
                    .setSubtitle("Отпечаток SKAM этого аккаунта")
                    .setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    .setNegativeButton("Ввести ПИН-код",activity.getMainExecutor(),(dialog,which) -> {
                        if(finishEntryPrompt(promptAttempt))a.fail("Введите ПИН-код SKAM","CODE_REQUIRED");
                    })
                    .build().authenticate(new android.hardware.biometrics.BiometricPrompt.CryptoObject(walletFinger),promptAttempt,activity.getMainExecutor(),
                        new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(android.hardware.biometrics.BiometricPrompt.AuthenticationResult result) {
                            final javax.crypto.Cipher authorized=result.getCryptoObject()==null?null:result.getCryptoObject().getCipher();
                            new Thread(() -> {
                                final boolean opened=authorized!=null&&com.skammessenger.wallet.WalletOpenGate.finishBiometric(nativeText(),externalOwner,authorized);
                                activity.runOnUiThread(() -> {
                                    if(!finishEntryPrompt(promptAttempt))return;
                                    if(opened)proceed.run(); else a.fail("Введите ПИН-код SKAM","CODE_REQUIRED");
                                });
                            },"skam-wallet-finger").start();
                        }
                        @Override public void onAuthenticationError(int code,CharSequence message) {
                            if(!finishEntryPrompt(promptAttempt))return;
                            if(code==android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED||code==android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_CANCELED)a.fail("Открытие отменено","CANCELLED");
                            else a.fail("Введите ПИН-код SKAM","CODE_REQUIRED");
                        }
                    });
            } catch (Exception failed) {if(finishEntryPrompt(promptAttempt))a.fail("Введите ПИН-код SKAM","CODE_REQUIRED");}
        });}catch(Exception closed){if(finishEntryPrompt(promptAttempt))a.fail("Открытие отменено","CANCELLED");}
    }
    /** Exact queued/system attempt only; no grant or SDK wait. */
    private boolean finishEntryPrompt(android.os.CancellationSignal promptAttempt){return entryPrompt.compareAndSet(promptAttempt,null);}
    /** Opens Android's screen-lock settings (the wallet needs a screen lock, UI audit S9-01). */
    public void openSecuritySettings(ModuleCall call) {
        final Answer a=answer(call);
        try { getActivity().startActivity(new Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)); a.ok(null); }
        catch (Exception e) { a.fail("Откройте «Настройки → Безопасность» на телефоне",null); }
    }
    /** Entry host's cancel request (off Main, after its reservation): a wallet entry prompt in progress is cancelled (its
     * own callback answers it). A visit already open keeps its call until its activity returns. */
    public void cancelForNativeEntry() {
        final android.os.CancellationSignal signal=entryPrompt.get();
        if(signal!=null)signal.cancel();
    }
    @Override protected void handleOnDestroy() {
        final android.os.CancellationSignal prompt=entryPrompt.getAndSet(null);
        if(prompt!=null)prompt.cancel(); // Retire BEFORE a synchronous/late callback.
        sdkWorker.shutdown();
        // The page closed before this plugin: typed calls still waiting (a prompt, a visit, a worker) close unanswered.
        for(NativeAccountEntryWalletCall typed:unanswered.toArray(new NativeAccountEntryWalletCall[0])){unanswered.remove(typed);try{typed.abandon();}catch(Exception ignored){}}
        for(NativeWalletCall own:nativeUnanswered.toArray(new NativeWalletCall[0])){nativeUnanswered.remove(own);own.abandon();}
        super.handleOnDestroy();
    }

    private CryptoPlugin crypto() { return module(CryptoPlugin.class); }
    private String owner() { String key=crypto().myPubkeyOrNull();if(key==null)throw new IllegalStateException("Разблокируйте мессенджер");return key; }
    /** The account a call is for: a typed call's own (captured when it was admitted and still the open one), else the
     * unlocked one as before. */
    private String owner(ModuleCall call) {
        if (call instanceof NativeWalletCall) return ((NativeWalletCall)call).ownerKey();
        return call instanceof NativeAccountEntryWalletCall ? ((NativeAccountEntryWalletCall)call).ownerKey() : owner();
    }
    public void giftSettings(ModuleCall call) { giftActivity(call,answer(call),"profile"); }
    public void sendGift(ModuleCall call) { giftActivity(call,answer(call),"send"); }
    private void giftActivity(ModuleCall call,Answer a,String action) {
        if(!Store.INSTANCE.wallet(getContext())){a.fail("NOT_IN_THIS_BUILD","unavailable");return;}
        if(Build.VERSION.SDK_INT<30){a.fail("Кошелёк требует Android 11 или новее",null);return;}
        noteWindowVisible();
        if(potActive.get()||!giftActive.compareAndSet(false,true)){a.fail("Подарок уже открыт",null);return;}
        try {
            final String me=owner(call);
            // The open account's own wallet only: native says which account is open, never the caller.
            if(!me.equals(com.skammessenger.wallet.WalletGiftsV2.openAccount(nativeText())))throw new IllegalArgumentException("Аккаунт сменился. Откройте подарок заново");
            Intent intent=new Intent(getContext(),WalletActivity.class).putExtra("giftAction",action).putExtra("giftOwner",me)
                .putExtra("skin","tone").putExtra("theme","dark").putExtra("giftV2",true);
            if(action.equals("profile")&&call.getString("payload")!=null){
                String payload=call.getString("payload"),sig=call.getString("sig");
                if(sig==null||!crypto().verifyGiftProfileForPlugins(payload,sig,me))throw new IllegalArgumentException("Не удалось проверить текущие настройки подарков");
                WalletGiftProfile.validate(payload,me);intent.putExtra("giftCurrentProfile",payload);
            }
            if(action.equals("send")){
                String peer=call.getString("peer"),payload=call.getString("payload"),sig=call.getString("sig");
                if(peer==null||peer.equals(me)||payload==null||sig==null||!crypto().verifyGiftProfileForPlugins(payload,sig,peer))throw new IllegalArgumentException("Подпись адресов получателя не совпадает");
                JSONObject profile=WalletGiftProfile.validate(payload,peer);
                if(profile.getJSONObject("assets").length()==0)throw new IllegalArgumentException("Другой получатель");
                // A gift: no server ticket. Its record goes into the account's vault and its signed
                // transfer into the slot's own outbox, both through the visit of the exact slot (launchV2Gift).
                intent.putExtra("giftProfile",payload).putExtra("giftPeer",peer).putExtra("giftDeadline",android.os.SystemClock.elapsedRealtime()+600_000L);
                // Point 43 (2026-10-18): the recipient by the open account's own name for them, never a name from the page.
                intent.putExtra("giftPeerName",com.skammessenger.wallet.WalletGiftsV2.reviewName(nativeText(),me,peer));
                launchV2Gift(call,a,intent,me,peer);return;
            }
            // The account's receiving addresses are its own wallet's (its slot's public addresses).
            launchV2Profile(call,a,intent,me);
        } catch(Exception e){
            giftActive.set(false);com.skammessenger.wallet.WalletGiftsV2.disarm();
            String code=e.getMessage()!=null&&e.getMessage().matches("GIFT_[A-Z_]+")?e.getMessage():"GIFT_OPEN_FAILED";
            if(code.equals("GIFT_OPEN_FAILED"))a.refuse(e,"Не удалось открыть подарок. Повторите",code);
            else a.fail(code.equals("GIFT_WINDOW_EXPIRED")?"Запрос подарка истёк. Откройте его заново":"Не удалось проверить запрос подарка. Откройте его заново",code);
        }
    }
    /** A v2 wallet visit's lease (handoff 2026-10-08), one per kind of visit, released when its activity returns; the wallet
     * releases it too. */
    private final Object visitMonitor=new Object(); // Metadata only; no SDK/native waits under this monitor.
    private volatile com.skammessenger.wallet.WalletForegroundGrant walletVisit, giftVisit;
    /** The visits' tokens for the slot's own outboxes (WalletOutboxesV2), ended with their visits. */
    private volatile String walletOutboxes, giftOutboxes;
    /** «Пространства» payroll: the owner and space of the payout the open wallet visit pays. */
    private volatile String payoutOwner, payoutSpace, payoutToken, launchPayoutOwner;
    private void releaseVisit(boolean gift){
        final com.skammessenger.wallet.WalletForegroundGrant grant;
        final String outbox;
        synchronized(visitMonitor){
            if(gift){grant=giftVisit;giftVisit=null;outbox=giftOutboxes;giftOutboxes=null;}
            else{grant=walletVisit;walletVisit=null;outbox=walletOutboxes;walletOutboxes=null;}
        }
        com.skammessenger.wallet.WalletOutboxesV2.disarm(outbox);
        if(grant==null)return;
        // Checklist point 46: a visit that returns after this plugin was destroyed (its worker shut down)
        // still releases its lease, on a thread of its own, instead of throwing RejectedExecutionException into the caller.
        try { sdkWorker.execute(grant::release); }
        catch(java.util.concurrent.RejectedExecutionException late) { new Thread(grant::release,"SKAM wallet visit release").start(); }
    }
    /** While SKAM's own window is still in front and the wallet process starts, the lease is kept alive from here: a cold
     * start can outlast the store's three-second watchdog. Once this window stops, only the wallet's own pulses count. */
    private void warm(final com.skammessenger.wallet.WalletForegroundGrant grant){
        final android.os.Handler main=new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable[] tick=new Runnable[1];
        tick[0]=() -> {
            if(grant!=walletVisit&&grant!=giftVisit)return;
            Activity activity=getActivity();
            if(activity==null||!((androidx.lifecycle.LifecycleOwner)activity).getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))return;
            try { sdkWorker.execute(() -> { if(grant.pulse())main.postDelayed(tick[0],1000); }); } catch(Exception ignored) {}
        };
        main.post(tick[0]);
    }
    /** A v2 account's receiving addresses: SKAM's own wallet opened directly under a lease of the exact open slot (its public
     * addresses come from the slot's custody; nothing global is read). */
    /** Metadata for one launch only. Rollback never selects the current visit or another operation's token. */
    private static final class V2Launch {
        com.skammessenger.wallet.WalletForegroundGrant grant;
        String outbox,gift,pot;
        final java.util.concurrent.atomic.AtomicBoolean failed=new java.util.concurrent.atomic.AtomicBoolean();
    }
    private void failV2Launch(V2Launch launch,Answer a,String route,String message){
        if(!launch.failed.compareAndSet(false,true))return;
        android.util.Log.w("SKAM","wallet launch refused ("+route+"): "+message);
        final boolean gift="gift".equals(route);
        final com.skammessenger.wallet.WalletForegroundGrant grant=launch.grant;
        final String[] endedPayout=new String[2];
        synchronized(visitMonitor){
            final com.skammessenger.wallet.WalletForegroundGrant current=gift?giftVisit:walletVisit;
            final boolean ownsFields=current==grant||current==null;
            if(grant!=null&&current==grant){if(gift)giftVisit=null;else walletVisit=null;}
            if(launch.outbox!=null){
                if(gift&&launch.outbox.equals(giftOutboxes))giftOutboxes=null;
                if(!gift&&launch.outbox.equals(walletOutboxes))walletOutboxes=null;
            }
            if(ownsFields){
                if(gift)giftActive.set(false);
                if("pot".equals(route))potActive.set(false);
                // A payout whose wallet never opened ends here: its lines never kept are payable again (review 2026-10-20).
                if(!gift&&!"pot".equals(route)&&payoutToken!=null&&launchPayoutOwner!=null){
                    endedPayout[0]=launchPayoutOwner;endedPayout[1]=payoutToken;
                    payoutOwner=null;payoutSpace=null;payoutToken=null;launchPayoutOwner=null;
                }
            }
        }
        if(endedPayout[1]!=null)new Thread(() -> {try{nativeText().payoutEnded(endedPayout[0],endedPayout[1],new java.util.HashMap<>());}catch(Exception ignored){}},"skam-payout-end").start();
        final Runnable cleanup=() -> {
            try {
                // Independent exact-token cleanup: one refusal must not skip the next release.
                try {com.skammessenger.wallet.WalletGiftsV2.disarm(launch.gift);}
                finally {try {com.skammessenger.wallet.WalletPotsV2.disarm(launch.pot);}
                    finally {try {com.skammessenger.wallet.WalletOutboxesV2.disarm(launch.outbox);}
                        finally {if(grant!=null)grant.release();}}}
            }catch(Exception error){android.util.Log.w("SKAM","wallet launch rollback failed: "+error.getClass().getSimpleName());}
            finally {a.fail(message,null);}
        };
        try {sdkWorker.execute(cleanup);}
        catch(java.util.concurrent.RejectedExecutionException late){new Thread(cleanup,"skam-wallet-launch-rollback").start();}
    }
    private void queueV2Launch(V2Launch launch,Answer a,String route,Runnable work){
        try {sdkWorker.execute(work);}
        catch(java.util.concurrent.RejectedExecutionException late){failV2Launch(launch,a,route,"Открытие отменено");}
    }
    private com.skammessenger.wallet.WalletForegroundGrant.Captured captureWallet(ModuleCall call,String owner){
        if(!owner.equals(owner(call)))throw new IllegalStateException("Account changed");
        final com.skammessenger.wallet.WalletForegroundGrant.Captured source=
            com.skammessenger.wallet.WalletForegroundGrant.capture(nativeText(),owner);
        if(!owner.equals(owner(call)))throw new IllegalStateException("Account changed");
        return source;
    }
    private void launchV2Profile(ModuleCall call,Answer a,Intent intent,String me){
        final V2Launch launch=new V2Launch();
        final com.skammessenger.wallet.WalletForegroundGrant.Captured source;
        try {source=captureWallet(call,me);}catch(Exception e){failV2Launch(launch,a,"gift",com.skammessenger.wallet.WalletForegroundGrant.refusal(e));return;}
        queueV2Launch(launch,a,"gift",() -> {
            try {
                if(!me.equals(owner(call)))throw new IllegalStateException("Account changed");
                final com.skammessenger.wallet.WalletForegroundGrant grant=source.issue();launch.grant=grant;
                intent.putExtra("walletLease",grant.getToken()).putExtra("walletSealed",grant.getSealed()).putExtra("walletCodeKind","pattern".equals(call.getString("codeKind"))?"pattern":"pin");
                if(grant.getAccounts()!=null)intent.putExtra("walletAccounts",grant.getAccounts());
                synchronized(visitMonitor){giftVisit=grant;}
                getActivity().runOnUiThread(() -> {
                    try {grant.requireCurrentIdentity();if(!me.equals(owner(call)))throw new IllegalStateException("Account changed");startActivityForResult(call,intent,"giftResult");warm(grant);}
                    catch(Exception e){failV2Launch(launch,a,"gift","Не удалось открыть кошелёк");}
                });
            }catch(Exception e){failV2Launch(launch,a,"gift",com.skammessenger.wallet.WalletForegroundGrant.refusal(e));}
        });
    }
    /** A v2 gift: SKAM's own wallet under a visit of the exact slot, its record keeper armed for that visit (WalletGiftsV2)
     * and its signed transfer kept in the slot's own outbox (WalletOutboxesV2) before it is sent. */
    private void launchV2Gift(ModuleCall call,Answer a,Intent intent,String me,String peer){
        final V2Launch launch=new V2Launch();
        final com.skammessenger.wallet.WalletForegroundGrant.Captured source;
        try {source=captureWallet(call,me);}catch(Exception e){failV2Launch(launch,a,"gift",com.skammessenger.wallet.WalletForegroundGrant.refusal(e));return;}
        queueV2Launch(launch,a,"gift",() -> {
            try {
                if(!me.equals(owner(call)))throw new IllegalStateException("Account changed");
                final com.skammessenger.wallet.WalletForegroundGrant grant=source.issue();launch.grant=grant;
                launch.gift=com.skammessenger.wallet.WalletGiftsV2.arm(nativeText(),me,peer,grant);
                intent.putExtra("walletLease",grant.getToken()).putExtra("walletSealed",grant.getSealed()).putExtra("walletCodeKind","pattern".equals(call.getString("codeKind"))?"pattern":"pin").putExtra("giftV2Token",launch.gift);
                launch.outbox=com.skammessenger.wallet.WalletOutboxesV2.arm(nativeText(),getContext(),me,grant);
                intent.putExtra("walletOutboxToken",launch.outbox).putExtra("walletOwner",me);
                if(grant.getAccounts()!=null)intent.putExtra("walletAccounts",grant.getAccounts());
                synchronized(visitMonitor){giftOutboxes=launch.outbox;giftVisit=grant;}
                getActivity().runOnUiThread(() -> {
                    try {grant.requireCurrentIdentity();if(!me.equals(owner(call)))throw new IllegalStateException("Account changed");startActivityForResult(call,intent,"giftResult");warm(grant);}
                    catch(Exception e){failV2Launch(launch,a,"gift","Не удалось открыть кошелёк");}
                });
            }catch(Exception e){failV2Launch(launch,a,"gift",com.skammessenger.wallet.WalletForegroundGrant.refusal(e));}
        });
    }
    /** The account's own wallet, opened directly under a lease of its exact slot. */
    private void openV2Wallet(ModuleCall call,Answer a,String owner,com.skammessenger.wallet.WalletForegroundGrant.Captured source){
        final V2Launch launch=new V2Launch();
        queueV2Launch(launch,a,"wallet",() -> {
            try {
                if(!owner.equals(owner(call)))throw new IllegalStateException("Account changed");
                // An account without a wallet (a v2 account has no v1 wallet to link) creates its own
                // here; the gate above already asked its SKAM PIN or fingerprint, and a PIN-less account never gets this far.
                final boolean create=!source.hasWallet();
                // An account that keeps its 12 words never gets a random wallet - its
                // creation visit makes the wallet from them ({fromPhrase}: the account's code or screen lock opened them just now).
                final boolean twelve=create&&source.phraseKept();
                if(twelve&&!call.getBoolean("fromPhrase",false))
                    throw new com.skammessenger.history.VaultException(com.skammessenger.history.VaultError.CONFLICT);
                final com.skammessenger.wallet.WalletForegroundGrant grant=create?source.issueCreation():source.issue();launch.grant=grant;
                final Intent intent=new Intent(getContext(),WalletActivity.class).putExtra("skin","tone").putExtra("theme","dark")
                    .putExtra("walletLease",grant.getToken()).putExtra("walletSealed",grant.getSealed()).putExtra("walletCodeKind","pattern".equals(call.getString("codeKind"))?"pattern":"pin");
                // Whether the phrase is written down (the account's own setting, from the page) and the
                // wallets' page after the two arrows and the SKAM PIN.
                intent.putExtra("walletPhraseSaved",call.getBoolean("phraseSaved",false)).putExtra("walletCatalogue",call.getBoolean("catalogue",false));
                if(create){intent.putExtra("walletCreate",true).putExtra("walletOwner",owner);if(twelve)intent.putExtra("walletFromPhrase",true);}
                else {
                    if(grant.getAccounts()!=null)intent.putExtra("walletAccounts",grant.getAccounts());
                    launch.outbox=com.skammessenger.wallet.WalletOutboxesV2.arm(nativeText(),getContext(),owner,grant);
                    intent.putExtra("walletOutboxToken",launch.outbox).putExtra("walletOwner",owner);
                }
                // A payout SKAM planned (preparePayout wrote its lines in the journal): the visit pays it under one PIN and its
                // result goes to the journal (payoutResult), never through the page.
                final JSObject payout=create?null:call.getObject("payout");
                final String space=payout==null?null:payout.getString("space");
                if(payout!=null){
                    // The page carries only the token of a payout SKAM planned natively; its lines come from there.
                    final String token=payout.getString("token");
                    if(space==null||!space.matches("[A-Za-z0-9_-]{22}")||token==null)throw new IllegalArgumentException("payout");
                    final String lines=nativeText().takePayoutLines(owner,space,token);
                    if(lines==null)throw new IllegalStateException("Выплата устарела. Подготовьте её заново");
                    intent.putExtra("payoutLines",lines).putExtra("payoutSpace",space).putExtra("payoutToken",token);
                    synchronized(visitMonitor){payoutToken=token;launchPayoutOwner=owner;}
                }
                synchronized(visitMonitor){walletOutboxes=launch.outbox;walletVisit=grant;payoutOwner=payout==null?null:owner;payoutSpace=space;}
                getActivity().runOnUiThread(() -> {
                    try {grant.requireCurrentIdentity();if(!owner.equals(owner(call)))throw new IllegalStateException("Account changed");startActivityForResult(call,intent,payout!=null?"payoutResult":"walletResult");warm(grant);}
                    catch(Exception e){failV2Launch(launch,a,"wallet","Не удалось открыть кошелёк");}
                });
            }catch(Exception e){
                // The cause, without any secret: the exception's class and the vault's code.
                android.util.Log.w("SKAM","wallet open failed: "+e.getClass().getSimpleName()+" "+e.getMessage());
                failV2Launch(launch,a,"wallet",com.skammessenger.wallet.WalletForegroundGrant.refusal(e));
            }
        });
    }
    /** A payout visit ended: each line's outcome goes to the space's journal natively (NativeTextPlugin.payoutEnded) - a
     * line the wallet kept and sent "sent", one kept without the network's word "unknown" (it may have gone: never paid
     * again, checked on the chain), one never kept "failed" (nothing could have been sent). */
    private void payoutResult(ModuleCall call,ActivityResult result){
        releaseVisit(false);
        call=visitCall(call);
        final String owner,token;
        synchronized(visitMonitor){owner=payoutOwner;token=payoutToken;payoutOwner=null;payoutSpace=null;payoutToken=null;launchPayoutOwner=null;}
        final java.util.HashMap<String,String> sent=new java.util.HashMap<>();
        final Intent data=result.getData();
        if(result.getResultCode()==Activity.RESULT_OK&&data!=null&&data.hasExtra("payoutResults")){
            try{final org.json.JSONArray a=new org.json.JSONArray(data.getStringExtra("payoutResults"));
                for(int i=0;i<a.length();i++){final org.json.JSONObject o=a.getJSONObject(i);if("sent".equals(o.optString("state"))&&o.has("tx"))sent.put(o.getString("id"),o.getString("tx"));}}
            catch(Exception ignored){}
        }
        // The journal is native vault work, never on Main (money review H1): a worker of its own, then the answer.
        final ModuleCall answerTo=call;
        new Thread(() -> {
            boolean settled=false;
            if(owner!=null&&token!=null)try{nativeText().payoutEnded(owner,token,sent);settled=true;}
                catch(Exception e){android.util.Log.w("SKAM","payout end failed: "+e.getClass().getSimpleName());}
            if(answerTo!=null){answer(answerTo).ok(new JSObject().put("payout",true).put("settled",settled).put("sent",sent.size()));released(answerTo);}
        },"skam-payout-end").start();
    }
    private void walletResult(ModuleCall call,ActivityResult result){
        releaseVisit(false);
        call=visitCall(call);
        // The padlock locked the wallet: the page goes back to the chats.
        final boolean locked=result.getResultCode()==Activity.RESULT_OK&&result.getData()!=null&&
            result.getData().getBooleanExtra(com.skammessenger.wallet.WalletOpenGate.WALLET_LOCKED,false);
        if(locked)com.skammessenger.wallet.WalletOpenGate.lock();
        // A new wallet was created: the page opens it at once.
        final boolean created=!locked&&result.getResultCode()==Activity.RESULT_OK&&result.getData()!=null&&
            result.getData().getBooleanExtra("walletCreated",false);
        // The phrase was written down (the page keeps it in the account); the two arrows: the gate locks,
        // the page asks the SKAM PIN and reopens on the wallets' page.
        final boolean phraseSaved=result.getResultCode()==Activity.RESULT_OK&&result.getData()!=null&&
            result.getData().getBooleanExtra("walletPhraseSaved",false);
        final boolean switching=!locked&&result.getResultCode()==Activity.RESULT_OK&&result.getData()!=null&&
            result.getData().getBooleanExtra("walletSwitch",false);
        if(switching)com.skammessenger.wallet.WalletOpenGate.lock();
        if(call!=null){
            JSObject reply=new JSObject().put("sharedPots",false).put("locked",locked).put("created",created).put("phraseSaved",phraseSaved).put("switch",switching);
            // Gifts on by default - the new wallet's USDT TRC-20 card, signed; SKAM publishes it only if the
            // account's own card takes no gift yet.
            String tron=created?result.getData().getStringExtra("walletTron"):null;
            if(tron!=null)try{String me=owner(call),payload=WalletGiftProfile.autoProfile(me,tron);
                reply.put("autoGift",new JSObject().put("payload",payload).put("sig",crypto().signGiftProfileForPlugins(payload)));}catch(Exception ignored){}
            answer(call).ok(reply);released(call);}
    }
    private void giftResult(ModuleCall call,ActivityResult result){
        releaseVisit(true);
        giftActive.set(false);com.skammessenger.wallet.WalletGiftsV2.disarm();
        final ModuleCall original=visitCall(call);
        if(original==null)return;
        final Answer a=answer(original);
        try{
            if(result.getResultCode()!=Activity.RESULT_OK||result.getData()==null){a.ok(new JSObject().put("cancelled",true));return;}
            String payload=result.getData().getStringExtra("giftProfile");
            if(payload!=null){WalletGiftProfile.validate(payload,owner(original));a.ok(new JSObject().put("payload",payload).put("sig",crypto().signGiftProfileForPlugins(payload)));}
            else a.ok(new JSObject().put("completed",true));
        }catch(Exception e){a.refuse(e,"Не удалось завершить подарок. Повторите",null);}
        finally{released(original);}
    }
    private org.json.JSONArray potEvents(ModuleCall call) throws Exception {
        org.json.JSONArray events=call.getArray("events");
        if(events==null||events.length()>256)throw new IllegalArgumentException("Invalid pot event bundle");
        org.json.JSONArray payloads=new org.json.JSONArray();int size=0;
        for(int i=0;i<events.length();i++){
            JSONObject e=events.getJSONObject(i);String payload=e.getString("payload");size+=payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if(size>180000||!crypto().verifyPotEventForPlugins(payload,e.getString("sig")))throw new IllegalArgumentException("Pot event signature mismatch");
            payloads.put(payload);
        }
        return payloads;
    }
    public void potAction(ModuleCall call){
        final Answer a=answer(call);
        if(!Store.INSTANCE.wallet(getContext())){a.fail("NOT_IN_THIS_BUILD","unavailable");return;}
        if(Build.VERSION.SDK_INT<30){a.fail("Касса требует Android 11 или новее",null);return;}
        if(giftActive.get()||(entryPrompt.get()!=null)||!potActive.compareAndSet(false,true)){a.fail("Дождитесь текущей операции кошелька",null);return;}
        noteWindowVisible();
        try{
            String me=owner(call),action=call.getString("action");
            if(action==null||!java.util.Arrays.asList("create","join","activate","propose","sign","decline","reject","inspect","export","broadcast","deposit","terms").contains(action))throw new IllegalArgumentException("Invalid pot action");
            org.json.JSONArray events=action.equals("create")?new org.json.JSONArray():potEvents(call);
            String config=call.getString("config","{}");if(config.length()>10000)throw new IllegalArgumentException("Pot configuration too large");
            // The open account's pots only: pots of v2 groups (config v:2). Native says which account is open, never the caller.
            if(!me.equals(com.skammessenger.wallet.WalletGiftsV2.openAccount(nativeText())))throw new IllegalArgumentException("Аккаунт сменился. Откройте кассу заново");
            if(potVersion(action,config,events)!=2)throw new IllegalArgumentException("Эта касса относится к другому режиму аккаунта");
            Intent intent=new Intent(getContext(),com.skammessenger.wallet.PotActivity.class)
                .putExtra("potOwner",me).putExtra("potAction",action).putExtra("potEvents",events.toString()).putExtra("potConfig",config)
                .putExtra("potEnvelopes",action.equals("create")?"[]":call.getArray("events").toString())
                .putExtra("potTxID",call.getString("txID",""))
                .putExtra("skin","tone")
                .putExtra("theme","dark").putExtra("lang",call.getString("lang","ru"));
            org.json.JSONArray candidates=call.getArray("recipients"),recipients=new org.json.JSONArray();
            if(candidates!=null){
                if(candidates.length()>5)throw new IllegalArgumentException("Too many recipients");
                for(int i=0;i<candidates.length();i++){
                    JSONObject candidate=candidates.getJSONObject(i);String peer=candidate.getString("peer"),payload=candidate.getString("payload"),sig=candidate.getString("sig");
                    if(!crypto().verifyGiftProfileForPlugins(payload,sig,peer))throw new IllegalArgumentException("Recipient address signature mismatch");
                    JSONObject profile=WalletGiftProfile.validate(payload,peer);String address=profile.getJSONObject("assets").optString("USDT_TRON","");
                    // Point 43 (2026-10-18): a v2 review names the recipient as the open account's own contact book does; the
                    // address above is proven by the peer's signature, a name from the page would not be.
                    String label=com.skammessenger.wallet.WalletGiftsV2.reviewName(nativeText(),me,peer);
                    if(!address.isEmpty())recipients.put(new JSONObject().put("peer",peer).put("address",address).put("label",label));
                }
            }
            intent.putExtra("potRecipients",recipients.toString());
            // SKAM's own wallet of the exact open slot under a visit's lease, its journal the slot's own (WalletPotsV2). Terms
            // and the export of public data need neither.
            intent.putExtra("potV2",true);
            if(!java.util.Arrays.asList("terms","export").contains(action)){launchV2Pot(call,a,intent,me,action);return;}
            startActivityForResult(call,intent,"potResult");
        }catch(Exception e){potActive.set(false);a.refuse(e,"Касса недоступна. Повторите позже",null);}
    }
    /** A v2 account's pot action in SKAM's own wallet, under a visit of its exact slot; the journal rows the action keeps
     * reach that slot's journal through WalletPotsV2 for its one-time token. Inspection without a wallet in the account's
     * custody still opens (it only reads the chain; a deposit then needs the wallet). */
    private void launchV2Pot(ModuleCall call,Answer a,Intent intent,String me,String action){
        final V2Launch launch=new V2Launch();
        final com.skammessenger.wallet.WalletForegroundGrant.Captured source;
        try {source=captureWallet(call,me);}catch(Exception e){failV2Launch(launch,a,"pot",com.skammessenger.wallet.WalletForegroundGrant.refusal(e));return;}
        queueV2Launch(launch,a,"pot",() -> {
            try {
                com.skammessenger.wallet.WalletForegroundGrant grant=null;
                try {if(!me.equals(owner(call)))throw new IllegalStateException("Account changed");grant=source.issue();launch.grant=grant;}
                catch(Exception e){if(!action.equals("inspect"))throw e;}
                if(grant!=null){
                    launch.pot=com.skammessenger.wallet.WalletPotsV2.arm(nativeText(),getContext(),me,grant);
                    intent.putExtra("walletLease",grant.getToken()).putExtra("walletSealed",grant.getSealed()).putExtra("walletCodeKind","pattern".equals(call.getString("codeKind"))?"pattern":"pin").putExtra("potToken",launch.pot);
                    if(grant.getAccounts()!=null)intent.putExtra("walletAccounts",grant.getAccounts());
                    synchronized(visitMonitor){walletVisit=grant;}
                }
                final com.skammessenger.wallet.WalletForegroundGrant visit=grant;
                getActivity().runOnUiThread(() -> {
                    try {source.requireCurrentIdentity();if(!me.equals(owner(call)))throw new IllegalStateException("Account changed");startActivityForResult(call,intent,"potResult");if(visit!=null)warm(visit);}
                    catch(Exception e){failV2Launch(launch,a,"pot","Не удалось открыть кассу");}
                });
            }catch(Exception e){failV2Launch(launch,a,"pot",com.skammessenger.wallet.WalletForegroundGrant.refusal(e));}
        });
    }
    /** The version of the pot an action is for: its new config (create) or the config its bundle's pot_create names. */
    private static int potVersion(String action,String config,org.json.JSONArray payloads) throws Exception {
        if(action.equals("create"))return new JSONObject(config).getInt("v");
        for(int i=0;i<payloads.length();i++){JSONObject e=new JSONObject(payloads.getString(i));if("pot_create".equals(e.optString("type")))return e.getJSONObject("config").getInt("v");}
        throw new IllegalArgumentException("Нет приглашения в кассу");
    }
    private void potResult(ModuleCall call,ActivityResult result){
        releaseVisit(false);com.skammessenger.wallet.WalletPotsV2.disarm();
        potActive.set(false);call=visitCall(call);if(call==null)return;
        final Answer a=answer(call);
        try{
            if(result.getResultCode()!=Activity.RESULT_OK||result.getData()==null){a.ok(new JSObject().put("cancelled",true));return;}
            String payload=result.getData().getStringExtra("potEvent");
            if(payload==null)throw new IllegalArgumentException("No approved pot event");
            // A typed call signs only for the account it was made for, while that account is still open.
            if(call instanceof NativeAccountEntryWalletCall)((NativeAccountEntryWalletCall)call).ownerKey();
            // Point 56: every call, typed or not, signs only an event whose actor is the account open now;
            // an account switch during the pot visit is refused instead of signing another account's event.
            if(!owner(call).equals(new JSONObject(payload).optString("actor",null)))throw new IllegalStateException("Аккаунт изменился");
            a.ok(new JSObject().put("payload",payload).put("sig",crypto().signPotEventForPlugins(payload)));
        }catch(Exception e){a.refuse(e,"Касса недоступна. Повторите позже",null);}
        finally{released(call);}
    }

}
