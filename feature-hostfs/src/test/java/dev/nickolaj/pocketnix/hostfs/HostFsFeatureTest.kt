package dev.nickolaj.pocketnix.hostfs

import android.net.Uri
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [HostFsFeature] shares the folders while attached, against a stand-in agent. */
class HostFsFeatureTest {
    @get:Rule val tmp = TemporaryFolder()
    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()
    private val features = mutableListOf<HostFsFeature>()
    private val announced = LinkedBlockingQueue<JSONObject>()

    // What happens to the hostfs streams: "open <folder>" and "end <folder>".
    private val streams = LinkedBlockingQueue<String>()

    @After
    fun tearDown() {
        harness.close()
        features.forEach { it.close() }
        agents.forEach { it.close() }
    }

    /** An agent with [features] that mounts every announced folder. */
    private fun agent(features: Map<String, Int> = Protocol.FEATURES) = FakeAgent(features = features) { c ->
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") == Wire.TYPE_HOST_FOLDERS) announced.put(req)
                if (req.has("id")) c.send(JSONObject().put("type", req.optString("type")).put("id", req.getInt("id")))
            }

            Wire.STREAM_HOST_FS -> {
                val name = c.hello.optString("name")
                streams.put("open $name")
                while (c.input.read() >= 0) Unit
                streams.put("end $name")
            }
        }
    }.also { agents += it }

    private fun next(): String? = streams.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)

    /** Holds its folders; the feature only reads them. */
    private class Folders(initial: List<SharedFolder>) : FolderStore {
        override val folders = MutableStateFlow(initial)
        override fun problem(name: String, except: String?): String? = null
        override fun add(uri: Uri, name: String) = error("not the feature's")
        override fun update(folder: SharedFolder, name: String, writable: Boolean) = error("not the feature's")
        override fun readOnly(folder: SharedFolder) = error("not the feature's")
        override fun remove(folder: SharedFolder) = error("not the feature's")
        override fun reload() {}
    }

    private fun feature(): HostFsFeature {
        val folders = Folders(listOf(SharedFolder("Pictures", "content://tree", writable = false)))
        return HostFsFeature(folders, HostFolderLinks(harness.control, "test") { DirectoryFolder(tmp.root) }).also { features += it }
    }

    @Test
    fun theAnnouncedFoldersAreServedUntilDetached() {
        val agent = agent()
        val feature = feature()
        harness.start(agent.dialer, listOf(feature))
        val folder = announced.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)!!.getJSONArray("folders").getJSONObject(0)
        assertEquals("Pictures", folder.getString("name"))
        // The agent's reply opens the folder's streams.
        val opened = List(2) { next() }
        assertEquals(listOf("open Pictures", "open Pictures"), opened)
        assertNull(feature.links.error.value)

        harness.running.value = false
        assertEquals(listOf("end Pictures", "end Pictures"), List(2) { next() })
    }

    @Test
    fun anAgentWithoutTheHostFsFeatureIsNotAsked() {
        val agent = agent(Protocol.FEATURES - Wire.FEATURE_HOST_FS)
        val feature = feature()
        harness.start(agent.dialer, listOf(feature))
        harness.awaitTrue("the error") { feature.links.error.value != null }
        assertTrue(announced.isEmpty())
        assertEquals(1, agent.connections.get())
    }
}
