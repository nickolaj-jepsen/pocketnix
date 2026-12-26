package dev.nickolaj.pocketnix.gui

import android.os.Binder
import android.os.IBinder
import android.view.View
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellTaskTest {
    /** A window's topmost view; a menu's is [over] its activity's. */
    private class Window(private val over: Window? = null) : View(null) {
        private val token = Binder()
        var keys = false

        override fun hasWindowFocus() = keys
        override fun getWindowToken(): IBinder = token
        override fun getApplicationWindowToken(): IBinder = over?.token ?: token
    }

    private val shell = Window()
    private val menu = Window(over = shell)
    private val monitor = Window()
    private val poppedOut = Window()

    private fun shellHasKeys(where: Window?): Boolean {
        val all = listOf(shell, menu, monitor, poppedOut)
        for (w in all) w.keys = w === where
        return hasKeys(shell, all)
    }

    @Test
    fun theShellHasTheKeysInItsMenuToo() {
        assertTrue(shellHasKeys(shell))
        assertTrue(shellHasKeys(menu))
    }

    @Test
    fun aWindowOfAnotherTaskOrOnTheMonitorLeavesTheShellWithoutThem() {
        assertFalse(shellHasKeys(null))
        assertFalse(shellHasKeys(monitor))
        assertFalse(shellHasKeys(poppedOut))
    }
}
