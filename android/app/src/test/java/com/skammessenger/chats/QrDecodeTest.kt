package com.skammessenger.chats

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The QR transfer's code as the scanner reads it from a camera's brightness plane: dark on light (the new phone's white
 * card), light on dark, off-centre, and a plane with padded rows. */
class QrDecodeTest {
    private val text="skam-link:1:"+"A".repeat(22)+":"+"B".repeat(43)
    /** [text] drawn into a [w] x [h] plane at ([x], [y]), [scale] pixels a module. */
    private fun plane(w:Int,h:Int,x:Int,y:Int,scale:Int,dark:Byte=0,light:Byte=-1,ground:Byte=light):ByteArray {
        val m=QRCodeWriter().encode(text,BarcodeFormat.QR_CODE,0,0,mapOf(EncodeHintType.MARGIN to 2))
        val out=ByteArray(w*h) { ground }
        for(my in 0 until m.height) for(mx in 0 until m.width) {
            val v=if(m[mx,my])dark else light
            for(dy in 0 until scale) for(dx in 0 until scale) { val px=x+mx*scale+dx;val py=y+my*scale+dy;if(px in 0 until w && py in 0 until h)out[py*w+px]=v }
        }
        return out
    }
    @Test fun readsTheCode() = assertEquals(text,QrDecode.read(plane(640,480,150,60,6),640,480))
    @Test fun readsALightCodeOnADarkScreen() = assertEquals(text,QrDecode.read(plane(640,480,100,40,6,dark=-1,light=0,ground=0),640,480))
    @Test fun readsOffCentre() = assertEquals(text,QrDecode.read(plane(1280,720,900,300,5,ground=60),1280,720))
    @Test fun nothingInAnEmptyFrame() = assertNull(QrDecode.read(ByteArray(640*480) { 90 },640,480))
    @Test fun aShortPlaneIsNoFrame() = assertNull(QrDecode.read(ByteArray(10),640,480))
    @Test fun packsPaddedRows() {
        val w=320;val h=240;val stride=352
        val packed=plane(w,h,40,20,4)
        val padded=java.nio.ByteBuffer.allocate(stride*h)
        for(r in 0 until h) { padded.position(r*stride);padded.put(packed,r*w,w) }
        val out=ByteArray(w*h)
        QrDecode.pack(padded,stride,1,w,h,out)
        assertEquals(text,QrDecode.read(out,w,h))
    }
}
