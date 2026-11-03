package dev.nickolaj.pocketnix.engine.qemu

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class ResolvConfTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun itNamesEachServerIpv4First() {
        assertEquals("nameserver 10.0.0.1\nnameserver 2001:4860:4860:0:0:0:0:8888\n", resolvConfText(listOf(ip("2001:4860:4860::8888"), ip("10.0.0.1"))))
    }

    @Test
    fun noServersIsAnEmptyFile() {
        assertEquals("", resolvConfText(emptyList()))
    }
}
