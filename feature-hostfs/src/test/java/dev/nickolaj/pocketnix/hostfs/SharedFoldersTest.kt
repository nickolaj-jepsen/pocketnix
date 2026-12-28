package dev.nickolaj.pocketnix.hostfs

import android.content.Context
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedFoldersTest {
    private val context = FakeContext(File("unused"))
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null)

    private fun folders(reading: Set<String>): SharedFolders {
        val list = """[{"name":"Books","uri":"content://tree/books","writable":true},{"name":"Music","uri":"content://tree/music","writable":true}]"""
        context.getSharedPreferences(desk.prefsName(SharedFolders.PREFS), Context.MODE_PRIVATE).edit().putString("folders", list).apply()
        return SharedFolders(
            context,
            { desk },
            { listOf(desk) },
            object : UriGrants {
                override fun release(uri: String) = error("nothing goes")
                override fun readOnly(uri: String) = uri in reading
            }
        )
    }

    /** Whatever the list has kept, the host isn't told it may write where Android refuses it. */
    @Test
    fun aFolderAndroidGaveForReadingAloneIsntWritable() {
        val store = folders(reading = setOf("content://tree/books"))
        val (books, music) = listOf("Books", "Music").map { name -> store.folders.value.single { it.name == name } }
        assertFalse(books.writable)
        assertTrue(store.readOnly(books))
        assertTrue(music.writable)
        assertFalse(store.readOnly(music))
        assertEquals("content://tree/books", books.uri)
    }
}
