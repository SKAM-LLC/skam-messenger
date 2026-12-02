package com.skammessenger.chats

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** A camera frame's brightness plane ([y]: [width] x [height], one byte a pixel, rows packed) read as a QR code with ZXing;
 * null when none is there. Pure (JVM-tested); the frames come from NativeQrScanner. A code at any angle reads the same, so
 * the sensor's own orientation needs no turn. */
internal object QrDecode {
    private val hints=mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),DecodeHintType.CHARACTER_SET to "UTF-8")
    fun read(y:ByteArray,width:Int,height:Int):String? {
        if(width<=0 || height<=0 || y.size<width*height)return null
        val source=PlanarYUVLuminanceSource(y,width,height,0,0,width,height,false)
        val reader=QRCodeReader()
        return try { reader.decode(BinaryBitmap(HybridBinarizer(source)),hints).text }
        catch(_:com.google.zxing.ReaderException) {
            // A code shown on a dark screen with light modules reads inverted.
            try { reader.reset();reader.decode(BinaryBitmap(HybridBinarizer(source.invert())),hints).text } catch(_:com.google.zxing.ReaderException) { null }
        } finally { reader.reset() }
    }
    /** The brightness rows of a camera plane ([rowStride] may be wider than [width]) packed into [out] (width x height). */
    fun pack(plane:java.nio.ByteBuffer,rowStride:Int,pixelStride:Int,width:Int,height:Int,out:ByteArray) {
        require(out.size>=width*height)
        if(pixelStride==1 && rowStride==width) { plane.rewind();plane.get(out,0,width*height);return }
        val row=ByteArray(rowStride)
        for(r in 0 until height) {
            plane.position(r*rowStride)
            val take=minOf(rowStride,plane.remaining());plane.get(row,0,take)
            if(pixelStride==1)System.arraycopy(row,0,out,r*width,minOf(width,take))
            else for(c in 0 until width) { val i=c*pixelStride;if(i<take)out[r*width+c]=row[i] }
        }
    }
}
