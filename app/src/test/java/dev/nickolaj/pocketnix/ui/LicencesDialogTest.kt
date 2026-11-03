package dev.nickolaj.pocketnix.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LicencesDialogTest {
    @Test
    fun aRowGivesItsFieldsAndTexts() {
        val notice = parseNotices("QEMU\t10.2.4\tGPL-2.0-only\thttps://www.qemu.org\tmodified\tlibqemu.so\tnative/qemu/COPYING,native/qemu/CHANGES.txt\n").single()
        assertEquals("QEMU", notice.name)
        assertEquals("10.2.4", notice.version)
        assertEquals("GPL-2.0-only", notice.licence)
        assertEquals("https://www.qemu.org", notice.upstream)
        assertEquals("modified", notice.carried)
        assertEquals(listOf("native/qemu/COPYING", "native/qemu/CHANGES.txt"), notice.texts)
    }

    @Test
    fun emptyFieldsStayEmpty() {
        val notice = parseNotices("wcwidth\t\tMIT\thttps://example.org\tin the terminal\t\ttexts/x\n").single()
        assertEquals("", notice.version)
        assertEquals(listOf("texts/x"), notice.texts)
    }

    @Test
    fun theSourceSitsAtTheReleasesFiles() {
        assertEquals(
            "https://github.com/nickolaj-jepsen/pocketnix/releases/download/v1.2.3/pocketnix-qemu-source-1.2.3.tar.gz",
            qemuSourceUrl("1.2.3")
        )
    }
}
