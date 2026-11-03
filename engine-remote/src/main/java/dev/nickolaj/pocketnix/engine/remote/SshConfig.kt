package dev.nickolaj.pocketnix.engine.remote

import com.hierynomus.sshj.key.KeyAlgorithms
import com.hierynomus.sshj.transport.cipher.BlockCiphers
import com.hierynomus.sshj.transport.cipher.GcmCiphers
import com.hierynomus.sshj.transport.kex.ExtInfoClientFactory
import com.hierynomus.sshj.transport.mac.Macs
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.transport.cipher.Cipher
import net.schmizz.sshj.transport.kex.Curve25519SHA256
import net.schmizz.sshj.transport.kex.DHGexSHA256
import net.schmizz.sshj.transport.kex.ECDHNistP

/**
 * What the app offers a server, newest first. sshj's own order would land on
 * aes128-ctr with hmac-sha1 against OpenSSH, and its lists hold what the platform has
 * no provider for. Certificates aren't offered: a host is known by its pinned key.
 */
internal class SshConfig : DefaultConfig() {
    init {
        keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
    }

    override fun initKeyExchangeFactories() {
        setKeyExchangeFactories(
            Curve25519SHA256.Factory(),
            Curve25519SHA256.FactoryLibSsh(),
            ECDHNistP.Factory256(),
            ECDHNistP.Factory384(),
            ECDHNistP.Factory521(),
            DHGexSHA256.Factory(),
            ExtInfoClientFactory()
        )
    }

    override fun initKeyAlgorithms() {
        keyAlgorithms = listOf(
            KeyAlgorithms.EdDSA25519(),
            KeyAlgorithms.ECDSASHANistp256(),
            KeyAlgorithms.ECDSASHANistp384(),
            KeyAlgorithms.ECDSASHANistp521(),
            KeyAlgorithms.RSASHA512(),
            KeyAlgorithms.RSASHA256()
        )
    }

    override fun getDefaultCipherFactories(): MutableList<Factory.Named<Cipher>> = mutableListOf(
        GcmCiphers.AES256GCM(),
        GcmCiphers.AES128GCM(),
        BlockCiphers.AES256CTR(),
        BlockCiphers.AES128CTR()
    )

    override fun initMACFactories() {
        setMACFactories(Macs.HMACSHA2256Etm(), Macs.HMACSHA2512Etm(), Macs.HMACSHA2256(), Macs.HMACSHA2512())
    }
}
