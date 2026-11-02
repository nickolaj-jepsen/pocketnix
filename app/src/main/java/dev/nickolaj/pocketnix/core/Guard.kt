package dev.nickolaj.pocketnix.core

import android.util.Log

/**
 * Runs [block] and logs what it throws, returning [fallback] then. For the
 * main thread and callbacks Android runs, where an exception would kill the
 * process and so the VM.
 */
inline fun <T> guard(what: String, fallback: T, block: () -> T): T = try {
    block()
} catch (e: Exception) {
    Log.e("guard", "$what failed", e)
    fallback
}

inline fun guard(what: String, block: () -> Unit) = guard(what, Unit, block)
