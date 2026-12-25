package dev.nickolaj.pocketnix.ui.shell

import android.content.Intent
import dev.nickolaj.pocketnix.core.GUEST_WINDOW_LINK
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind

/** The window of guest [host] that a notification link names; null when it names none. Any app can send one. */
fun windowLink(extra: String?, host: String): WindowKey? = extra?.takeIf { it.length <= MAX_LENGTH && GUEST_WINDOW_LINK.matches(it) }?.let { WindowKey(host, WindowKind.WINDOW, it) }

private const val MAX_LENGTH = 200

/** Whether an activity's intent is news, and not one that comes again: with a [restored] activity, or with its card in Recents. */
fun isFresh(restored: Boolean, flags: Int): Boolean = !restored && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
