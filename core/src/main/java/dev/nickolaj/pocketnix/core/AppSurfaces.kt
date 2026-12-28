package dev.nickolaj.pocketnix.core

import android.content.Context
import android.content.Intent
import android.net.Uri

/** The notification channel of what runs and is connected, and of the VM's setup. */
const val VM_CHANNEL = "vm"

/** The notification channel of a guest's notifications of normal urgency, and of what else it asks of the phone. */
const val GUEST_CHANNEL = "guest"

/** The notification channel of what the app itself couldn't do, or lost. */
const val PROBLEM_CHANNEL = "app-alerts"

/** The main activity's class, out of a feature module's reach; a component name doesn't change. */
const val MAIN_ACTIVITY = "dev.nickolaj.pocketnix.MainActivity"

/** An explicit intent for the app's main screen. */
fun Context.mainActivityIntent(): Intent = Intent().setClassName(this, MAIN_ACTIVITY)

/** On an intent for the main screen that a notification sends: when it brings the app forward, Back leaves the app again. */
const val EXTRA_NOTICE = "dev.nickolaj.pocketnix.extra.NOTICE"

/** Names [guest] as an intent's data: PendingIntents that differ only in their extras are one. */
fun guestUri(guest: String): Uri = Uri.fromParts("pocketnix-guest", guest, null)

/** [mainActivityIntent] for a notification. The identifier keeps its PendingIntent apart from one without the extra, which Android would give back. */
fun Context.mainActivityNotice(): Intent = mainActivityIntent().putExtra(EXTRA_NOTICE, true).setIdentifier("notice")
