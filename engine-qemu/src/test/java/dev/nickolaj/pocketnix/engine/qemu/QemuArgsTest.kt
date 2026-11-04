package dev.nickolaj.pocketnix.engine.qemu

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The real file's command lines. */
class QemuArgsTest {
    private val args = QemuArgs.load()
    private val values = mapOf(
        "dir" to "/data/run",
        "ramMib" to "1024",
        "ramFd" to "91",
        "smp" to "2",
        "firmware" to "/lib/edk2.so",
        "disk" to "/data/disk.img",
        "consoleFd" to "92",
        "qmpFd" to "93",
        "nic" to "none",
        "clockUsec" to "1700000000000000"
    )

    private fun List<String>.after(flag: String) = indices.filter { this[it] == flag }.map { this[it + 1] }

    @Test
    fun everyPlaceholderIsFilled() {
        for (line in args.qemu(values) + args.vsock(values)) assertFalse(line, '{' in line)
    }

    @Test
    fun guestRamIsTheInheritedDescriptor() {
        val q = args.qemu(values)
        assertTrue(q.after("-object").single().contains("mem-path=/proc/self/fd/91,share=on"))
        assertTrue(q.after("-object").single().contains("size=1024M"))
        assertTrue("memory-backend=mem" in q.after("-M").single())
    }

    @Test
    fun aGuestRebootEndsQemuForTheEngineToBootAgain() {
        assertEquals(listOf("reboot=shutdown"), args.qemu(values).after("-action"))
    }

    @Test
    fun theHelpersSocketsAreUnderTheRunDirectoryOrInherited() {
        val q = args.qemu(values)
        assertEquals(listOf("socket,id=con,fd=92", "socket,id=qmp,fd=93", "socket,id=vsock,path=/data/run/vhost.sock"), q.after("-chardev"))
        val v = args.vsock(values)
        assertEquals(listOf("/data/run/vhost.sock"), v.after("--socket"))
        assertEquals(listOf("/data/run/vm.vsock"), v.after("--uds-path"))
    }

    @Test
    fun noNetworkMeansNoNic() {
        assertEquals(listOf("none"), args.qemu(values).after("-nic"))
    }

    @Test
    fun theGuestsClockStartsAtTheLaunch() {
        assertTrue(" systemd.clock_usec=1700000000000000" in args.qemu(values).after("-smbios").single())
    }

    @Test
    fun theConsolesLoginWaitsForLoginsToOpen() {
        val credential = Regex("""systemd\.set_credential_binary=systemd\.unit-dropin\.serial-getty@hvc0\.service:(\S+)""").find(args.qemu(values).after("-smbios").single())
        val dropin = Base64.getDecoder().decode(checkNotNull(credential).groupValues[1]).decodeToString()
        assertTrue(dropin, "After=systemd-user-sessions.service\n" in dropin)
    }

    @Test
    fun theSlowDiskDoesntTimeOutTheBoot() {
        val extra = args.qemu(values).after("-smbios").single()
        assertTrue(extra, "io.systemd.boot.kernel-cmdline-extra=" in extra)
        assertTrue(extra, " rd.systemd.default_device_timeout_sec=" in extra)
    }

    @Test
    fun aMissingValueIsAnError() {
        assertThrows(IllegalArgumentException::class.java) { args.qemu(values - "disk") }
    }

    @Test
    fun aPlaceholderTakesTheFilesOwnValueAndTheLaunchWins() {
        val a = QemuArgs("""{"values":{"smp":1,"n":1},"qemu":["-a","{n}"],"vsock":[]}""")
        assertEquals(listOf("-a", "1"), a.qemu(emptyMap()))
        assertEquals(listOf("-a", "2"), a.qemu(mapOf("n" to "2")))
    }
}
