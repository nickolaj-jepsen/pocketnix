package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.KnobType

// Where a debug install's TCP agent setting lived before guest records. Left in place: an older APK still reads them.
private const val LEGACY_TCP_BACKEND = "tcpBackend"
private const val LEGACY_TCP_ADDRESS = "tcpAddress"
private const val LEGACY_TCP_DEFAULT = "10.0.2.2:9100"

/**
 * What a new guest list starts with on a debug install that had a TCP agent set
 * in [prefs], the `settings` file: its record, active if the setting was on.
 * An address kept with the setting off is still a record. Nothing on a release
 * build, which never read them.
 */
internal fun legacyTcpSeed(prefs: KnobPrefs, debug: Boolean): GuestStore.Seed {
    if (!debug) return GuestStore.Seed()
    val on = prefs.read(LEGACY_TCP_BACKEND, KnobType.BOOL) as Boolean? ?: false
    val address = prefs.read(LEGACY_TCP_ADDRESS, KnobType.STRING) as String?
    if (!on && address == null) return GuestStore.Seed()
    val (host, port) = GuestStore.tcpEndpoint(address ?: LEGACY_TCP_DEFAULT) ?: return GuestStore.Seed()
    val record = GuestStore.tcpRecord(host, port)
    return GuestStore.Seed(listOf(record), if (on) record.id else GuestRecord.LOCAL_ID)
}
