package dev.nickolaj.pocketnix.gui

import android.content.ContextWrapper
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.nickolaj.pocketnix.agent.RunResult
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Whose a nixpkgs package's run is while the launcher goes from host to host. */
class NixpkgsRunnerTest {
    private val files = Files.createTempDirectory("nixpkgs-runner").toFile()
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined + clock)
    private val ran = mutableListOf<String>()

    private class Phone(private val files: File) : ContextWrapper(null) {
        override fun getFilesDir(): File = files
    }

    private object NoOverrides : OverrideStore {
        override fun load(): Map<String, AppOverride> = emptyMap()
        override fun save(app: String, o: AppOverride?) = Unit
    }

    /** Answers a run once [fetched]. */
    private class Host(val name: String, files: File) : ManagedGuest {
        val gui = GuiSession(Phone(File(files, name)), "test", { GuestRecord.Local(name, "avf") }, NoOverrides)
        val fetched = CompletableDeferred<Unit>()
        override val desktopApps = flowOf(DesktopApps.ON)
        override val kept = flowOf(emptySet<String>())
        override suspend fun packages() = error("no list")
        override suspend fun keep(attr: String, allowBuilds: Boolean) = error("not kept")
        override suspend fun run(attr: String, allowBuilds: Boolean): Updates {
            fetched.await()
            return Updates.parse(JSONObject()).copy(run = RunResult(attr, emptyList(), "/nix/store/$attr"))
        }
    }

    private val vm = Host("vm", files)
    private val desk = Host("desk", files)
    private var front by mutableStateOf(vm)
    private lateinit var runner: NixpkgsRunner

    private object NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    init {
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        Composition(NoNodes, recomposer).setContent {
            val host = front
            runner = rememberNixpkgsRunner(host.gui, host, { _, _, _ -> }) { ran += "$it on ${host.name}" }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        listOf(vm, desk).forEach { it.gui.close() }
        files.deleteRecursively()
    }

    private fun show(host: Host) {
        front = host
        Snapshot.sendApplyNotifications()
        clock.sendFrame(0)
    }

    private fun run() {
        scope.launch { runner.run(GuestPackage("htop", "3", "")) }
    }

    @Test
    fun aPackageRunsOnTheHostItWasFetchedForWhicheverIsInFront() {
        run()
        show(desk)
        vm.fetched.complete(Unit)
        assertEquals(listOf("/nix/store/htop on vm"), ran)
    }

    @Test
    fun aHostsFetchShowsAgainWhenTheHostIsBack() {
        run()
        val fetching = runner.status
        assertNotNull(fetching)
        show(desk)
        assertNull("another host's", runner.status)
        show(vm)
        assertEquals(fetching, runner.status)
    }
}
