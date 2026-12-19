package dev.nickolaj.pocketnix

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import dev.nickolaj.pocketnix.core.Helper
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.notify.GuestNotification

/** Even an expanded notification may cut the command. Confirm against the whole, scrollable question. */
class ReviewQuestionActivity :
    Activity(),
    Helper {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val message = intent.getStringExtra(MESSAGE) ?: return finish()
        val choice = intent.getStringExtra(CHOICE) ?: return finish()
        val reply = intent.getParcelableExtra(REPLY, PendingIntent::class.java) ?: return finish()
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(choice) { _, _ -> guard("answering a question") { reply.send() } }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { finish() }
            .show()
    }

    companion object {
        private const val MESSAGE = "message"
        private const val CHOICE = "choice"
        private const val REPLY = "reply"

        fun intent(context: Context, machine: String, question: GuestNotification, choice: String, reply: PendingIntent): Intent = Intent(context, ReviewQuestionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(MESSAGE, "$machine\n\n${question.title}\n\n${question.body}")
            .putExtra(CHOICE, choice)
            .putExtra(REPLY, reply)
    }
}
