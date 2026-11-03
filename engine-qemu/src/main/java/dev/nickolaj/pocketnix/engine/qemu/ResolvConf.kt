package dev.nickolaj.pocketnix.engine.qemu

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress

/** A resolv.conf naming [servers], IPv4 first, as slirp takes the first it can use. */
internal fun resolvConfText(servers: List<InetAddress>): String = servers.sortedBy { it !is Inet4Address }.joinToString("") { "nameserver ${it.hostAddress}\n" }

/**
 * Keeps [file] on the phone's default network's resolvers, for slirp
 * (`$SLIRP_RESOLV_CONF`), which stats it about once a second: each write
 * replaces the file whole.
 */
internal class ResolvConf(context: Context, private val file: File) : ConnectivityManager.NetworkCallback() {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    /** Writes the file as of now and follows the network until [stop]. */
    fun start() {
        write(connectivity.getLinkProperties(connectivity.activeNetwork)?.dnsServers.orEmpty())
        connectivity.registerDefaultNetworkCallback(this)
    }

    fun stop() {
        runCatching { connectivity.unregisterNetworkCallback(this) }
    }

    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = write(properties.dnsServers)

    private fun write(servers: List<InetAddress>) {
        try {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(resolvConfText(servers))
            if (!tmp.renameTo(file)) throw IOException("rename to ${file.name} failed")
        } catch (e: IOException) {
            Log.w(TAG, "guest DNS stays as it was: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "QemuEngine"
    }
}
