package com.skammessenger;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** A bounded foreground ring. System notification owns sound when already present. */
final class IncomingRingtone {
    private static final Handler handler=new Handler(Looper.getMainLooper());
    private static Ringtone ringtone;
    private static Vibrator vibrator;
    private static Runnable tick;
    static boolean soundAllowed(int mode,int filter) {
        return mode==AudioManager.RINGER_MODE_NORMAL && filter==NotificationManager.INTERRUPTION_FILTER_ALL;
    }
    /** The ring's vibration for [ms]: half a second on, a second off, then it ends by itself. Not a repeating one: Android
     * may freeze a SKAM in the background mid-ring, and a frozen SKAM cannot cancel it (emulators 2026-11-04: the ring went
     * on half a minute after the call, until SKAM was opened). */
    static long[] vibration(long ms) {
        int cycles=(int)Math.max(1,Math.min(200,(ms+1499)/1500));
        long[] pattern=new long[1+2*cycles];
        for(int i=0;i<cycles;i++){pattern[1+2*i]=500;pattern[2+2*i]=1000;}
        return pattern;
    }
    static void start(Context context) {
        Context app=context.getApplicationContext();
        handler.post(()->{
            stopNow();
            NotificationManager manager=(NotificationManager)app.getSystemService(Context.NOTIFICATION_SERVICE);
            if(manager==null)return;
            for(android.service.notification.StatusBarNotification n:manager.getActiveNotifications())
                if(n.getId()==CallMessagingService.NOTIFICATION_ID)return;
            AudioManager audio=(AudioManager)app.getSystemService(Context.AUDIO_SERVICE);
            if(audio==null || manager.getCurrentInterruptionFilter()!=NotificationManager.INTERRUPTION_FILTER_ALL)return;
            long deadline=SystemClock.elapsedRealtime()+IncomingCallState.TTL_MS;
            try {
                AudioAttributes attrs=new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
                if(audio.getRingerMode()==AudioManager.RINGER_MODE_VIBRATE) {
                    vibrator=(Vibrator)app.getSystemService(Context.VIBRATOR_SERVICE);
                    if(vibrator!=null) {
                        long[] pattern=vibration(IncomingCallState.TTL_MS);
                        if(android.os.Build.VERSION.SDK_INT>=26)vibrator.vibrate(VibrationEffect.createWaveform(pattern,-1),attrs);
                        else vibrator.vibrate(pattern,-1,attrs);
                    }
                } else if(soundAllowed(audio.getRingerMode(),manager.getCurrentInterruptionFilter())) {
                    ringtone=RingtoneManager.getRingtone(app,RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE));
                    // Not looping (for the same reason as [vibration]): one play-through at a time, the tick starts the next, so a
                    // frozen SKAM's ring ends with the play-through it is in.
                    if(ringtone!=null){ringtone.setAudioAttributes(attrs);ringtone.play();}
                } else return;
                final int initialMode=audio.getRingerMode();
                tick=()->{
                    if(SystemClock.elapsedRealtime()>=deadline || audio.getRingerMode()!=initialMode || manager.getCurrentInterruptionFilter()!=NotificationManager.INTERRUPTION_FILTER_ALL){stopNow();return;}
                    if(ringtone!=null&&!ringtone.isPlaying())ringtone.play();
                    if(tick!=null)handler.postDelayed(tick,250);
                };
                handler.postDelayed(tick,250);
            } catch(RuntimeException ignored){stopNow();}
        });
    }
    static void stop(){handler.post(IncomingRingtone::stopNow);}
    private static void stopNow(){
        if(tick!=null)handler.removeCallbacks(tick);tick=null;
        if(ringtone!=null){ringtone.stop();ringtone=null;}
        if(vibrator!=null){vibrator.cancel();vibrator=null;}
    }
}
