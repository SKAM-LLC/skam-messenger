package com.skammessenger;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import androidx.annotation.NonNull;

/** Native call surfaces matching the application appearance. */
public final class CallScreenDrawable extends Drawable {
    public enum Kind { BACKGROUND, AVATAR, ACCEPT, DECLINE, LOCK }
    private final Kind kind;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    /** UI audit 2026-11-01: the background's glow is the theme's («Мята» keeps its green). */
    private final com.skammessenger.chats.SkamTheme.Palette theme;
    /** The theme already read in this process («Мята» when none was). */
    public CallScreenDrawable(Kind kind) { this(kind,null); }
    /** [context]: read the theme if this process has not yet (a call can open SKAM cold). */
    public CallScreenDrawable(Kind kind,@androidx.annotation.Nullable android.content.Context context) {
        this.kind=kind;
        theme=context!=null?com.skammessenger.chats.SkamTheme.INSTANCE.current(context):com.skammessenger.chats.SkamTheme.INSTANCE.getNow();
    }
    @Override public void draw(@NonNull Canvas canvas) { drawTone(canvas); }
    private void drawTone(Canvas canvas) {
        Rect r=getBounds();float w=r.width(),h=r.height();
        if(w<=0 || h<=0)return;
        int saved=canvas.save();canvas.translate(r.left,r.top);
        paint.setStyle(Paint.Style.FILL);paint.setShader(null);
        if(kind==Kind.BACKGROUND) {
            // CSS radial-gradient(130% 75% at 50% 18%, ...): elliptical radii, not a circle.
            // Another theme: accentB at 35 % over its middle, the middle, its ground (NativeCallScreen's CallGround).
            int[] colors=!theme.getGradient()?new int[]{0xff3e5a50,0xff1b2522,0xff0b0c0c}:new int[]{
                androidx.core.graphics.ColorUtils.compositeColors(com.skammessenger.chats.SkamTheme.INSTANCE.alpha(theme.getAccentB(),.35f),theme.getMid()),
                theme.getMid(),theme.getGround()};
            RadialGradient gradient=new RadialGradient(0,0,1,colors,new float[]{0f,.46f,1f},Shader.TileMode.CLAMP);
            Matrix matrix=new Matrix();matrix.setScale(w*1.30f,h*.75f);matrix.postTranslate(w*.50f,h*.18f);
            gradient.setLocalMatrix(matrix);paint.setShader(gradient);
            canvas.drawRect(0,0,w,h,paint);paint.setShader(null);
        } else if(kind==Kind.AVATAR) {
            paint.setShader(new LinearGradient(0,0,0,h,0xff98a6b6,0xff6e7d8e,Shader.TileMode.CLAMP));
            canvas.drawCircle(w/2,h/2,Math.min(w,h)/2,paint);paint.setShader(null);
        } else {
            float iconSize=kind==Kind.LOCK?Math.min(w,h):Math.min(w,h)*28f/72f;
            if(kind!=Kind.LOCK){
                paint.setColor(kind==Kind.ACCEPT?0xff3f9a6e:0xffd8483d);
                canvas.drawCircle(w/2,h/2,Math.min(w,h)/2,paint);
            }
            canvas.translate((w-iconSize)/2,(h-iconSize)/2);canvas.scale(iconSize/24,iconSize/24);
            paint.setColor(kind==Kind.LOCK?0xb8f5f5f7:Color.WHITE);
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(1.65f);
            paint.setStrokeCap(Paint.Cap.ROUND);paint.setStrokeJoin(Paint.Join.ROUND);
            if(kind==Kind.LOCK){
                canvas.drawRoundRect(5.4f,10.4f,18.6f,20f,2.6f,2.6f,paint);
                canvas.drawPath(androidx.core.graphics.PathParser.createPathFromPathData("M8.4 10.4V8a3.6 3.6 0 0 1 7.2 0v2.4"),paint);
            }else{
                if(kind==Kind.DECLINE)canvas.rotate(135,12,12);
                // Exact phone path from redesign-v2/icons-v2.js, shared by accept and decline.
                canvas.drawPath(androidx.core.graphics.PathParser.createPathFromPathData(
                    "M6.7 3.8h2.2c.4 0 .8.3.9.7l.9 3.2c.1.4 0 .8-.3 1L8.9 9.9a11.4 11.4 0 0 0 5.3 5.3l1.2-1.5c.3-.3.7-.4 1-.3l3.2.9c.4.1.7.5.7.9v2.2c0 1.2-1 2.1-2.2 2A15.8 15.8 0 0 1 4.7 6c-.1-1.2.8-2.2 2-2.2Z"),paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }
        canvas.restoreToCount(saved);
    }
    @Override public void setAlpha(int alpha){paint.setAlpha(alpha);invalidateSelf();}
    @Override public void setColorFilter(android.graphics.ColorFilter filter){paint.setColorFilter(filter);invalidateSelf();}
    @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
}
