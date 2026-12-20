package dev.nickolaj.pocketnix.core

import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Runs [block] and logs what it throws, returning [fallback] then. For the
 * main thread and callbacks Android runs, where an exception would kill the
 * process and so the VM: an [Error] too, as a missing native library or a
 * class R8 removed kills it the same.
 */
inline fun <T> guard(what: String, fallback: T, block: () -> T): T = try {
    block()
} catch (e: Throwable) {
    Log.e("guard", "$what failed", e)
    fallback
}

inline fun guard(what: String, block: () -> Unit) = guard(what, Unit, block)

/** Like [runCatching], but rethrows [CancellationException] so structured concurrency holds. */
inline fun <T> runSuspendCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
