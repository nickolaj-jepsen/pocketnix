package dev.nickolaj.pocketnix.managed

import com.sun.net.httpserver.HttpServer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Plan
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [ManagedFeature] rebuilds, updates and syncs a managed guest through the attached agent. */
class ManagedFeatureTest {
    @get:Rule val tmp = TemporaryFolder()

    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()

    @After
    fun tearDown() {
        harness.close()
        agents.forEach { it.close() }
    }

    private class Store(
        override var selections: Selections? = null,
        override var rebuildPending: Boolean = false,
        override var packages: Set<String> = emptySet()
    ) : ManagedStore {
        override fun restore(o: JSONObject) = error("nothing to restore here")
    }

    private open class NoPhone(override val disk: File = File("/nonexistent/disk.img")) : ManagedPhone {
        override val packageDir = File("/nonexistent/packages")
        override fun grow(part: File): Unit = error("no setup here")
        override fun putInPlace(part: File, check: () -> Unit): Unit = error("no setup here")
        override fun keepAlive() {}
        override fun diskAllocated() = 0L
        override fun freeGb() = 0
    }

    private val releaseUrl = Knob("releaseUrl", KnobType.STRING, "", Visibility.Always, KnobScope.LIVE, perGuest = false)

    /**
     * A managed guest's control stream: it answers selections as changed
     * when they are, and runs each updater request as go/internal/agent's
     * Updater does, pushing its busy state and then idle. It starts with
     * [has] written; a check finds [plan]'s update; an apply stops short of
     * building what that has unless allowed to, and else waits for [applying]
     * before it ends, as a package does for [adding], after stopping short of
     * [compiles] likewise; [busy] holds it busy until [becomeIdle].
     */
    private class Guest(private val plan: Plan?, has: Selections? = null, private val busy: Boolean = false) {
        val requests = LinkedBlockingQueue<JSONObject>()
        val applying = CountDownLatch(1)
        val adding = CountDownLatch(1)
        private var op = 0
        private var available: String? = null
        private var written: String? = has?.toJson()?.let(::key)
        private var packages = emptyList<String>()

        /** Why it writes no selections, or null. */
        @Volatile var refuses: String? = null

        /** Why its checks fail, or null. */
        @Volatile var offline: String? = null

        /** What adding any package compiles. */
        @Volatile var compiles: List<String> = emptyList()

        /** Why it removes no package, or null. */
        @Volatile var holds: String? = null

        /** What its answer to selections waits for, or null. */
        @Volatile var answering: CountDownLatch? = null

        @Volatile private var conn: FakeConn? = null

        fun becomeIdle() = conn!!.send(updates("idle"))

        fun next(): JSONObject? = requests.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)

        private fun updates(state: String, log: List<String> = emptyList()) = JSONObject()
            .put("type", Wire.TYPE_UPDATES)
            .put("sources", JSONArray(listOf("local")))
            .put("state", state)
            .put("op", op)
            .put("current", "/nix/store/a-system")
            .put("log", JSONArray(log))
            .put("packages", JSONArray(packages))
            .apply {
                available?.let { put("available", it) }
                if (available != null && plan != null) put("plan", JSONObject().put("download", plan.download).put("builds", JSONArray(plan.builds)))
            }

        // Selections as one string, whatever the order of their keys.
        private fun key(sel: JSONObject): String {
            val on = sel.getJSONObject("services")
            return "${sel.getString("user")} ${on.keys().asSequence().filter(on::getBoolean).sorted().toList()} ${sel.optInt("keepGenerations")}"
        }

        private fun stoppedShort(of: JSONArray) = updates("idle").put("error", "would build on the phone: $of").put("blocked", JSONObject().put("download", 0).put("builds", of))

        private fun ack(req: JSONObject) = JSONObject().put("type", req.getString("type")).put("id", req.getInt("id"))

        fun serve(c: FakeConn) {
            c.send(JSONObject().put("type", Wire.TYPE_CONFIG).put("hostname", "phone").put("managed", JSONObject().put("flake", "/etc/pocketnix")))
            conn = c
            c.send(updates(if (busy) "switching" else "idle"))
            while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") == Wire.TYPE_PING) continue
                requests.put(req)
                when (req.getString("type")) {
                    Wire.TYPE_SELECTIONS -> if (refuses != null) {
                        c.send(ack(req).put("type", Wire.TYPE_ERROR).put("message", refuses))
                    } else {
                        val sel = key(req.getJSONObject("selections"))
                        val changed = written != sel
                        written = sel
                        answering?.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        c.send(ack(req).put("changed", changed))
                    }

                    Wire.TYPE_UPDATE_CHECK -> {
                        op++
                        c.send(updates("checking"))
                        c.send(ack(req))
                        if (offline == null) available = plan?.let { "/nix/store/b-system" }
                        c.send(updates("idle").apply { offline?.let { put("error", it) } })
                    }

                    Wire.TYPE_UPDATE_APPLY -> {
                        op++
                        c.send(updates("switching", listOf("building ${plan?.builds.orEmpty().joinToString()}")))
                        c.send(ack(req))
                        val builds = JSONArray(plan?.builds.orEmpty())
                        if (builds.length() > 0 && !req.optBoolean("allowBuilds")) {
                            c.send(stoppedShort(builds))
                        } else {
                            applying.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            available = null
                            c.send(updates("idle"))
                        }
                    }

                    Wire.TYPE_PACKAGE_ADD -> {
                        op++
                        c.send(updates("installing"))
                        c.send(ack(req))
                        if (compiles.isNotEmpty() && !req.optBoolean("allowBuilds")) {
                            c.send(stoppedShort(JSONArray(compiles)))
                        } else {
                            adding.await(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            val add = req.getJSONArray("packages")
                            packages = packages + (0 until add.length()).map(add::getString)
                            c.send(updates("idle"))
                        }
                    }

                    Wire.TYPE_PACKAGE_REMOVE -> {
                        op++
                        c.send(updates("installing"))
                        c.send(ack(req))
                        if (holds == null) packages = packages - req.getJSONArray("packages").getString(0)
                        c.send(updates("idle").apply { holds?.let { put("error", it) } })
                    }
                }
            }
        }
    }

    private fun agent(guest: Guest) = FakeAgent { c -> if (c.hello.optString("stream") == Wire.STREAM_CONTROL) guest.serve(c) }.also { agents += it }

    private fun feature(store: ManagedStore) = ManagedFeature(NoPhone(), store, AppInfo("0.4.0", debug = false), FeatureHarness.DefaultKnobs, releaseUrl, harness.scope)

    @Test
    fun aRebuildReportsItsPlanThenItsProgress() {
        val stored = Selections("alice", setOf("ssh"))
        val guest = Guest(Plan(1_000, listOf("portal-1.0")), has = stored)
        val agent = agent(guest)
        val store = Store(selections = stored)
        val feature = feature(store)
        harness.start(agent.dialer, listOf(feature))
        // The connect's sync writes the stored selections, which the guest has.
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))

        val plans = LinkedBlockingQueue<Plan>()
        val rebuild = harness.scope.async {
            feature.rebuild(Selections("alice", setOf("ssh", "gui"))) { plan ->
                plans.put(plan)
                true
            }
        }
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        assertEquals("0.4.0", guest.next()?.takeIf { it.getString("type") == Wire.TYPE_UPDATE_CHECK }?.optString("pin"))
        assertEquals(listOf("portal-1.0"), plans.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)?.builds)
        val apply = guest.next()
        assertEquals(Wire.TYPE_UPDATE_APPLY, apply?.getString("type"))
        assertEquals(true, apply?.optBoolean("allowBuilds"))

        harness.awaitTrue("the switch's progress") { harness.control.updates.value?.let { it.state == "switching" && it.log == listOf("building portal-1.0") } == true }
        assertFalse("the rebuild waits for the switch", rebuild.isCompleted)
        guest.applying.countDown()
        assertNull(runBlocking { withTimeout(FeatureHarness.TIMEOUT_MS) { rebuild.await() } })
        assertEquals(setOf("ssh", "gui"), store.selections?.services)
        assertFalse(store.rebuildPending)
    }

    @Test
    fun aConnectRebuildsAPendingGuestWithoutBuildingAndAddsTheMissingPackages() {
        val guest = Guest(Plan(1_000, emptyList())).apply {
            applying.countDown()
            adding.countDown()
        }
        val agent = agent(guest)
        val store = Store(selections = Selections("alice", setOf("ssh")), rebuildPending = true, packages = setOf("ripgrep"))
        harness.start(agent.dialer, listOf(feature(store)))

        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        assertEquals(Wire.TYPE_UPDATE_CHECK, guest.next()?.getString("type"))
        val apply = guest.next()
        assertEquals(Wire.TYPE_UPDATE_APPLY, apply?.getString("type"))
        assertEquals(false, apply?.optBoolean("allowBuilds"))
        val add = guest.next()
        assertEquals(Wire.TYPE_PACKAGE_ADD, add?.getString("type"))
        assertEquals("ripgrep", add?.getJSONArray("packages")?.getString(0))
        harness.awaitTrue("the rebuild to finish") { !store.rebuildPending }
    }

    @Test
    fun choicesAppliedBeforeAConnectsFirstAnswerStay() {
        val stored = Selections("alice", setOf("ssh"))
        val answering = CountDownLatch(1)
        val guest = Guest(Plan(1_000, emptyList()), has = stored).apply {
            applying.countDown()
            this.answering = answering
        }
        val feature = feature(Store(selections = stored))
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.onHost { feature.startRebuild(Selections("alice", setOf("ssh", "gui"))) }
        harness.awaitTrue("the choices") { feature.choices.value.waiting }
        answering.countDown()

        harness.awaitTrue("the rebuild's end") { !feature.choices.value.waiting }
        assertEquals(setOf("ssh", "gui"), feature.choices.value.selections?.services)
        assertEquals("the connect leaves it to the rebuild", 1, guest.requests.count { it.getString("type") == Wire.TYPE_UPDATE_CHECK })
    }

    @Test
    fun choicesAppliedWhileAConnectWaitsForAnIdleAgentStay() {
        val stored = Selections("alice", setOf("ssh"))
        val guest = Guest(null, has = stored, busy = true)
        val feature = feature(Store(selections = stored, rebuildPending = true))
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.awaitTrue("the busy guest") { harness.control.updates.value?.busy == true }

        harness.onHost { feature.startRebuild(Selections("alice", setOf("ssh", "gui"))) }
        harness.awaitTrue("the rebuild's end") { !feature.choices.value.waiting }
        assertEquals(setOf("ssh", "gui"), feature.choices.value.selections?.services)
        assertNull("the connect leaves it to the rebuild", guest.requests.filter { it.getString("type") == Wire.TYPE_UPDATE_CHECK }.drop(1).firstOrNull())
    }

    /** The System sheet's Update, after a connect's rebuild that stopped short of compiling. */
    @Test
    fun anUpdateAppliesWhatAConnectsRebuildDidNot() {
        val guest = Guest(Plan(1_000, listOf("portal-1.0"))).apply { applying.countDown() }
        val store = Store(selections = Selections("alice", setOf("gui")), rebuildPending = true)
        val feature = feature(store)
        harness.start(agent(guest).dialer, listOf(feature))
        harness.awaitTrue("the rebuild to stop") { feature.failures.value[Work.CHOICES] != null }

        assertNull(runBlocking { feature.update { false } })
        assertNotNull("a no to compiling applies nothing", feature.failures.value[Work.CHOICES])
        assertTrue(store.rebuildPending)

        assertNull(runBlocking { feature.update { true } })
        assertNull(feature.failures.value[Work.CHOICES])
        assertFalse(store.rebuildPending)
    }

    /** It builds the flake with the choices the guest still has. */
    @Test
    fun anUpdateLeavesChoicesWaitingThatNeverReachedTheGuest() {
        val stored = Selections("alice", setOf("ssh"))
        val guest = Guest(Plan(1_000, emptyList()), has = stored).apply { applying.countDown() }
        val store = Store(selections = stored)
        val feature = feature(store)
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        guest.refuses = "no space left on device"
        harness.onHost { feature.startRebuild(Selections("alice", setOf("ssh", "gui"))) }
        harness.awaitTrue("the refusal") { feature.failures.value[Work.CHOICES] != null }

        assertNull(runBlocking { feature.update { true } })
        assertTrue(store.rebuildPending)
        assertNotNull(feature.failures.value[Work.CHOICES])

        guest.refuses = null
        assertNull(runBlocking { feature.rebuild(store.selections!!) { true } })
        assertFalse(store.rebuildPending)
        assertNull(feature.failures.value[Work.CHOICES])
    }

    /** They wait for the user the choices make, and not for the next connect. */
    @Test
    fun theKeptPackagesFollowARebuildThatFirstStopped() {
        val guest = Guest(Plan(1_000, listOf("portal-1.0"))).apply {
            applying.countDown()
            adding.countDown()
        }
        val feature = feature(Store(selections = Selections("alice", setOf("gui")), rebuildPending = true, packages = setOf("ripgrep")))
        harness.start(agent(guest).dialer, listOf(feature))
        harness.awaitTrue("the rebuild to stop") { feature.failures.value[Work.CHOICES] != null }
        assertFalse(guest.requests.any { it.getString("type") == Wire.TYPE_PACKAGE_ADD })

        assertNull(runBlocking { feature.update { true } })
        assertEquals(1, guest.requests.count { it.getString("type") == Wire.TYPE_PACKAGE_ADD })

        assertNull(runBlocking { feature.update { true } })
        assertEquals("it has them", 1, guest.requests.count { it.getString("type") == Wire.TYPE_PACKAGE_ADD })
    }

    @Test
    fun aRebuildBegunAsksAndGoesOnWithoutItsSheet() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(Plan(1_000, listOf("portal-1.0")), has = stored).apply { applying.countDown() }
        val feature = feature(Store(selections = stored))
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        assertFalse(feature.choices.value.waiting)

        harness.onHost { feature.startRebuild(Selections("alice", setOf("gui"))) }
        harness.awaitTrue("the question") { feature.question.value != null }
        assertEquals(listOf("portal-1.0"), feature.question.value?.plan?.builds)
        assertEquals("what the sheet reads follows the change", setOf("gui"), feature.choices.value.selections?.services)
        assertTrue(feature.choices.value.waiting)

        feature.question.value?.answer(true)
        harness.awaitTrue("the rebuild's end") { !feature.choices.value.waiting }
        assertNull(feature.question.value)
        assertEquals(emptyMap<Work, Failure>(), feature.failures.value)
    }

    @Test
    fun choicesWhoseQuestionTheVmTookAwayWaitForTheNextConnect() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(Plan(1_000, listOf("portal-1.0")), has = stored)
        val feature = feature(Store(selections = stored))
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))

        harness.onHost { feature.startRebuild(Selections("alice", setOf("gui"))) }
        harness.awaitTrue("the question") { feature.question.value != null }
        harness.stopGuest()
        harness.awaitTrue("the question's end") { feature.question.value == null }
        assertTrue("the next connect tries again", feature.choices.value.waiting)
    }

    private fun banner(feature: ManagedFeature) = updatesBanner(managed = true, harness.control.updates.value, feature.working.value, feature.question.value?.work, feature.failures.value)

    @Test
    fun aNoToAPackageLeavesWhyTheChoicesFailed() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored).apply {
            offline = "no network"
            compiles = listOf("hello-2.12")
        }
        val feature = feature(Store(selections = stored))
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.onHost { feature.startRebuild(Selections("alice", setOf("ssh"))) }
        harness.awaitTrue("the failure") { Work.CHOICES in feature.failures.value }

        harness.onHost { feature.startAdd("hello") }
        harness.awaitTrue("the question") { feature.question.value != null }
        feature.question.value?.answer(false)
        harness.awaitTrue("the question's end") { feature.question.value == null }
        assertEquals("Packages and services aren't applied yet: no network", banner(feature)?.text)
    }

    /** Nobody asked for a connect's rebuild, so nothing else says why the choices wait. */
    @Test
    fun aConnectWhoseChoicesTheAgentRefusesSaysWhy() {
        val guest = Guest(null).apply { refuses = "no space left on device" }
        val feature = feature(Store(selections = Selections("alice", setOf("ssh"))))
        harness.start(agent(guest).dialer, listOf(feature))
        harness.awaitTrue("the failure") { feature.failures.value[Work.CHOICES]?.why == "no space left on device" }
    }

    /** What the failure's banner opens says why, and offers to apply them, only of choices that wait. */
    @Test
    fun choicesThatTheAgentRefusesAtAConnectWait() {
        val store = Store(selections = Selections("alice", setOf("ssh")), rebuildPending = false)
        val feature = feature(store)
        harness.start(agent(Guest(null).apply { refuses = "no space left on device" }).dialer, listOf(feature))
        harness.awaitTrue("the failure") { Work.CHOICES in feature.failures.value }
        assertTrue(store.rebuildPending)
        assertTrue(feature.choices.value.waiting)
    }

    /** A checkpoint gone back to: its store and its disk are from before the choices that failed. */
    @Test
    fun aConnectWithNothingToApplyEndsTheChoicesFailure() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored)
        val store = Store(selections = stored)
        val feature = feature(store)
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        guest.refuses = "no space left on device"
        harness.onHost { feature.startRebuild(Selections("alice", setOf("ssh"))) }
        harness.awaitTrue("the failure") { Work.CHOICES in feature.failures.value }

        harness.stopGuest()
        store.selections = stored
        store.rebuildPending = false
        guest.refuses = null
        harness.running.value = true
        harness.awaitTrue("the failure's end") { feature.failures.value.isEmpty() }
    }

    @Test
    fun aKeptPackageThatALaterConnectAddsIsNoFailure() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored).apply {
            compiles = listOf("hello-2.12")
            adding.countDown()
        }
        val feature = feature(Store(selections = stored, packages = setOf("hello")))
        harness.start(agent(guest).dialer, listOf(feature))
        fun adds() = guest.requests.count { it.getString("type") == Wire.TYPE_PACKAGE_ADD }
        harness.awaitTrue("the stop") { Work.PACKAGES in feature.failures.value }
        harness.stopGuest()
        harness.running.value = true
        harness.awaitTrue("the next connect's stop") { adds() == 2 && feature.working.value == null }
        assertEquals(setOf(Work.PACKAGES), feature.failures.value.keys)

        harness.stopGuest()
        guest.compiles = emptyList()
        harness.running.value = true
        harness.awaitTrue("the package") { harness.control.updates.value?.packages == listOf("hello") }
        harness.awaitTrue("the failure's end") { feature.failures.value.isEmpty() }
    }

    @Test
    fun aConnectThatAddsTheKeptPackagesLeavesTheFailureOfAnotherOne() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored).apply { adding.countDown() }
        val store = Store(selections = stored)
        val feature = feature(store)
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.stopGuest()
        harness.onHost { feature.startAdd("hello") }
        harness.awaitTrue("the failure") { Work.PACKAGES in feature.failures.value }

        store.packages = setOf("ripgrep")
        harness.running.value = true
        harness.awaitTrue("the kept package") { harness.control.updates.value?.packages == listOf("ripgrep") && feature.working.value == null }
        assertEquals(setOf(Work.PACKAGES), feature.failures.value.keys)
    }

    @Test
    fun aCheckThatWorkedEndsTheFailureOfTheUpdateBeforeIt() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored).apply { offline = "no network" }
        val feature = feature(Store(selections = stored))
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.onHost { feature.startUpdate() }
        harness.awaitTrue("the failure") { Work.UPDATE in feature.failures.value }

        guest.offline = null
        assertNull(harness.onHost { feature.updateRequest(Wire.TYPE_UPDATE_CHECK) })
        assertEquals(emptySet<Work>(), feature.failures.value.keys)
    }

    /** An update or a package would be lost without a word: no later connect tries it again. */
    @Test
    fun aQuestionTheVmTookAwayIsAFailure() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(Plan(1_000, listOf("portal-1.0")), has = stored).apply { compiles = listOf("hello-2.12") }
        val feature = feature(Store(selections = stored))
        harness.start(agent(guest).dialer, listOf(feature))
        for (work in listOf(Work.UPDATE, Work.PACKAGES)) {
            harness.running.value = true
            assertNotNull("the connect", generateSequence(guest::next).firstOrNull { it.getString("type") == Wire.TYPE_SELECTIONS })
            harness.onHost { if (work == Work.UPDATE) feature.startUpdate() else feature.startAdd("hello") }
            harness.awaitTrue("the question about $work") { feature.question.value?.work == work }
            harness.stopGuest()
            harness.awaitTrue("the failure of $work") { work in feature.failures.value }
        }
    }

    @Test
    fun aManagedGuestThatIsOffKeepsItsEntriesGreyed() {
        val content = object : FeatureContent {}
        val local = MutableStateFlow(EngineCapabilities.REMOTE.copy(localDisk = true))
        fun entries(stored: Selections?) = ManagedUi(feature(Store(selections = stored)), harness.control, harness.scope, MutableStateFlow(emptyList()), "disk", local, ManagedScreens({ _, _ -> content }, { _, _ -> content }, content))
            .let { ui -> harness.onHost { ui.menuEntries.first { it.isNotEmpty() } } }
            .associate { it.id to it.enabled }
        assertEquals(mapOf(MENU_CONFIGURE to false, MENU_UPDATES to false), entries(Selections("alice", emptySet())))
        assertEquals("one with its owner's own flake has nothing to choose here", mapOf(MENU_UPDATES to false), entries(null))
    }

    @Test
    fun aFailureStaysUntilItIsRead() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored)
        val feature = feature(Store(selections = stored))
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.stopGuest()

        harness.onHost { feature.startSwitch(3) }
        harness.awaitTrue("the failure") { Work.SWITCH in feature.failures.value }
        feature.read(Work.SWITCH)
        assertEquals(emptyMap<Work, Failure>(), feature.failures.value)
    }

    @Test
    fun aPackageIsKeptThoughWhoAskedForItIsGone() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored)
        val store = Store(selections = stored)
        val feature = feature(store)
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))

        val sheet = harness.scope.launch { feature.addPackage("ripgrep", false) }
        assertEquals(Wire.TYPE_PACKAGE_ADD, guest.next()?.getString("type"))
        runBlocking { sheet.cancelAndJoin() }
        guest.adding.countDown()
        harness.awaitTrue("the package's end") { "ripgrep" in store.packages }
    }

    /** Its row is what there is to remove it with. */
    @Test
    fun aPackageThatCouldNotBeRemovedStaysOnTheList() {
        val stored = Selections("alice", emptySet())
        val guest = Guest(null, has = stored).apply {
            adding.countDown()
            holds = "no space left on device"
        }
        val store = Store(selections = stored, packages = setOf("hello"))
        val feature = feature(store)
        harness.start(agent(guest).dialer, listOf(feature))
        harness.awaitTrue("the package") { harness.control.updates.value?.packages == listOf("hello") && feature.working.value == null }

        harness.onHost { feature.startRemove("hello") }
        harness.awaitTrue("the failure") { Work.PACKAGES in feature.failures.value }
        assertEquals(setOf("hello"), store.packages)

        guest.holds = null
        harness.onHost { feature.startRemove("hello") }
        harness.awaitTrue("the removal") { feature.choices.value.packages.isEmpty() }
        assertEquals(emptySet<String>(), store.packages)
    }

    /** The next guest's idle ending the wait would write this guest's selections into that guest's store. */
    @Test
    fun aRetriedSyncEndsWithTheAttachItRanIn() {
        val stored = Selections("alice", setOf("ssh"))
        val writes = LinkedBlockingQueue<Selections>()
        val store = object : ManagedStore {
            override var selections: Selections? = stored
                set(value) {
                    field = value
                    value?.let(writes::put)
                }
            override var rebuildPending = true
            override var packages = emptySet<String>()
            override fun restore(o: JSONObject) = error("nothing to restore here")
        }
        val guest = Guest(null, has = stored, busy = true)
        val feature = feature(store)
        harness.start(agent(guest).dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.awaitTrue("the busy guest") { harness.control.updates.value?.busy == true }

        harness.onHost { feature.retrySync() }
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))
        harness.stopGuest()

        guest.becomeIdle()
        harness.awaitTrue("the idle guest") { harness.control.updates.value?.busy == false }
        assertNull(writes.poll(NO_WRITE_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aDetachedFeatureAsksNothingAndOpensNoStream() {
        val stored = Selections("alice", setOf("ssh"))
        val guest = Guest(null, has = stored)
        val agent = agent(guest)
        val feature = feature(Store(selections = stored))
        harness.start(agent.dialer, listOf(feature))
        assertEquals(Wire.TYPE_SELECTIONS, guest.next()?.getString("type"))

        harness.stopGuest()
        assertNotNull(runBlocking { feature.rebuild(Selections("bob", emptySet()), null) })
        assertNotNull(runBlocking { feature.updateRequest(Wire.TYPE_UPDATE_CHECK) })
        assertTrue("no request reached the agent", guest.requests.isEmpty())
        // Its only stream is the control stream, which isn't its own.
        assertEquals(1, agent.connections.get())
    }

    /** Sets a guest up on [phone], whose release's base image holds "the base image", and returns how that ended. */
    private fun setUp(phone: NoPhone, store: Store): ManagedFeature.Setup {
        val image = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write("the base image".toByteArray()) } }.toByteArray()
        val sum = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = if (ex.requestURI.path.endsWith(".sha256")) "$sum  image\n".toByteArray() else image
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val url = Knob("releaseUrl", KnobType.STRING, "http://127.0.0.1:${server.address.port}", Visibility.Always, KnobScope.LIVE, perGuest = false)
        val feature = ManagedFeature(phone, store, AppInfo("0.4.0", debug = false), FeatureHarness.DefaultKnobs, url, harness.scope)
        try {
            harness.onHost { feature.install(Selections("alice", emptySet())) {} }
            harness.awaitTrue("the setup's end") { feature.setup.value !is ManagedFeature.Setup.Working }
        } finally {
            server.stop(0)
        }
        return feature.setup.value
    }

    /** A phone whose setup works, with [meanwhile] done right before the image gets its name. */
    private inner class SetupPhone(private val meanwhile: (disk: File) -> Unit = {}) : NoPhone(File(tmp.root, "disk.img")) {
        override fun grow(part: File) = assertEquals("the base image", part.readText())

        override fun putInPlace(part: File, check: () -> Unit) {
            meanwhile(disk)
            check()
            assertTrue(part.renameTo(disk))
        }
    }

    /** Both may be under way, and each renames its own to the disk. */
    @Test
    fun aSetupLeavesAProvisionsPartAlone() {
        val provisions = File(tmp.root, "disk.img.part").apply { writeText("half of another image") }
        val phone = SetupPhone()
        val store = Store()
        assertEquals(ManagedFeature.Setup.Idle, setUp(phone, store))
        assertEquals("the base image", phone.disk.readText())
        assertEquals("half of another image", provisions.readText())
        assertEquals("alice", store.selections?.user)
    }

    @Test
    fun aDiskThatCameDuringASetupIsKept() {
        val phone = SetupPhone { it.writeText("the disk that came") }
        val store = Store()
        val end = setUp(phone, store)
        assertTrue("$end", end is ManagedFeature.Setup.Failed)
        assertEquals("the disk that came", phone.disk.readText())
        assertNull("its choices aren't this disk's", store.selections)
        assertEquals("the image doesn't stay behind", listOf("disk.img"), tmp.root.list()!!.toList())
    }

    private companion object {
        // The wait's end stays on this machine: a sync wrongly alive shows well within this.
        const val NO_WRITE_MS = 500L
    }
}
