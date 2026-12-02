package com.skammessenger.chats

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable

/** The back camera full screen and a frame to hold the code in; each frame's brightness plane
 * is read with ZXing (QrDecode) on a camera thread. [accept] says whether a read text is the code wanted: then the screen
 * closes and [done] has it; another code says [wrongText] for a moment. Closing, Back or leaving the app end the camera;
 * [done] gets null then. The CAMERA permission is the caller's to have asked. Main thread. QA builds have a field for the
 * code's text too (an emulator's camera shows no code). */
internal class NativeQrScanner private constructor(private val activity:ComponentActivity,title:String,note:String,
                                                   private val wrongText:String,private val accept:(String)->Boolean,
                                                   private var done:((String?)->Unit)?):Closeable {
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    /** Read on the camera thread too (its callbacks): a camera opened after the close is closed at once. */
    @Volatile private var closed=false
    private var shown:Closeable?=null
    private val texture=TextureView(activity)
    private val message=ui.text("",15f).apply { setTextColor(Color.WHITE);gravity=Gravity.CENTER }
    private var thread:HandlerThread?=null
    private var handler:Handler?=null
    private var preview:Surface?=null
    private var camera:CameraDevice?=null
    private var session:CameraCaptureSession?=null
    private var reader:ImageReader?=null
    @Volatile private var reading=true
    private var lastRead=0L
    private var wrongAt=0L
    private var luma=ByteArray(0)
    val view:FrameLayout=FrameLayout(activity).apply {
        setBackgroundColor(Color.BLACK);isClickable=true
        addView(texture,FrameLayout.LayoutParams(-1,-1))
        // The frame to hold the code in, over the picture.
        addView(View(activity).apply { background=GradientDrawable().apply { setStroke(ui.dp(3),Color.WHITE);cornerRadius=ui.dp(24).toFloat() } },
            FrameLayout.LayoutParams(ui.dp(250),ui.dp(250),Gravity.CENTER))
        addView(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(24),ui.dp(56),ui.dp(24),0)
            setBackgroundColor(0x88000000.toInt())
            addView(ui.text(title,22f,bold=true).apply { setTextColor(Color.WHITE) })
            addView(ui.text(note,15f).apply { setTextColor(0xDDFFFFFF.toInt());setPadding(0,ui.dp(8),0,ui.dp(16)) })
        },FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
        addView(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(12),ui.dp(20),ui.dp(32))
            addView(message,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(12) })
            if(com.skammessenger.BuildConfig.QA_BUILD) {
                val field=EditText(activity).apply { isSingleLine=true;hint="QA: skam-link:1:…";inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;ui.styleInput(this) }
                addView(field,LinearLayout.LayoutParams(-1,-2))
                addView(ui.button("QA: OK") { found(field.text?.toString().orEmpty()) },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
            }
            addView(ui.button(activity.getString(R.string.entry_cancel)) { close() },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        },FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
    }
    private val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_STOP || event==Lifecycle.Event.ON_DESTROY)close() }

    private fun start() {
        texture.surfaceTextureListener=object:TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface:SurfaceTexture,width:Int,height:Int) { openCamera() }
            override fun onSurfaceTextureSizeChanged(surface:SurfaceTexture,width:Int,height:Int) { fit() }
            override fun onSurfaceTextureDestroyed(surface:SurfaceTexture):Boolean { stopCamera();return true }
            override fun onSurfaceTextureUpdated(surface:SurfaceTexture) {}
        }
        if(texture.isAvailable)openCamera()
    }
    private var previewW=1280;private var previewH=720;private var sensor=90
    @SuppressLint("MissingPermission") // The caller asked for it; a refusal ends in onError.
    private fun openCamera() {
        if(closed || camera!=null)return
        val manager=activity.getSystemService(CameraManager::class.java) ?: return fail()
        val id=runCatching { manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_BACK }
            ?: manager.cameraIdList.firstOrNull() }.getOrNull() ?: return fail()
        val traits=runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return fail()
        sensor=traits.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        // A 16:9 size near 1280 x 720: enough for a code across the frame, little to read each time.
        val sizes=traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
        sizes.filter { it.width<=1920 && it.height<=1080 }.minByOrNull { kotlin.math.abs(it.width*it.height-1280*720)+kotlin.math.abs(it.width*9-it.height*16) }?.let { previewW=it.width;previewH=it.height }
        val t=HandlerThread("skam-qr-camera").also { it.start() };thread=t
        val handler=Handler(t.looper);this.handler=handler
        val r=ImageReader.newInstance(previewW,previewH,ImageFormat.YUV_420_888,2);reader=r
        r.setOnImageAvailableListener({ ir -> frame(ir) },handler)
        try {
            opening=true
            manager.openCamera(id,object:CameraDevice.StateCallback() {
                override fun onOpened(device:CameraDevice) {
                    opening=false
                    camera=device
                    if(closed) { stopCamera();return } // Closed while it opened (review 2026-11-03: it stayed held).
                    main.post { fit() }
                    val st=texture.surfaceTexture ?: return fail()
                    st.setDefaultBufferSize(previewW,previewH)
                    val preview=Surface(st);this@NativeQrScanner.preview=preview
                    try {
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(listOf(preview,r.surface),object:CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s:CameraCaptureSession) {
                                if(closed) { s.close();stopCamera();return }
                                session=s
                                runCatching {
                                    val req=device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(preview);addTarget(r.surface)
                                        set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                    }
                                    s.setRepeatingRequest(req.build(),null,handler)
                                }.onFailure { fail() }
                            }
                            override fun onConfigureFailed(s:CameraCaptureSession) { fail() }
                        },handler)
                    } catch(_:Exception) { fail() }
                }
                override fun onDisconnected(device:CameraDevice) { opening=false;device.close();if(camera===device)camera=null }
                override fun onError(device:CameraDevice,error:Int) { opening=false;device.close();if(camera===device)camera=null;fail() }
            },handler)
        } catch(_:Exception) { opening=false;fail() }
    }
    /** Camera thread: at most five reads a second; the frame is always given back. */
    private fun frame(ir:ImageReader) {
        val image=runCatching { ir.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now=SystemClock.elapsedRealtime()
            if(!reading || now-lastRead<200)return
            lastRead=now
            val plane=image.planes[0];val w=image.width;val h=image.height
            if(luma.size!=w*h)luma=ByteArray(w*h)
            QrDecode.pack(plane.buffer,plane.rowStride,plane.pixelStride,w,h,luma)
            val text=QrDecode.read(luma,w,h) ?: return
            main.post { found(text) }
        } catch(_:Exception) { } finally { image.close() }
    }
    private fun found(text:String) {
        if(closed || !reading)return
        if(accept(text)) { reading=false;val to=done;done=null;close();to?.invoke(text);return }
        val now=SystemClock.elapsedRealtime()
        if(now-wrongAt>1500) { wrongAt=now;message.text=wrongText;main.postDelayed({ if(!closed && SystemClock.elapsedRealtime()-wrongAt>=1500)message.text="" },1600) }
    }
    /** The preview fills the screen without stretching: the sensor's landscape picture turned upright and cropped. */
    private fun fit() {
        val vw=texture.width.toFloat();val vh=texture.height.toFloat()
        if(vw<=0 || vh<=0)return
        @Suppress("DEPRECATION") val rotation=activity.windowManager.defaultDisplay.rotation
        val upright=(sensor+when(rotation) { Surface.ROTATION_90 -> 270;Surface.ROTATION_180 -> 180;Surface.ROTATION_270 -> 90;else -> 0 })%180!=0
        val bw=if(upright)previewH.toFloat() else previewW.toFloat();val bh=if(upright)previewW.toFloat() else previewH.toFloat()
        val scale=maxOf(vw/bw,vh/bh)
        texture.setTransform(Matrix().apply { setScale(bw*scale/vw,bh*scale/vh,vw/2,vh/2) })
    }
    private fun fail() { main.post { if(!closed)message.text=activity.getString(R.string.link_camera_failed) } }
    /** The camera closes on its own thread (closing it on Main held Main ~0.5 s), the thread ends after it. */
    /** Everything the camera thread holds is read and closed on that thread (its callbacks set it there; closing on Main held
     * Main ~0.5 s). The thread ends once no open is still on its way: a camera that opens later closes itself in onOpened. */
    private fun stopCamera() {
        val h=handler
        val stop={
            val s=session;val c=camera;val r=reader;val p=preview;val t=thread
            session=null;camera=null;reader=null;preview=null
            listOf<()->Unit>({ s?.close() },{ c?.close() },{ r?.close() },{ p?.release() }).forEach { try { it() } catch(_:Exception) { } }
            // An open still under way answers on this thread: it is kept until that answer (onOpened closes it), 10 s at most.
            if(c!=null || !opening) { thread=null;handler=null;t?.quitSafely() }
            else t?.let { th -> Handler(th.looper).postDelayed({ if(thread===th) { thread=null;handler=null };th.quitSafely() },10_000) }
            Unit
        }
        if(h==null || !h.post { stop() })stop()
    }
    @Volatile private var opening=false
    override fun close() {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post { close() };return }
        if(closed)return
        closed=true;reading=false
        val window=shown;shown=null;val to=done;done=null
        listOf<()->Unit>({ stopCamera() },{ window?.close() },{ activity.lifecycle.removeObserver(observer) },{ to?.invoke(null) })
            .forEach { try { it() } catch(_:Exception) { } }
        luma.fill(0)
    }

    companion object {
        fun show(activity:ComponentActivity,title:String,note:String,wrongText:String,accept:(String)->Boolean,done:(String?)->Unit):NativeQrScanner? {
            if(Looper.myLooper()!=Looper.getMainLooper() || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))return null
            val s=NativeQrScanner(activity,title,note,wrongText,accept,done)
            return try {
                activity.lifecycle.addObserver(s.observer)
                s.shown=com.skammessenger.history.NativeSecureWindow.of(activity).show(s.view) { s.close() }
                s.start();s
            } catch(_:Exception) { s.close();null }
        }
    }
}
