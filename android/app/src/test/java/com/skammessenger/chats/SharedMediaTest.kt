package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Test

/** A chat's shared media from its folded history (SharedMedia). */
class SharedMediaTest {
    private fun m(id:String,ts:Long,text:String?=null,media:String?=null,att:String?=null,name:String?=null,deleted:Boolean=false,notice:Boolean=false)=
        FoldedMessage(id,"S",ts,0,text,notice=notice,mediaKind=media,deleted=deleted,
            attachment=att?.let { ChatAttachment(it,"f$id","k","application/octet-stream",name,10,null,null) })

    @Test fun kindsNewestFirst() {
        val items=SharedMedia.items(listOf(m("1",1,media="photo"),m("2",2,att="file",name="план.pdf"),m("3",3,att="voice"),m("4",4,text="см. https://skam.app/x, и www.example.org.")),"Файл","Голосовое")
        assertEquals(listOf("link","link","voice","file","photo"),items.map { it.kind })
        assertEquals(listOf("https://skam.app/x","www.example.org"),items.filter { it.kind=="link" }.map { it.title })
        assertEquals("план.pdf",items.first { it.kind=="file" }.title)
        assertEquals("Голосовое",items.first { it.kind=="voice" }.title)
    }
    @Test fun deletedAndNoticesNever() =
        assertEquals(emptyList<SharedItem>(),SharedMedia.items(listOf(m("1",1,media="photo",deleted=true),m("2",2,text="https://a.b",notice=true))))
    @Test fun aPhotoWithALinkCountsForBoth() =
        assertEquals(listOf("photo","link"),SharedMedia.items(listOf(m("1",1,text="https://a.b",media="album"))).map { it.kind })
}
