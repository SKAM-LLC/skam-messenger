package com.skammessenger;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;
import androidx.core.content.ContextCompat;
import com.skammessenger.host.JSArray;
import com.skammessenger.host.JSObject;
import com.skammessenger.host.SkamModule;
import com.skammessenger.host.ModuleCall;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.audio.JavaAudioDeviceModule;

// Звонок — полностью нативным WebRTC (a не через getUserMedia/RTCPeerConnection
// внутри WebView). Причина: WebView отдаёт звук как обычное медиа, и когда
// Android-код (см. прежнюю версию CallAudioPlugin) пытался рулить
// AudioManager рядом с уже идущим WebView-аудиопотоком — поток рвался
// целиком (проверено на реальном звонке, звук пропадал совсем). Здесь же
// звуком управляет РОВНО один движок — сам WebRTC SDK — конфликтовать не с
// кем, и setSpeakerphoneOn/маршрутизация работают штатно, как в любом
// нативном звонилке.
//
// Роли простые (не "perfect negotiation", как в p2p.js для чата): кто
// звонит — тот всегда делает offer, кто принимает — всегда answer. Это
// однозначно известно заранее (direction "out"/"in" в calls.js), сложный
// glare-протокол тут не нужен.
//
// Сигналинг (SDP/ICE) наружу — тем же зашифрованным rtc_signal-каналом, что
// и раньше (см. calls.js:sendCallSignal), просто с новыми полями rtcSdp/
// rtcIce внутри уже существующего шифрованного payload. Сервер как не видел
// содержимое, так и не видит.
public class CallRtcPlugin extends SkamModule {
    private static final String TAG = "SKAM-Rtc";

    private PeerConnectionFactory factory;
    private PeerConnection pc;
    private AudioSource audioSource;
    private AudioTrack localAudioTrack;
    private boolean initialized = false;
    // У принимающей стороны pc создаётся только по нажатию "Принять" — а
    // звонящий начинает слать ICE-кандидаты сразу после invite, ЗАДОЛГО до
    // этого (пока у нас ещё звонит и pc==null). Раньше такие ранние
    // кандидаты просто терялись (addIceCandidate тихо не делала ничего,
    // если pc был null) — соединение потом не собиралось, хотя offer/answer
    // доходили нормально. Буферизуем и применяем всё разом, как только
    // setRemoteDescription() реально готов их принять.
    private final java.util.List<IceCandidate> pendingCandidates = new java.util.ArrayList<>();
    private boolean remoteDescSet = false;
    // SDK callbacks run on its signaling thread. Queue both bridge commands and
    // callbacks on one executor; never hold a Java monitor across JNI dispose.
    private final java.util.concurrent.ExecutorService rtcExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(
        runnable -> new Thread(runnable, "SKAM-RTC"));
    private final RtcOperationGuard<PeerConnection> rtcGuard = new RtcOperationGuard<>();

    /** The native call logic (calls/NativeCallEngine, 2026-10-21): the engine's paths and connection states, besides the
     * page's listeners. Called on SKAM-RTC. */
    public interface NativeEvents {
        void iceCandidate(String sdpMid, int sdpMLineIndex, String candidate);
        void connectionState(String state);
        /** «Принять» / «Отклонить» on the system notice: the saved press is taken with consumePendingCallAccept/Decline. */
        void acceptRequested();
        void declineRequested();
    }
    public volatile NativeEvents nativeEvents;
    /** The native voice channel (calls/NativeVoiceChannel): each pair's paths and states. Called on SKAM-RTC. */
    public interface NativeVoiceEvents {
        void ice(String peer, String sdpMid, int sdpMLineIndex, String candidate);
        void state(String peer, String state);
    }
    public volatile NativeVoiceEvents nativeVoiceEvents;
    /** Whether the microphone may be used now (the native call logic asks the person itself when not). */
    public boolean micAllowed() { return hasMicPermission(); }

    private void postRtc(Runnable action) {
        try { rtcExecutor.execute(action); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { /* Plugin destroyed; pending calls were cancelled. */ }
    }
    private void runRtc(ModuleCall call, Runnable action) {
        try {
            rtcExecutor.execute(() -> {
                try { action.run(); }
                catch (RuntimeException error) { call.reject("rtc-operation-failed"); }
            });
        } catch (java.util.concurrent.RejectedExecutionException error) { call.reject("call-ended"); }
    }
    private void onRtc(RtcOperationGuard.Ticket<PeerConnection> ticket, ModuleCall call, Runnable action) {
        postRtc(() -> {
            if (!rtcGuard.live(ticket)) return;
            try { action.run(); }
            catch (RuntimeException error) { failRtc(ticket, call, "rtc-operation-failed"); }
        });
    }
    private void withRtcOperation(ModuleCall call, java.util.function.Consumer<RtcOperationGuard.Ticket<PeerConnection>> action) {
        if (pc == null) { call.reject("no pc"); return; }
        var ticket = rtcGuard.track(() -> call.reject("call-ended"));
        try { action.accept(ticket); }
        catch (RuntimeException error) { failRtc(ticket, call, "rtc-operation-failed"); }
    }
    private void failRtc(RtcOperationGuard.Ticket<PeerConnection> ticket, ModuleCall call, String error) {
        if (rtcGuard.complete(ticket)) call.reject(error);
    }
    private void resolveRtc(RtcOperationGuard.Ticket<PeerConnection> ticket, ModuleCall call, JSObject data) {
        if (rtcGuard.complete(ticket)) call.resolve(data);
    }
    private void disposePeer() {
        // Invalidate first: close/dispose can synchronously emit SDK callbacks.
        rtcGuard.clear();
        PeerConnection oldPc = pc; pc = null;
        AudioTrack oldTrack = localAudioTrack; localAudioTrack = null;
        AudioSource oldSource = audioSource; audioSource = null;
        remoteDescSet = false; pendingCandidates.clear();
        try { if (oldPc != null) oldPc.dispose(); }
        finally {
            try { if (oldTrack != null) oldTrack.dispose(); }
            finally { if (oldSource != null) oldSource.dispose(); }
        }
    }

    @Override protected void handleOnDestroy() {
        IncomingRingtone.stop();
        postRtc(() -> {
            try { voiceLeaveAll(); } catch (RuntimeException ignored) {}
            try { disposePeer(); }
            finally { if (factory != null) { factory.dispose(); factory = null; initialized = false; } }
        });
        rtcExecutor.shutdown();
        // Point 62 (2026-10-12): the activity is gone, so no call UI can end the call any more. Stop the foreground service
        // and clear the active-call flag, else the process keeps a stale call notice and drops every later incoming call.
        try { IncomingCallUi.setActive(false); getContext().stopService(new Intent(getContext(), CallForegroundService.class)); }
        catch (Exception ignored) { /* best effort; the activity is being destroyed */ }
        super.handleOnDestroy();
    }

    // ---------- "Принять" нажали на системном уведомлении/полноэкранном
    // попапе звонка (см. CallMessagingService/IncomingCallActivity/
    // CallActionReceiver) — эти классы просто открывают MainActivity с
    // extra "acceptCall", сам приём звонка (WebRTC) им недоступен, это
    // умеет только JS. Тут только прокидываем сам факт нажатия в JS —
    // calls.js уже решает, принимать сразу (если invite уже пришёл) или
    // запомнить и принять, как только он придёт (см. handleCallSignal).
    // true, если extra был выставлен ДО того, как JS успел подписаться на
    // событие (типичный случай — холодный старт прямо по тапу на
    // уведомление): consumePendingCallAccept() ниже — это то, что JS
    // спрашивает сам при старте на случай именно такой гонки.
    private IncomingCallState.Session pendingCallAccept;

    @Override
    public void load() {
        IncomingCallUi.listen(this);
        receiveCallAccept(getActivity().getIntent());
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        receiveCallAccept(intent);
    }

    // Уведомление о входящем звонке гасим сами, изнутри приложения: кнопка
    // "Принять" теперь ведёт прямо на MainActivity (иначе Android 12+
    // блокирует запуск, см. CallActionReceiver), а значит погасить плашку
    // по пути больше некому.
    private synchronized void receiveCallAccept(Intent intent) {
        IncomingCallState.Session session = IncomingCallUi.takeAccept(getContext(), intent);
        if (session == null) return;
        pendingCallAccept = session;
        // The event is only a wakeup. JS consumes the saved exact reference once.
        NativeEvents events = nativeEvents;
        if (events != null) try { events.acceptRequested(); } catch (RuntimeException ignored) {}
    }

    public synchronized void consumePendingCallAccept(ModuleCall call) {
        JSObject data = new JSObject();
        IncomingCallState.Session pending = IncomingCallUi.pendingAccept(getContext(), pendingCallAccept);
        if (pending != null) {
            data.put("ref", pending.ref); data.put("expiresAt", pending.expiresAt);
            data.put("remainingMs", IncomingCallState.remaining(pending, android.os.SystemClock.elapsedRealtime()));
        }
        pendingCallAccept = null;
        call.resolve(data);
    }

    public void startRingtone(ModuleCall call) { IncomingRingtone.start(getContext()); call.resolve(); }
    public void stopRingtone(ModuleCall call) { IncomingRingtone.stop(); call.resolve(); }

    public void bindIncomingCall(ModuleCall call) {
        String ref = call.getString("ref");
        Long expiresAt = call.getLong("expiresAt");
        Long remainingMs = call.getLong("remainingMs");
        IncomingCallUi.begin(getContext(), ref, expiresAt != null ? expiresAt : 0, remainingMs != null ? remainingMs : 0, true);
        call.resolve();
    }

    void incomingDeclineAvailable() {
        NativeEvents events = nativeEvents;
        if (events != null) try { events.declineRequested(); } catch (RuntimeException ignored) {}
    }

    public void consumePendingCallDecline(ModuleCall call) {
        IncomingCallState.Session session = IncomingCallUi.takeDecline(getContext());
        JSObject data = new JSObject();
        if (session != null) {
            data.put("ref", session.ref); data.put("expiresAt", session.expiresAt);
            data.put("remainingMs", IncomingCallState.remaining(session, android.os.SystemClock.elapsedRealtime()));
        }
        call.resolve(data);
    }

    public synchronized void dismissIncomingCall(ModuleCall call) {
        String ref = call.getString("ref");
        if (IncomingCallState.validRef(ref)) {
            IncomingCallUi.finish(getContext(), ref);
            if (pendingCallAccept != null && pendingCallAccept.ref.equals(ref)) pendingCallAccept = null;
        }
        call.resolve();
    }

    // ---------- foreground service на время активного разговора ----------
    // См. CallForegroundService.java — JS зовёт start ровно в момент, когда
    // звонок реально стал "active" (не раньше, см. её javadoc про
    // разрешение на микрофон), и stop при любом завершении звонка.
    public void startCallForeground(ModuleCall call) {
        IncomingCallUi.setActive(true);
        Intent svc = new Intent(getContext(), CallForegroundService.class);
        svc.putExtra("peerName", call.getString("peerName", ""));
        androidx.core.content.ContextCompat.startForegroundService(getContext(), svc);
        call.resolve();
    }

    public void stopCallForeground(ModuleCall call) {
        IncomingCallUi.setActive(false);
        getContext().stopService(new Intent(getContext(), CallForegroundService.class));
        call.resolve();
    }

    private void ensureFactoryInitialized() {
        if (initialized) return;
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(getContext())
                .createInitializationOptions()
        );
        PeerConnectionFactory.Options options = new PeerConnectionFactory.Options();

        // Аудиомодуль задаём ЯВНО. Без него WebRTC берёт свой стандартный, а
        // тот отдаёт звук как ОБЫЧНОЕ МЕДИА (в dumpsys audio было видно:
        // usage=USAGE_MEDIA). Последствия ровно те, на которые жаловались:
        //   - громкость разговора регулировалась "музыкой", а кнопки громкости
        //     во время звонка крутят разговорный поток и ни на что не влияли;
        //   - при тихой медиа-громкости собеседника не слышно совсем;
        //   - Samsung глушит фоновое медиа-воспроизведение ("AudioHardening
        //     background playback would be muted" в логах) — звук пропадал,
        //     стоило свернуть приложение.
        // Теперь и запись, и воспроизведение помечены как разговорные:
        // громкость идёт по разговорному потоку, маршрутизация (динамик/ухо)
        // работает штатно, фоновое приглушение медиа нас не касается.
        JavaAudioDeviceModule adm = JavaAudioDeviceModule.builder(getContext())
            .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(
                new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule();

        factory = PeerConnectionFactory.builder()
            .setOptions(options)
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory();
        initialized = true;
    }

    /**
     * Адреса для установки соединения приходят из JS (см. ice.js), а НЕ зашиты
     * здесь.
     *
     * Раньше в этом методе стояли постоянные логин и пароль от TURN — одни и
     * те же на всех и навсегда. APK раздаётся файлом, а строки в нативном коде
     * лежат открытым текстом: эти данные извлекались из готового приложения
     * двумя командами, после чего кто угодно мог бесплатно гонять трафик через
     * наш сервер. Теперь приложение пароля не знает: перед каждым звонком оно
     * получает от сервера пропуск, живущий час.
     *
     * Если пропуска нет (сервер недоступен), остаётся только STUN: звонок
     * возможен напрямую и невозможен там, где нужна ретрансляция. Это лучше,
     * чем не звонить вовсе.
     */
    // Что движок реально применил — отдаём обратно в JS, чтобы попало в отчёт.
    private int appliedServers = 0;
    private boolean appliedRelay = false;
    private boolean appliedRelayOnly = false;

    /**
     * [relayOnly] - кандидаты только
     * через TURN, собеседник не узнаёт адрес телефона (звонок не с контактом).
     * Голосовой канал - нет: на сервере 8 выделений на человека и 41 порт, и
     * канал из многих людей без прямого пути просто не соединился бы.
     * Без пропуска TURN (сервер не
     * ответил) такой звонок не идёт напрямую - лучше не соединиться, чем
     * открыть адрес незнакомому; это пишется в журнал.
     */
    private PeerConnection.RTCConfiguration buildConfig(JSArray iceServers, boolean relayOnly) {
        java.util.List<PeerConnection.IceServer> servers = new java.util.ArrayList<>();
        if (iceServers != null) {
            for (int i = 0; i < iceServers.length(); i++) {
                try {
                    JSONObject entry = iceServers.getJSONObject(i);
                    JSONArray urls = entry.optJSONArray("urls");
                    if (urls == null || urls.length() == 0) continue;
                    java.util.List<String> urlList = new java.util.ArrayList<>();
                    for (int u = 0; u < urls.length(); u++) urlList.add(urls.getString(u));
                    PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(urlList);
                    String username = entry.optString("username", "");
                    String credential = entry.optString("credential", "");
                    if (!username.isEmpty()) b.setUsername(username);
                    if (!credential.isEmpty()) b.setPassword(credential);
                    servers.add(b.createIceServer());
                } catch (JSONException e) {
                    Log.w(TAG, "пропускаю негодную запись ICE: " + e.getMessage());
                }
            }
        }
        if (servers.isEmpty()) {
            Log.w(TAG, "ICE-серверы не переданы — остаётся только STUN");
            servers.add(PeerConnection.IceServer.builder(
                java.util.Arrays.asList("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")
            ).createIceServer());
        }
        // Запоминаем, что РЕАЛЬНО применено. Без этого в отчёте было видно
        // только то, что пропуск получил JavaScript, — а дошёл ли он до
        // движка, который ведёт звонок, оставалось загадкой.
        appliedServers = servers.size();
        appliedRelay = false;
        for (PeerConnection.IceServer srv : servers)
            for (String u : srv.urls) if (u.startsWith("turn:")) appliedRelay = true;
        Log.d(TAG, "ICE применено серверов: " + appliedServers + ", ретрансляция: " + appliedRelay);
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(servers);
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        appliedRelayOnly = relayOnly;
        if (relayOnly) {
            cfg.iceTransportsType = PeerConnection.IceTransportsType.RELAY;
            Log.d(TAG, appliedRelay ? "только через ретранслятор" : "нужна только ретрансляция, а пропуска TURN нет - звонок не соединится");
        }
        return cfg;
    }

    private void createPeerConnection(JSArray iceServers, boolean relayOnly) {
        disposePeer();
        final long generation = rtcGuard.generation();
        final PeerConnection[] owned = new PeerConnection[1];
        try {
        pc = factory.createPeerConnection(buildConfig(iceServers, relayOnly), new PeerConnection.Observer() {
            @Override public void onIceCandidate(IceCandidate candidate) {
                postRtc(() -> {
                if (!rtcGuard.current(owned[0], generation)) return;
                JSObject data = new JSObject();
                data.put("sdpMid", candidate.sdpMid);
                data.put("sdpMLineIndex", candidate.sdpMLineIndex);
                data.put("candidate", candidate.sdp);
                NativeEvents events = nativeEvents;
                if (events != null) try { events.iceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp); } catch (RuntimeException ignored) {}
                });
            }
            @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
                postRtc(() -> {
                if (!rtcGuard.current(owned[0], generation)) return;
                JSObject data = new JSObject();
                data.put("state", state.name());
                NativeEvents events = nativeEvents;
                if (events != null) try { events.connectionState(state.name()); } catch (RuntimeException ignored) {}
                Log.d(TAG, "connectionState: " + state.name());
                });
            }
            @Override public void onAddStream(MediaStream stream) {}
            @Override public void onRemoveStream(MediaStream stream) {}
            @Override public void onDataChannel(org.webrtc.DataChannel channel) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {}
            @Override public void onIceConnectionReceivingChange(boolean receiving) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}
            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
            @Override public void onRenegotiationNeeded() {}
            @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
            @Override public void onAddTrack(org.webrtc.RtpReceiver receiver, MediaStream[] streams) {}
        });
        if (pc == null) throw new IllegalStateException("Cannot create RTC connection");
        owned[0] = pc;
        rtcGuard.attach(pc);
        audioSource = factory.createAudioSource(new MediaConstraints());
        localAudioTrack = factory.createAudioTrack("audio0", audioSource);
        pc.addTrack(localAudioTrack, java.util.Collections.singletonList("stream0"));

        // A headset that is there takes the call, else the earpiece; one that comes later takes it too.
        talkSpeaker = false;
        com.skammessenger.calls.AudioRoutes.INSTANCE.applyPreferred(getContext(), false);
        followRoutes();
        } catch (RuntimeException error) {
            disposePeer();
            throw error;
        }
    }

    // RECORD_AUDIO — уже объявлено в манифесте, но это "опасное" разрешение,
    // системный запрос всё равно нужен во время выполнения. Раньше его сам
    // спрашивал WebView (через getUserMedia, см. MainActivity.onPermissionRequest) —
    // теперь микрофон берёт напрямую нативный WebRTC, тот путь для звонков
    // больше не срабатывает, спрашиваем явно сами. Если уже разрешили раньше
    // (даже через старую WebView-версию) — Android помнит, второй раз не спросит.
    public void requestMicrophone(ModuleCall call) {
        if (hasMicPermission()) call.resolve();
        else askPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, answers -> {
            if (hasMicPermission()) call.resolve();
            else call.reject("no-mic-permission");
            return kotlin.Unit.INSTANCE;
        });
    }

    private boolean hasMicPermission() {
        return ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED;
    }

    public void startAsCaller(ModuleCall call) {
        runRtc(call, () -> {
        if (!hasMicPermission()) { call.reject("no-mic-permission"); return; }
        if (voiceTrack != null) { call.reject("voice-active"); return; } // В голосовом канале звонок не начинается.
        ensureFactoryInitialized();
        createPeerConnection(call.getArray("iceServers"), call.getBoolean("relay", false));
        withRtcOperation(call, ticket -> ticket.owner.createOffer(localSdpObserver(ticket, call), new MediaConstraints()));
        });
    }

    public void startAsCallee(ModuleCall call) {
        runRtc(call, () -> {
        if (!hasMicPermission()) { call.reject("no-mic-permission"); return; }
        if (voiceTrack != null) { call.reject("voice-active"); return; } // В голосовом канале звонок не начинается.
        ensureFactoryInitialized();
        createPeerConnection(call.getArray("iceServers"), call.getBoolean("relay", false));
        JSObject applied = new JSObject();
        applied.put("iceApplied", appliedServers);
        applied.put("relayApplied", appliedRelay);
        applied.put("relayOnly", appliedRelayOnly);
        call.resolve(applied);
        });
    }

    public void setRemoteDescription(ModuleCall call) {
        runRtc(call, () -> withRtcOperation(call, ticket -> {
        String sdp = call.getString("sdp");
        String type = call.getString("type");
        SessionDescription.Type sdpType = "offer".equals(type)
            ? SessionDescription.Type.OFFER : SessionDescription.Type.ANSWER;
        ticket.owner.setRemoteDescription(new SimpleSdpObserver() {
            @Override public void onSetSuccess() {
                onRtc(ticket, call, () -> {
                remoteDescSet = true;
                for (IceCandidate ic : pendingCandidates) ticket.owner.addIceCandidate(ic);
                Log.d(TAG, "setRemoteDescription success, flushed " + pendingCandidates.size() + " buffered ICE candidates");
                pendingCandidates.clear();
                resolveRtc(ticket, call, new JSObject());
                });
            }
            @Override public void onSetFailure(String error) {
                onRtc(ticket, call, () -> failRtc(ticket, call, "rtc-remote-sdp-failed"));
            }
        }, new SessionDescription(sdpType, sdp));
        }));
    }

    public void createAnswer(ModuleCall call) {
        runRtc(call, () -> withRtcOperation(call, ticket ->
            ticket.owner.createAnswer(localSdpObserver(ticket, call), new MediaConstraints())));
    }

    /**
     * Checklist point 60 (2026-10-14): после смены сети (Wi-Fi пропал и вернулся, переход между сетями) старые пути связи
     * принадлежат исчезнувшей сети, и звонок по ним не вернётся. Звонящий просит новые: ICE restart на том же соединении -
     * новое предложение уходит собеседнику тем же зашифрованным сигналом звонка (calls.js restartIce), тот отвечает.
     */
    /**
     * Review 2026-11-24: a relay-only call's ICE restart needs TURN allocations, and coturn refuses a pass that has run out
     * (a call started on an old one, a restart after a network change) - with relay only there would be no path at all. The
     * controller hands a fresh pass here first; the configuration is the one buildConfig made at the start, new servers.
     */
    public void refreshIce(ModuleCall call) {
        runRtc(call, () -> {
            if (pc != null) pc.setConfiguration(buildConfig(call.getArray("iceServers"), call.getBoolean("relay", false)));
            call.resolve();
        });
    }

    public void restartOffer(ModuleCall call) {
        runRtc(call, () -> withRtcOperation(call, ticket -> {
            ticket.owner.restartIce();
            MediaConstraints constraints = new MediaConstraints();
            constraints.mandatory.add(new MediaConstraints.KeyValuePair("IceRestart", "true"));
            ticket.owner.createOffer(localSdpObserver(ticket, call), constraints);
        }));
    }

    private SdpObserver localSdpObserver(RtcOperationGuard.Ticket<PeerConnection> ticket, ModuleCall call) {
        return new SimpleSdpObserver() {
            @Override public void onCreateSuccess(SessionDescription desc) {
                onRtc(ticket, call, () -> ticket.owner.setLocalDescription(new SimpleSdpObserver() {
                @Override public void onSetSuccess() {
                onRtc(ticket, call, () -> {
                JSObject data = new JSObject();
                data.put("sdp", desc.description);
                data.put("type", desc.type.canonicalForm());
                data.put("iceApplied", appliedServers);
                data.put("relayApplied", appliedRelay);
                resolveRtc(ticket, call, data);
                });
                }
                @Override public void onSetFailure(String error) {
                    onRtc(ticket, call, () -> failRtc(ticket, call, "rtc-local-sdp-failed"));
                }
                }, desc));
            }
            @Override public void onCreateFailure(String error) {
                onRtc(ticket, call, () -> failRtc(ticket, call, "rtc-create-sdp-failed"));
            }
        };
    }

    public void addIceCandidate(ModuleCall call) {
        runRtc(call, () -> {
        String sdpMid = call.getString("sdpMid");
        Integer sdpMLineIndex = call.getInt("sdpMLineIndex", 0);
        String candidate = call.getString("candidate");
        IceCandidate ic = new IceCandidate(sdpMid, sdpMLineIndex, candidate);
        // pc может уже существовать (звонящий сам себе создаёт его сразу в
        // startAsCaller), но remoteDescSet станет true только после
        // setRemoteDescription — до этого addIceCandidate() у WebRTC может
        // тихо не сработать. Буферизуем до момента, когда оба условия верны.
        if (pc == null) { call.reject("no pc"); return; }
        if (!remoteDescSet) {
            if (pendingCandidates.size() >= 128) { call.reject("too-many-ice-candidates"); return; }
            pendingCandidates.add(ic);
            call.resolve();
            return;
        }
        pc.addIceCandidate(ic);
        call.resolve();
        });
    }

    public void setMuted(ModuleCall call) {
        runRtc(call, () -> {
        boolean muted = Boolean.TRUE.equals(call.getBoolean("muted", false));
        if (localAudioTrack != null) localAudioTrack.setEnabled(!muted);
        call.resolve();
        });
    }

    public void setSpeaker(ModuleCall call) {
        runRtc(call, () -> {
        boolean on = Boolean.TRUE.equals(call.getBoolean("on", false));
        // Off goes back to the headset in use or there, else the earpiece.
        talkSpeaker = on;
        boolean ok = com.skammessenger.calls.AudioRoutes.INSTANCE.setSpeaker(getContext(), on);
        // Отдаём результат наружу: раньше переключение молча не срабатывало,
        // и понять это можно было только на слух.
        call.resolve(new JSObject().put("applied", ok));
        });
    }

    /**
     * Сколько звука реально ушло и пришло, и какой путь выбран.
     *
     * Это разделяет два совершенно разных диагноза при жалобе «не слышно»:
     * если пришло 0 байт — звук не доходит по сети (виноват путь связи);
     * если байты идут, а тишина — доходит, но не воспроизводится (виновата
     * маршрутизация звука на устройстве). Без этого замера отличить одно от
     * другого нельзя, и чинить приходится наугад.
     */
    public void audioStats(ModuleCall call) {
        runRtc(call, () -> withRtcOperation(call, ticket -> ticket.owner.getStats(report -> onRtc(ticket, call, () -> {
            long sent = 0, received = 0, packets = 0;
            String pair = "?";
            for (org.webrtc.RTCStats st : report.getStatsMap().values()) {
                java.util.Map<String, Object> m = st.getMembers();
                if ("outbound-rtp".equals(st.getType()) && "audio".equals(String.valueOf(m.get("kind")))) {
                    Object v = m.get("bytesSent");
                    if (v instanceof Number) sent += ((Number) v).longValue();
                } else if ("inbound-rtp".equals(st.getType()) && "audio".equals(String.valueOf(m.get("kind")))) {
                    Object v = m.get("bytesReceived");
                    if (v instanceof Number) received += ((Number) v).longValue();
                    Object p = m.get("packetsReceived");
                    if (p instanceof Number) packets += ((Number) p).longValue();
                } else if ("candidate-pair".equals(st.getType()) && Boolean.TRUE.equals(m.get("nominated"))) {
                    pair = String.valueOf(m.get("state"));
                }
            }
            JSObject out = new JSObject();
            out.put("bytesSent", sent);
            out.put("bytesReceived", received);
            out.put("packetsReceived", packets);
            out.put("pair", pair);
            resolveRtc(ticket, call, out);
        }))));
    }

    public void hangup(ModuleCall call) {
        runRtc(call, () -> {
        disposePeer();
        // Point 62: the speaker goes back off (Android 11 and older keep it on otherwise); a headset is let go too.
        if (voiceTrack == null) { stopFollowingRoutes(); com.skammessenger.calls.AudioRoutes.INSTANCE.release(getContext()); }
        call.resolve();
        });
    }

    // ---------- Where the talk's sound goes: the earpiece, the speaker, a Bluetooth headset, wired ----------
    private volatile boolean talkSpeaker = false;
    private kotlin.jvm.functions.Function0<kotlin.Unit> stopRoutes = null;
    private synchronized void followRoutes() {
        if (stopRoutes != null) return;
        stopRoutes = com.skammessenger.calls.AudioRoutes.INSTANCE.follow(getContext(), () -> talkSpeaker, () -> kotlin.Unit.INSTANCE);
    }
    private synchronized void stopFollowingRoutes() {
        kotlin.jvm.functions.Function0<kotlin.Unit> stop = stopRoutes; stopRoutes = null;
        if (stop != null) stop.invoke();
    }
    private JSObject routesJson() {
        JSArray list = new JSArray();
        for (com.skammessenger.calls.AudioRoutes.Route r : com.skammessenger.calls.AudioRoutes.INSTANCE.routes(getContext())) {
            JSObject o = new JSObject();
            o.put("route", r.getKind().name().toLowerCase(java.util.Locale.ROOT));
            if (r.getName() != null) o.put("name", r.getName());
            list.put(o);
        }
        com.skammessenger.calls.AudioRoutes.Kind now = com.skammessenger.calls.AudioRoutes.INSTANCE.current(getContext());
        return new JSObject().put("routes", list).put("current", now == null ? null : now.name().toLowerCase(java.util.Locale.ROOT));
    }
    /** {routes:[{route: earpiece|speaker|bluetooth|wired, name?}], current}: where a call's or a channel's sound can go now. */
    public void audioRoutes(ModuleCall call) { call.resolve(routesJson()); }
    /** The native «Вывод звука» sheet (the voice channel's page sheet opens it): {route} chosen, or {} when it was closed. */
    public void chooseAudioRoute(ModuleCall call) {
        android.app.Activity activity = getActivity();
        if (activity == null) { call.reject("no-activity"); return; }
        activity.runOnUiThread(() -> {
            java.util.List<com.skammessenger.calls.AudioRoutes.Route> routes = com.skammessenger.calls.AudioRoutes.INSTANCE.routes(activity);
            if (routes.isEmpty()) { call.resolve(new JSObject()); return; }
            final boolean[] answered = { false };
            android.app.Dialog d = com.skammessenger.chats.RouteChooser.INSTANCE.show(activity, new com.skammessenger.wallet.WalletUi(activity), routes,
                com.skammessenger.calls.AudioRoutes.INSTANCE.current(activity), kind -> {
                    answered[0] = true;
                    talkSpeaker = kind == com.skammessenger.calls.AudioRoutes.Kind.SPEAKER;
                    com.skammessenger.calls.AudioRoutes.INSTANCE.select(activity, kind);
                    call.resolve(new JSObject().put("route", kind.name().toLowerCase(java.util.Locale.ROOT)));
                    return kotlin.Unit.INSTANCE;
                });
            d.setOnDismissListener(x -> { if (!answered[0]) call.resolve(new JSObject()); });
        });
    }
    /** {route}: the sound there; {applied}. */
    public void setAudioRoute(ModuleCall call) {
        String route = call.getString("route", "");
        com.skammessenger.calls.AudioRoutes.Kind kind;
        try { kind = com.skammessenger.calls.AudioRoutes.Kind.valueOf(route.toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { call.reject("unknown-route"); return; }
        talkSpeaker = kind == com.skammessenger.calls.AudioRoutes.Kind.SPEAKER;
        boolean ok = com.skammessenger.calls.AudioRoutes.INSTANCE.select(getContext(), kind);
        call.resolve(new JSObject().put("applied", ok));
    }

    // ---------- «Пространства»: голосовой канал до 8 человек ----------
    // Свой набор соединений рядом со звонком один на один: по соединению на каждого собеседника канала (не больше 7), один
    // общий микрофон. Пока идёт звонок, в канал не войти, и наоборот (calls.js / voice-channel.js). Всё - на SKAM-RTC.
    private final java.util.Map<String, PeerConnection> voicePeers = new java.util.HashMap<>();
    private final java.util.Map<String, java.util.List<IceCandidate>> voicePending = new java.util.HashMap<>();
    private final java.util.Set<String> voiceRemoteSet = new java.util.HashSet<>();
    private AudioSource voiceSource; private AudioTrack voiceTrack; private JSArray voiceIceServers;
    private static final int VOICE_PEERS = 7;

    private boolean voicePeerName(String peer) { return peer != null && peer.matches("[A-Za-z0-9_-]{43}"); }
    public void voiceJoin(ModuleCall call) {
        runRtc(call, () -> {
            if (!hasMicPermission()) { call.reject("no-mic-permission"); return; }
            if (pc != null) { call.reject("call-active"); return; }
            ensureFactoryInitialized();
            // A join starts clean: whatever an earlier page left (a reload in the channel) goes first.
            if (voiceTrack != null || !voicePeers.isEmpty()) voiceLeaveAll();
            if (voiceTrack == null) {
                voiceSource = factory.createAudioSource(new MediaConstraints());
                voiceTrack = factory.createAudioTrack("voice0", voiceSource);
                // В канале по умолчанию громкий динамик, а гарнитура, если она есть, - вместо него.
                talkSpeaker = true;
                com.skammessenger.calls.AudioRoutes.INSTANCE.applyPreferred(getContext(), true);
                followRoutes();
            }
            voiceIceServers = call.getArray("iceServers");
            call.resolve();
        });
    }
    /** [peer]'s connection made anew for a new offer (an old one - failed, or of the peer's previous join - goes; the
     * paths that came ahead of this offer are kept). */
    private PeerConnection voicePeer(String peer) {
        PeerConnection existing = voicePeers.remove(peer);
        voiceRemoteSet.remove(peer);
        if (existing != null) existing.dispose();
        if (voiceTrack == null) throw new IllegalStateException("not joined");
        if (voicePeers.size() >= VOICE_PEERS) throw new IllegalStateException("full");
        final PeerConnection[] owned = new PeerConnection[1];
        PeerConnection p = factory.createPeerConnection(buildConfig(voiceIceServers, false), new PeerConnection.Observer() {
            @Override public void onIceCandidate(IceCandidate c) {
                postRtc(() -> {
                    if (voicePeers.get(peer) != owned[0]) return;
                    NativeVoiceEvents ev = nativeVoiceEvents;
                    if (ev != null) try { ev.ice(peer, c.sdpMid, c.sdpMLineIndex, c.sdp); } catch (RuntimeException ignored) {}
                });
            }
            @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
                postRtc(() -> {
                    if (voicePeers.get(peer) != owned[0]) return;
                                        NativeVoiceEvents ev = nativeVoiceEvents;
                    if (ev != null) try { ev.state(peer, state.name()); } catch (RuntimeException ignored) {}
                });
            }
            @Override public void onAddStream(MediaStream stream) {}
            @Override public void onRemoveStream(MediaStream stream) {}
            @Override public void onDataChannel(org.webrtc.DataChannel channel) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {}
            @Override public void onIceConnectionReceivingChange(boolean receiving) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}
            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
            @Override public void onRenegotiationNeeded() {}
            @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
            @Override public void onAddTrack(org.webrtc.RtpReceiver receiver, MediaStream[] streams) {}
        });
        if (p == null) throw new IllegalStateException("Cannot create RTC connection");
        owned[0] = p;
        p.addTrack(voiceTrack, java.util.Collections.singletonList("voice"));
        voicePeers.put(peer, p);
        return p;
    }
    /** Local SDP made, set, and given to JS as {sdp}; [owner] must still be [peer]'s connection when each step lands. */
    private SdpObserver voiceLocal(String peer, PeerConnection owner, ModuleCall call) {
        return new SimpleSdpObserver() {
            @Override public void onCreateSuccess(SessionDescription sdp) {
                postRtc(() -> {
                    if (voicePeers.get(peer) != owner) { call.reject("voice-peer-gone"); return; }
                    owner.setLocalDescription(new SimpleSdpObserver() {
                        @Override public void onSetSuccess() { postRtc(() -> {
                            if (voicePeers.get(peer) != owner) { call.reject("voice-peer-gone"); return; }
                            JSObject d = new JSObject(); d.put("sdp", sdp.description); call.resolve(d);
                        }); }
                        @Override public void onSetFailure(String e) { call.reject("voice-local-failed"); }
                    }, sdp);
                });
            }
            @Override public void onCreateFailure(String e) { call.reject("voice-create-failed"); }
        };
    }
    private void voiceFlush(String peer, PeerConnection p) {
        voiceRemoteSet.add(peer);
        java.util.List<IceCandidate> list = voicePending.remove(peer);
        if (list != null) for (IceCandidate c : list) p.addIceCandidate(c);
    }
    /** {peer}: this phone offers to [peer] (it sorts first, VoiceMesh): {sdp}. */
    public void voiceOffer(ModuleCall call) {
        runRtc(call, () -> {
            String peer = call.getString("peer"); if (!voicePeerName(peer)) { call.reject("bad-peer"); return; }
            PeerConnection p = voicePeer(peer);
            p.createOffer(voiceLocal(peer, p, call), new MediaConstraints());
        });
    }
    /** {peer, sdp}: [peer]'s offer: this phone's answer {sdp}. */
    public void voiceAccept(ModuleCall call) {
        runRtc(call, () -> {
            String peer = call.getString("peer"), sdp = call.getString("sdp");
            if (!voicePeerName(peer) || sdp == null || sdp.length() > 65536) { call.reject("bad-offer"); return; }
            PeerConnection p = voicePeer(peer);
            p.setRemoteDescription(new SimpleSdpObserver() {
                @Override public void onSetSuccess() { postRtc(() -> {
                    if (voicePeers.get(peer) != p) { call.reject("voice-peer-gone"); return; }
                    voiceFlush(peer, p);
                    p.createAnswer(voiceLocal(peer, p, call), new MediaConstraints());
                }); }
                @Override public void onSetFailure(String e) { call.reject("voice-remote-failed"); }
            }, new SessionDescription(SessionDescription.Type.OFFER, sdp));
        });
    }
    /** {peer, sdp}: [peer]'s answer to this phone's offer. */
    public void voiceAnswer(ModuleCall call) {
        runRtc(call, () -> {
            String peer = call.getString("peer"), sdp = call.getString("sdp");
            PeerConnection p = voicePeers.get(peer);
            if (p == null || sdp == null || sdp.length() > 65536) { call.reject("no-voice-peer"); return; }
            p.setRemoteDescription(new SimpleSdpObserver() {
                @Override public void onSetSuccess() { postRtc(() -> { if (voicePeers.get(peer) == p) voiceFlush(peer, p); call.resolve(); }); }
                @Override public void onSetFailure(String e) { call.reject("voice-remote-failed"); }
            }, new SessionDescription(SessionDescription.Type.ANSWER, sdp));
        });
    }
    /** {peer, sdpMid, sdpMLineIndex, candidate}: a path to [peer] (kept until its description is set; at most 128). */
    public void voiceIce(ModuleCall call) {
        runRtc(call, () -> {
            String peer = call.getString("peer"), cand = call.getString("candidate");
            if (!voicePeerName(peer) || cand == null || cand.length() > 4096) { call.reject("bad-ice"); return; }
            IceCandidate c = new IceCandidate(call.getString("sdpMid"), call.getInt("sdpMLineIndex", 0), cand);
            PeerConnection p = voicePeers.get(peer);
            if (p != null && voiceRemoteSet.contains(peer)) p.addIceCandidate(c);
            else { java.util.List<IceCandidate> list = voicePending.computeIfAbsent(peer, k -> new java.util.ArrayList<>()); if (list.size() < 128) list.add(c); }
            call.resolve();
        });
    }
    private void voiceDispose(String peer) {
        PeerConnection p = voicePeers.remove(peer); voicePending.remove(peer); voiceRemoteSet.remove(peer);
        if (p != null) p.dispose();
    }
    /** {peer}: the connection to [peer] closed (it left). */
    public void voiceClose(ModuleCall call) { runRtc(call, () -> { voiceDispose(call.getString("peer")); call.resolve(); }); }
    private void voiceLeaveAll() {
        for (String peer : new java.util.ArrayList<>(voicePeers.keySet())) voiceDispose(peer);
        voicePending.clear();
        AudioTrack t = voiceTrack; voiceTrack = null; AudioSource s = voiceSource; voiceSource = null;
        try { if (t != null) t.dispose(); } finally { if (s != null) s.dispose(); }
        // The speaker the channel turned on goes back, as after a call (hangup), and the channel's foreground notice goes.
        if (t == null || pc != null) return;
        stopFollowingRoutes();
        com.skammessenger.calls.AudioRoutes.INSTANCE.release(getContext());
        IncomingCallUi.setActive(false);
        getContext().stopService(new Intent(getContext(), CallForegroundService.class));
    }
    /** This phone leaves the channel: every connection and the microphone go. */
    public void voiceLeave(ModuleCall call) { runRtc(call, () -> { voiceLeaveAll(); call.resolve(); }); }
    /** {muted}: this phone's microphone in the channel. */
    public void voiceMute(ModuleCall call) {
        runRtc(call, () -> { if (voiceTrack != null) voiceTrack.setEnabled(!Boolean.TRUE.equals(call.getBoolean("muted", false))); call.resolve(); });
    }

    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription desc) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String error) {}
        @Override public void onSetFailure(String error) {}
    }
}
