package dev.nickolaj.pocketnix.files

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.core.GUEST_CHANNEL
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.dirIn
import java.io.File
import java.util.UUID

/**
 * Saves through the file provider's copy fallback (agents without ranged
 * access) that couldn't reach the guest (the VM stopped, the link dropped):
 * kept in the guest's app storage and uploaded when its agent is back, rather
 * than lost; another guest never gets them.
 */
object PendingUploads {
    private const val TAG = "PendingUploads"
    private const val NOTIFICATION = 99_999

    private fun dir(context: Context, guest: GuestRecord) = File(guest.dirIn(context.filesDir), "pending-uploads").apply { mkdirs() }

    /** Keeps [copy] (moved, not copied) for a later upload to [path] in [guest]. */
    fun keep(context: Context, guest: GuestRecord, path: String, copy: File) {
        val id = UUID.randomUUID().toString()
        val kept = File(dir(context, guest), id)
        if (!copy.renameTo(kept)) copy.copyTo(kept, overwrite = true).also { copy.delete() }
        File(dir(context, guest), "$id.path").writeText(path)
        notify(context, GuestDocumentsProvider.docId(guest.id, path), "Couldn't save ${path.substringAfterLast('/')} in the guest", "Kept a copy; it's saved when the VM is back.")
    }

    /** Uploads what's pending for [guest], through its [files]; returns the files that have nothing left to save. Blocks. */
    fun retry(context: Context, guest: GuestRecord, files: GuestFiles): Set<String> {
        val saved = mutableSetOf<String>()
        val left = mutableSetOf<String>()
        for (target in dir(context, guest).listFiles { f -> f.name.endsWith(".path") }.orEmpty()) {
            val data = File(target.path.removeSuffix(".path"))
            val path = target.readText()
            try {
                data.inputStream().use { input -> files.write(path, data.length()).use { input.copyTo(it, GuestFiles.COPY_BUFFER) } }
                data.delete()
                target.delete()
                saved += path
            } catch (e: Exception) {
                Log.w(TAG, "upload $path: ${e.message}")
                left += path
            }
        }
        val done = saved - left
        // Null only in JVM tests.
        val manager: NotificationManager? = context.getSystemService(NotificationManager::class.java)
        for (path in done) manager?.cancel(GuestDocumentsProvider.docId(guest.id, path), NOTIFICATION)
        if (done.isNotEmpty()) notify(context, GuestDocumentsProvider.docId(guest.id, ""), "Saved ${done.size} file${if (done.size > 1) "s" else ""} in the guest", "Edits kept while the VM was away are in place now.")
        return done
    }

    /** Posts the file provider's save notice about [documentId], in place of its last. */
    fun notify(context: Context, documentId: String, title: String, text: String) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val n = Notification.Builder(context, GUEST_CHANNEL)
            .setSmallIcon(R.drawable.ic_pocketnix)
            .setContentTitle(title)
            .setContentText(text)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(documentId, NOTIFICATION, n)
    }
}
