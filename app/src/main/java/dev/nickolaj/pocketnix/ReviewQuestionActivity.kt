package dev.nickolaj.pocketnix

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.nickolaj.pocketnix.core.Helper
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.notify.GuestNotification

/**
 * A guest's question in full, as even an expanded notification may cut it, and all of its choices. Closed without one,
 * it leaves the question open.
 */
class ReviewQuestionActivity :
    Activity(),
    Helper {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val guest = intent.getStringExtra(GUEST) ?: return finish()
        val id = intent.getLongExtra(ID, 0)
        val machine = intent.getStringExtra(MACHINE)
        val dialog = AlertDialog.Builder(this)
            .setView(R.layout.review_question)
            .setNegativeButton("Not now", null)
            .setOnDismissListener { finish() }
            .show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
            isAllCaps = false
            // Else a keyboard's Enter takes the first choice.
            isFocusedByDefault = true
        }

        val title = intent.getStringExtra(TITLE).orEmpty()
        val body = intent.getStringExtra(BODY).orEmpty()
        dialog.findViewById<TextView>(R.id.question_title).text = title.ifEmpty { body }
        dialog.findViewById<TextView>(R.id.question_machine).text = machine
        dialog.findViewById<TextView>(R.id.question_body).apply {
            text = body
            if (title.isEmpty()) visibility = View.GONE
            if (intent.getBooleanExtra(COMMAND, false)) typeface = Typeface.MONOSPACE
        }
        val choices = dialog.findViewById<LinearLayout>(R.id.question_choices)
        val labels = intent.getStringArrayExtra(LABELS).orEmpty()
        for ((key, label) in intent.getStringArrayExtra(KEYS).orEmpty().zip(labels)) {
            val button = Button(dialog.context)
            button.text = label
            button.isAllCaps = false
            button.setOnClickListener {
                guard("answering a question") { GuestNotificationReceiver.choose(this, guest, id, key) }
                dialog.dismiss()
            }
            choices.addView(button)
        }
    }

    companion object {
        private const val GUEST = "guest"
        private const val ID = "id"
        private const val MACHINE = "machine"
        private const val TITLE = "title"
        private const val BODY = "body"
        private const val COMMAND = "command"
        private const val KEYS = "keys"
        private const val LABELS = "labels"

        /** Shows [question] of [guest], which Hosts calls [machine]. */
        fun intent(context: Context, guest: String, machine: String, question: GuestNotification): Intent {
            val choices = GuestNotifications.choices(question)
            return Intent(context, ReviewQuestionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(GUEST, guest)
                .putExtra(ID, question.id)
                .putExtra(MACHINE, machine)
                .putExtra(TITLE, question.title)
                .putExtra(BODY, question.body)
                // What a choice needs the unlock for is what would run.
                .putExtra(COMMAND, question.auth.isNotEmpty())
                .putExtra(KEYS, choices.map { it.first }.toTypedArray())
                .putExtra(LABELS, choices.map { it.second }.toTypedArray())
        }
    }
}
