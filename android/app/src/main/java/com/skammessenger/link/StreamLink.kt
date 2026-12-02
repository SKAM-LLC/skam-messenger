package com.skammessenger.link

import com.skammessenger.history.DeviceLink
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * One connection of SKAM's own channels (BLE L2CAP, a shared network's
 * TCP) - a byte stream that Nearby would otherwise wrap. Nearby gave each connection its own encryption and a UKEY2 token
 * the pair's proof is bound to (LinkProof); here the same comes from a one-time X25519 exchange at the start:
 *  - each side sends MAGIC and its one-time public key; the shared secret of the two gives two frame keys (one a
 *  direction) and the connection's [token] - the same on both phones, different on each half of a relay, so a pair's
 *  proof made over one connection never passes over another;
 *  - every frame after it is sealed (XChaCha20-Poly1305 on the phone) under its direction's key with a counter nonce, its
 *  length in front; a frame that does not open ends the connection.
 * What is inside the frames is LinkSession's own (HELLO, PROOF, ENVELOPE...), as over Nearby.
 */
internal class StreamLink private constructor(private val input:DataInputStream,private val output:DataOutputStream,
                                              private val crypto:DeviceLink.Crypto,private val sendKey:ByteArray,
                                              private val readKey:ByteArray,val token:ByteArray) {
    companion object {
        private val MAGIC=byteArrayOf('S'.code.toByte(),'K'.code.toByte(),'L'.code.toByte(),'1'.code.toByte())
        /** The largest frame either side takes (NearbyLink.BYTES_MAX and the seal's tag, with room). */
        const val FRAME_MAX=NearbyLink.BYTES_MAX+256
        private const val LABEL="skam-link-stream-v1"

        /** The start of a connection on [input]/[output]: both sides at once, the same code. Throws when the other side is
         * no SKAM phone of this version or its key gives no secret. */
        fun open(input:InputStream,output:OutputStream,crypto:DeviceLink.Crypto):StreamLink {
            val din=DataInputStream(input);val dout=DataOutputStream(output)
            val (pub,secret)=crypto.keypair()
            try {
                dout.write(MAGIC);dout.write(pub);dout.flush()
                val magic=ByteArray(4);din.readFully(magic)
                if(!magic.contentEquals(MAGIC))throw IOException("not a SKAM link")
                val theirs=ByteArray(32);din.readFully(theirs)
                if(theirs.contentEquals(pub))throw IOException("its own key came back")
                val shared=crypto.shared(secret,theirs) ?: throw IOException("no shared secret")
                try {
                    val mineFirst=compare(pub,theirs)<0
                    val lo=if(mineFirst)pub else theirs;val hi=if(mineFirst)theirs else pub
                    fun derive(what:String)=sha256(LABEL.toByteArray(Charsets.US_ASCII),byteArrayOf(0),what.toByteArray(Charsets.US_ASCII),
                        byteArrayOf(0),lo,hi,shared)
                    val loToHi=derive("lo>hi");val hiToLo=derive("hi>lo")
                    return StreamLink(din,dout,crypto,if(mineFirst)loToHi else hiToLo,if(mineFirst)hiToLo else loToHi,derive("token"))
                } finally { shared.fill(0) }
            } finally { secret.fill(0) }
        }
        private fun compare(a:ByteArray,b:ByteArray):Int {
            for(i in a.indices) { val d=(a[i].toInt() and 0xff)-(b[i].toInt() and 0xff);if(d!=0)return d }
            return 0
        }
        private fun sha256(vararg parts:ByteArray):ByteArray {
            val md=MessageDigest.getInstance("SHA-256");parts.forEach { md.update(it) };return md.digest()
        }
    }
    private var sent=0L
    private var read=0L
    private val sendLock=Any()
    private fun nonce(counter:Long):ByteArray {
        val n=ByteArray(crypto.nonceBytes)
        for(i in 0 until 8)n[n.size-1-i]=(counter ushr (8*i)).toByte()
        return n
    }
    /** [frame] sealed and written (any thread; one frame at a time). */
    fun send(frame:ByteArray) {
        require(frame.size<=FRAME_MAX)
        synchronized(sendLock) {
            val sealed=crypto.seal(sendKey,nonce(sent++),frame,ByteArray(0))
            output.writeInt(sealed.size);output.write(sealed);output.flush()
        }
    }
    /** The next frame, opened; blocks. Throws when the connection ends or a frame does not open. */
    fun receive():ByteArray {
        val n=input.readInt()
        if(n<16 || n>FRAME_MAX+64)throw IOException("bad frame length")
        val sealed=ByteArray(n);input.readFully(sealed)
        return crypto.open(readKey,nonce(read++),sealed,ByteArray(0)) ?: throw IOException("a frame did not open")
    }
    fun wipe() { sendKey.fill(0);readKey.fill(0) }
}
