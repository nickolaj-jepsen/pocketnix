package dev.nickolaj.pocketnix.files

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.PROBLEM_CHANNEL
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.dirIn
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.mainActivityNotice
import dev.nickolaj.pocketnix.core.peerText
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Saves through the file provider's copy fallback (agents without ranged
 * access) that couldn't reach the guest (the VM stopped, the link dropped):
 * kept in the guest's app storage and uploaded when its agent is back, rather
 * than lost; another guest never gets them. With it the file provider's word on
 * a save that failed, one notice for each file.
 */
object PendingUploads {
    private const val TAG = "PendingUploads"
    private const val NOTIFICATION = 99_999

    // Beside each copy, a file that says where it goes.
    private const val PATH = ".path"

    private val locks = ConcurrentHashMap<String, Any>()

    private fun dir(context: Context, guest: GuestRecord) = File(guest.dirIn(context.filesDir), "pending-uploads")

    /** What's kept for [guest], by the file with its path, the oldest first. One from before they had numbers goes by its date. */
    private fun kept(context: Context, guest: GuestRecord): List<File> = dir(context, guest).listFiles { f -> f.name.endsWith(PATH) }.orEmpty().sortedWith(compareBy(::number, File::lastModified))

    private fun number(kept: File): Long = kept.name.substringBefore('_', "").toLongOrNull() ?: 0

    private fun copyOf(kept: File) = File(kept.path.removeSuffix(PATH))

    private fun pathOf(kept: File): String? = runCatching { kept.readText() }.getOrNull()

    private fun kept(context: Context, guest: GuestRecord, path: String): List<File> = kept(context, guest).filter { pathOf(it) == path }

    /** Uploads to [path] in [guest] go one at a time: an older save that landed after a newer one would replace it. */
    private fun <T> alone(guest: GuestRecord, path: String, block: () -> T): T = synchronized(locks.computeIfAbsent(GuestDocumentsProvider.docId(guest.id, path)) { Any() }, block)

    /** Keeps [copy] (moved, not copied) for a later upload to [path] in [guest]. */
    fun keep(context: Context, guest: GuestRecord, path: String, copy: File) = alone(guest, path) {
        val dir = dir(context, guest).apply { mkdirs() }
        val id = "${(kept(context, guest).lastOrNull()?.let(::number) ?: 0) + 1}_${UUID.randomUUID()}"
        val kept = File(dir, id)
        if (!copy.renameTo(kept)) copy.copyTo(kept, overwrite = true).also { copy.delete() }
        File(dir, "$id$PATH").writeText(path)
        notify(context, guest, path, "${nameOf(path)} isn't saved on ${guest.name} yet", "pocketnix keeps your copy and saves it when ${guest.name} is back.")
    }

    /**
     * Uploads what's pending for [guest], through its [files]; returns the files it saved. Each copy is a whole file,
     * so only the newest goes up, and the older ones go once the machine has it. Blocks.
     */
    fun retry(context: Context, guest: GuestRecord, files: GuestFiles): Set<String> {
        val saved = kept(context, guest).mapNotNull(::pathOf).toSet().filterTo(mutableSetOf()) { path ->
            alone(guest, path) {
                val copies = kept(context, guest, path)
                // An entry without its copy is one that was saved as the app died.
                val newest = copies.map(::copyOf).lastOrNull(File::exists)
                try {
                    newest?.inputStream()?.use { input -> files.write(path, newest.length()).use { input.copyTo(it, GuestFiles.COPY_BUFFER) } }
                    forget(context, guest, path, copies)
                    newest != null
                } catch (e: Exception) {
                    Log.w(TAG, "upload $path: ${e.message}")
                    false
                }
            }
        }
        if (saved.isNotEmpty()) notify(context, guest, "", "Saved ${saved.size} file${if (saved.size > 1) "s" else ""} on ${guest.name}", "The copies pocketnix kept are in place.")
        return saved
    }

    /** Has [upload] save [path] in [guest], or throw: copies kept from before would undo that, and a notice of a failed save is no longer true. */
    fun save(context: Context, guest: GuestRecord, path: String, upload: () -> Unit) = alone(guest, path) {
        upload()
        guard("dropping what was kept of a saved file") { forget(context, guest, path, kept(context, guest, path)) }
    }

    /** The oldest of [copies] first: if the app dies in between, what's left is the newest. */
    private fun forget(context: Context, guest: GuestRecord, path: String, copies: List<File>) {
        for (kept in copies) {
            copyOf(kept).delete()
            kept.delete()
        }
        withdraw(context, guest, path)
    }

    /** Says that a save of [path] in [guest] failed and that nothing kept it. */
    fun lost(context: Context, guest: GuestRecord, path: String) = notify(context, guest, path, "${nameOf(path)} wasn't saved on ${guest.name}", "The changes are lost. Save again from the app you edited in.")

    private fun nameOf(path: String) = peerText(path.substringAfterLast('/'))

    private fun withdraw(context: Context, guest: GuestRecord, path: String) {
        // Null only in JVM tests.
        val manager: NotificationManager? = context.getSystemService(NotificationManager::class.java)
        manager?.cancel(GuestDocumentsProvider.docId(guest.id, path), NOTIFICATION)
    }

    /** Posts a notice about [path] in [guest], in place of its last. */
    private fun notify(context: Context, guest: GuestRecord, path: String, title: String, text: String) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val n = Notification.Builder(context, PROBLEM_CHANNEL)
            .setSmallIcon(R.drawable.ic_pocketnix)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(context, 0, context.mainActivityNotice(), PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(GuestDocumentsProvider.docId(guest.id, path), NOTIFICATION, n)
    }
}
