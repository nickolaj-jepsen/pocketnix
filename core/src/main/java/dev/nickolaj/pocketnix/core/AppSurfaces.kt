package dev.nickolaj.pocketnix.core

import android.content.Context
import android.content.Intent

/** The notification channel of what the VM is doing: running, or being set up. */
const val VM_CHANNEL = "vm"

/** The notification channel of the guest's notifications of normal urgency, and the app's own notices for the guest. */
const val GUEST_CHANNEL = "guest"

/** The main activity's class, out of a feature module's reach; a component name doesn't change. */
const val MAIN_ACTIVITY = "dev.nickolaj.pocketnix.MainActivity"

/** An explicit intent for the app's main screen. */
fun Context.mainActivityIntent(): Intent = Intent().setClassName(this, MAIN_ACTIVITY)

/** On an intent for the main screen that a notification sends: when it brings the app forward, Back leaves the app again. */
const val EXTRA_NOTICE = "dev.nickolaj.pocketnix.extra.NOTICE"

/** [mainActivityIntent] for a notification. The identifier keeps its PendingIntent apart from one without the extra, which Android would give back. */
fun Context.mainActivityNotice(): Intent = mainActivityIntent().putExtra(EXTRA_NOTICE, true).setIdentifier("notice")
