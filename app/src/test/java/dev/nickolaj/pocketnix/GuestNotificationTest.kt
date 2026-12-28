package dev.nickolaj.pocketnix

import android.content.Intent
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.notify.GuestNotification
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class GuestNotificationTest {
    @Test
    fun parsesTheAgentsNotifyEvent() {
        // As go/internal/agent sends it.
        val n = GuestNotification.parse(
            JSONObject(
                """{"type":"notify","title":"build","body":"done","notification":7,"appName":"make","urgency":"critical",
                "actions":[{"key":"default","label":"Open"},{"key":"ok","label":"OK"}]}"""
            )
        )!!
        assertEquals(7L, n.id)
        assertEquals(listOf("ok" to "OK"), n.buttons)
        assertTrue(n.hasDefault)
        assertEquals(GuestNotifications.CHANNEL_CRITICAL, GuestNotifications.channel(n))
    }

    /** Blocked for one channel or for the whole app, all it takes is that Android shows them again. */
    @Test
    fun anUnseenQuestionIsForgottenOnceItsNotificationsAreOn() {
        val blocked = mutableSetOf(GuestNotifications.CHANNEL)
        val files = Files.createTempDirectory("unseen").toFile()
        val notifications = GuestNotifications(FakeContext(files), GuestStore(files, "avf")) { it !in blocked }
        val question = GuestNotification.parse(JSONObject("""{"type":"notify","body":"b","notification":7,"actions":[{"key":"yes","label":"Yes"}]}"""))!!
        assertFalse(notifications.post("desk", question, ask = true))
        notifications.lookAgain()
        assertEquals("still off", "desk", notifications.unseen.value)
        blocked.clear()
        notifications.lookAgain()
        assertNull(notifications.unseen.value)

        blocked += GuestNotifications.CHANNEL
        notifications.post("desk", question, ask = true)
        assertEquals("off once more", "desk", notifications.unseen.value)
        files.deleteRecursively()
    }

    @Test
    fun parsesWhichActionsNeedTheUnlock() {
        val n = GuestNotification.parse(
            JSONObject("""{"type":"notify","title":"t","notification":7,"actions":[{"key":"allow","label":"Allow","auth":true},{"key":"deny","label":"Deny"}]}""")
        )!!
        assertEquals(setOf("allow"), n.auth)
        assertEquals(listOf("allow", "deny"), n.buttons.map { it.first })
    }

    @Test
    fun aQuestionsChoicesKeepTheirOrderAndOneWithoutALabelShowsItsKey() {
        val n = GuestNotification.parse(
            JSONObject("""{"type":"notify","body":"b","notification":7,"actions":[{"key":"later","label":"Later"},{"key":"allow","label":"Allow","auth":true},{"key":"deny"}]}""")
        )!!
        assertEquals(listOf("later" to "Later", "allow" to "Allow", "deny" to "deny"), GuestNotifications.choices(n))
    }

    /** A machine must not be able to hide or turn round part of what it asks for. */
    @Test
    fun aGuestsTextIsCleanedButNotCut() {
        val n = GuestNotification.parse(
            JSONObject().put("notification", 7).put("title", "Run\u202E it?").put("body", "if x:\n\trm a\u200B.b\n" + "y".repeat(5000)).put("appName", "a\nb")
                .put("actions", JSONArray().put(JSONObject().put("key", "o\u200Bk").put("label", "O\u202EK")))
        )!!
        assertEquals("Run it?", n.title)
        assertEquals("its lines and indents stay", "if x:\n rm a.b\n" + "y".repeat(5000), n.body)
        assertEquals("ab", n.appName)
        assertEquals("the key goes back as it came", listOf("o\u200Bk" to "OK"), n.buttons)
    }

    @Test
    fun aNotificationWithoutAnIdIsTheOldKind() {
        assertNull(GuestNotification.parse(JSONObject("""{"type":"notify","title":"t","body":"b"}""")))
    }

    @Test
    fun urgencyPicksTheChannel() {
        fun channel(urgency: String?) = GuestNotification.parse(
            JSONObject().put("notification", 1).put("body", "b").apply { if (urgency != null) put("urgency", urgency) }
        )!!.let(GuestNotifications::channel)
        assertEquals(GuestNotifications.CHANNEL_LOW, channel("low"))
        assertEquals(GuestNotifications.CHANNEL, channel("normal"))
        assertEquals(GuestNotifications.CHANNEL, channel(null))
        assertEquals(GuestNotifications.CHANNEL_CRITICAL, channel("critical"))
    }

    @Test
    fun anActionThatNeedsTheUnlockKeepsANotificationFromPoppingUp() {
        fun channel(auth: Boolean) = GuestNotification.parse(
            JSONObject("""{"type":"notify","title":"t","body":"b","notification":7,"urgency":"critical","actions":[{"key":"allow","label":"Allow","auth":$auth}]}""")
        )!!.let(GuestNotifications::channel)
        assertEquals(GuestNotifications.CHANNEL_PERMISSION, channel(true))
        assertEquals(GuestNotifications.CHANNEL_CRITICAL, channel(false))
    }

    @Test
    fun guestIdsMapToDistinctStableAndroidIds() {
        fun androidId(id: Long) = GuestNotification.parse(JSONObject().put("notification", id).put("body", "b"))!!.androidId
        assertEquals(androidId(5), androidId(5))
        // Past Int.MAX_VALUE, a uint32 still gets its own id.
        assertNotEquals(androidId(1), androidId(0xFFFF_FFFFL))
        assertNotEquals(androidId(0x7FFF_FFFFL), androidId(0x8000_0000L))
    }

    @Test
    fun aRemotesNotificationsHaveATagOfTheirOwnAndTheLocalGuestsKeepsTheCliOne() {
        assertEquals("guest", GuestNotifications.tag(GuestRecord.LOCAL_ID))
        assertNotEquals(GuestNotifications.tag("desk"), GuestNotifications.tag("laptop"))
        assertNotEquals(GuestNotifications.tag(GuestRecord.LOCAL_ID), GuestNotifications.tag("desk"))
    }

    @Test
    fun onlyTheAliasIsATap() {
        assertTrue(GuestNotifications.isNotificationTap(GuestNotifications.TAP_ALIAS, 0))
        assertFalse("any app can start the exported activity", GuestNotifications.isNotificationTap("dev.nickolaj.pocketnix.MainActivity", 0))
        assertFalse(GuestNotifications.isNotificationTap(null, 0))
        assertFalse("Recents' replay", GuestNotifications.isNotificationTap(GuestNotifications.TAP_ALIAS, Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
    }

    @Test
    fun aPermissionReviewIsPrivateAndNotReplayed() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val activities = manifest.getElementsByTagName("activity")
        val review = (0 until activities.length).map { activities.item(it) as Element }.single { it.getAttribute("android:name") == ".ReviewQuestionActivity" }
        assertEquals("false", review.getAttribute("android:exported"))
        assertEquals("true", review.getAttribute("android:noHistory"))
        assertEquals("true", review.getAttribute("android:excludeFromRecents"))
        assertEquals("its choices need the unlock", "", review.getAttribute("android:showWhenLocked"))
    }

    @Test
    fun noOtherAppCanStartTheAlias() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val aliases = manifest.getElementsByTagName("activity-alias")
        val tap = (0 until aliases.length).map { aliases.item(it) as Element }.single { it.getAttribute("android:name") == "." + GuestNotifications.TAP_ALIAS.substringAfterLast('.') }
        assertEquals("false", tap.getAttribute("android:exported"))
        assertEquals(".MainActivity", tap.getAttribute("android:targetActivity"))
    }
}
