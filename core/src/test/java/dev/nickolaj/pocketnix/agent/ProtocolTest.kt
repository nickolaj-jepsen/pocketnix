package dev.nickolaj.pocketnix.agent

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    // As the agent sends it (go/internal/agent normalizes defaults before sending).
    private val config = """
        {"type":"config","hostname":"phone","forwards":[{"name":"ssh","guestPort":22,"hostPort":2222,"lan":false},
        {"name":"web","guestPort":8080,"hostPort":8080,"lan":true,"protocol":"tcp"},
        {"name":"mosh","guestPort":60001,"hostPort":60001,"lan":false,"protocol":"udp"}],
        "terminal":{"profiles":[{"name":"htop","command":"htop"},{"name":"shell"}],"defaultProfile":"shell",
        "extraKeys":[[{"key":"ESC"},{"key":"-","popup":"|"},{"key":"x","label":"X!"}]],
        "theme":{"colors":{"background":"#1e1e2e"},"font":"/nix/store/x-font/a.ttf","fontSha256":"ab"}}}
    """.trimIndent()

    @Test
    fun parsesConfig() {
        val c = GuestConfig.parse(config)
        assertEquals("phone", c.hostname)
        assertEquals(
            listOf(Forward("ssh", 22, 2222, false), Forward("web", 8080, 8080, true), Forward("mosh", 60001, 60001, false, udp = true)),
            c.forwards
        )
        assertEquals(listOf(Profile("htop", "htop"), Profile("shell", null)), c.profiles)
        assertEquals("shell", c.defaultProfile)
        assertEquals(listOf(ExtraKey("ESC", null, null), ExtraKey("-", "|", null), ExtraKey("x", null, "X!")), c.extraKeys.single())
        assertEquals(mapOf("background" to "#1e1e2e"), c.theme.colors)
        assertEquals("/nix/store/x-font/a.ttf", c.theme.font)
    }

    @Test
    fun parsesSnippets() {
        val c = GuestConfig.parse("""{"type":"config","terminal":{"snippets":[{"name":"Logs","command":"journalctl -f"},{"name":"df","command":"df -h","submit":true}]}}""")
        assertEquals(listOf(Snippet("Logs", "journalctl -f", false), Snippet("df", "df -h", true)), c.snippets)
    }

    @Test
    fun parsesUpdates() {
        val u = Updates.parse(
            JSONObject(
                """
                {"type":"updates","sources":["buildHost"],"state":"idle","op":3,
                 "current":"/nix/store/b-sys","booted":"/nix/store/a-sys","available":"/nix/store/c-sys","source":"buildHost",
                 "checkedAt":1700000000,"log":["x"],
                 "generations":[{"number":2,"path":"/nix/store/b-sys","date":1700000000,"label":"26.05","current":true},
                                {"number":1,"path":"/nix/store/a-sys","date":1690000000,"booted":true}]}
                """.trimIndent()
            )
        )
        assertEquals(false, u.busy)
        assertEquals(true, u.rebootPending)
        assertEquals("/nix/store/c-sys", u.available)
        assertEquals(listOf(2, 1), u.generations.map { it.number })
        assertEquals(Generation(1, "/nix/store/a-sys", 1690000000, null, current = false, booted = true), u.generations[1])
        val empty = Updates.parse(JSONObject("""{"type":"updates","state":"checking"}"""))
        assertEquals(true, empty.busy)
        assertNull(empty.available)
        assertEquals(false, empty.rebootPending)
    }

    @Test
    fun parsesAMinimalConfig() {
        val c = GuestConfig.parse("""{"type":"config"}""")
        assertEquals(emptyList<Forward>(), c.forwards)
        assertEquals(emptyList<List<ExtraKey>>(), c.extraKeys)
        assertNull(c.theme.font)
        assertNull("an agent without GUI support", c.gui)
    }

    @Test
    fun parsesGuiConfig() {
        val c = GuestConfig.parse(
            """{"type":"config","gui":{"enable":true,"defaults":{"size":"phone","input":"touch"},
               "appDefaults":{"org.gnome.Calculator":{"size":"compact"}}}}"""
        )
        val gui = c.gui!!
        assertEquals(true, gui.enable)
        assertEquals(GuiAppSettings("phone", "touch"), gui.defaults)
        assertEquals(mapOf("org.gnome.Calculator" to GuiAppSettings("compact", null)), gui.appDefaults)
        assertEquals(false, GuestConfig.parse("""{"type":"config","gui":{}}""").gui!!.enable)
    }

    /** Without the `gui` feature there are no windows, but the desktop's input and size settings still come from here. */
    @Test
    fun aVideoOnlyGuestKeepsItsGuiConfig() {
        val c = GuestConfig.parse(
            """{"type":"config","gui":{"enable":true,"defaults":{"size":"compact"},"appDefaults":{"desktop":{"input":"trackpad"}}}}""",
            mapOf(Wire.FEATURE_VIDEO to 1)
        )
        assertEquals(true, c.gui!!.enable)
        assertEquals("compact", c.gui!!.defaults.size)
        assertEquals("trackpad", c.gui!!.appDefaults["desktop"]?.input)
    }

    @Test
    fun parsesGpu() {
        assertEquals(true, GuestConfig.parse("""{"type":"config","gpu":true}""").gpu)
        assertEquals(false, GuestConfig.parse("""{"type":"config"}""").gpu)
    }

    @Test
    fun parsesAudio() {
        assertEquals(true, GuestConfig.parse("""{"type":"config","audio":true}""").audio)
        assertEquals(false, GuestConfig.parse("""{"type":"config"}""").audio)
    }

    @Test
    fun ignoresUnknownFields() {
        val c = GuestConfig.parse("""{"type":"config","future":1,"terminal":{"profiles":[{"name":"a","new":true}]}}""")
        assertEquals(listOf(Profile("a", null)), c.profiles)
    }

    @Test
    fun readLineLeavesTheRestOfTheStream() {
        val input = ByteArrayInputStream("{\"type\":\"hello\",\"version\":1}\n\u0000rest".toByteArray())
        assertEquals(1, Protocol.readHello(input).getInt("version"))
        assertArrayEquals("\u0000rest".toByteArray(), input.readBytes())
    }

    @Test
    fun agentErrorsAndVersionMismatchesThrow() {
        val err = assertThrows(AgentException::class.java) {
            Protocol.readHello(ByteArrayInputStream("{\"type\":\"error\",\"message\":\"unknown profile\"}\n".toByteArray()))
        }
        assertEquals("unknown profile", err.message)
        assertThrows(AgentException::class.java) {
            Protocol.readHello(ByteArrayInputStream("{\"type\":\"hello\",\"version\":99}\n".toByteArray()))
        }
        assertThrows(IOException::class.java) { Protocol.readLine(ByteArrayInputStream("no newline".toByteArray())) }
    }

    @Test
    fun helloNamesTheStream() {
        val out = ByteArrayOutputStream()
        Protocol.writeJson(
            out,
            Protocol.hello("pty", "test") {
                put("profile", "htop")
                put("rows", 24)
            }
        )
        val line = out.toString()
        assert(line.endsWith("\n"))
        val h = org.json.JSONObject(line)
        assertEquals("hello", h.getString("type"))
        assertEquals(Protocol.VERSION, h.getInt("version"))
        assertEquals("pty", h.getString("stream"))
        assertEquals("htop", h.getString("profile"))
    }

    @Test
    fun parsesPortListeners() {
        assertEquals(
            PortListeners(lan = true, ports = listOf(3000, 8123)),
            PortListeners.parse("""{"type":"port-listeners","lan":true,"ports":[3000,8123]}""")
        )
        assertEquals(PortListeners(lan = false, ports = emptyList()), PortListeners.parse("""{"type":"port-listeners","lan":false,"ports":[]}"""))
    }

    @Test
    fun malformedPortListenersAreNull() {
        listOf(
            """{"type":"port-listeners","lan":false,"ports":["8123"]}""",
            """{"type":"port-listeners","lan":false,"ports":8123}""",
            """{"type":"port-listeners","lan":false}""",
            """{"type":"port-listeners","lan":false,"ports":[70000]}""",
            """{"type":"wake","ports":[8123]}""",
            """{"type":"port-listeners","ports":[""",
            "not json"
        ).forEach { assertNull(it, PortListeners.parse(it)) }
    }

    @Test
    fun portListenersKeepTheLowestWithinTheCap() {
        val line = """{"type":"port-listeners","lan":false,"ports":[${(2000 downTo 1001).joinToString(",")}]}"""
        val ports = PortListeners.parse(line)!!.ports
        assertEquals(PortListeners.MAX_PORTS, ports.size)
        assertEquals(1001, ports.first())
    }

    @Test
    fun parsesManagedGuest() {
        val c = GuestConfig.parse("""{"type":"config","hostname":"pocketnix","forwards":[],"terminal":{},"managed":{"flake":"/etc/nixos","user":"alice"}}""")
        assertEquals("/etc/nixos", c.managedFlake)
        assertEquals("alice", c.managedUser)
        assertNull(GuestConfig.parse(config).managedFlake)
        val u = Updates.parse(
            JSONObject(
                """{"type":"updates","state":"idle","sources":["local"],"available":"/nix/store/b-nixos-system-pocketnix",
                "plan":{"download":1048576,"builds":["portal-1.0"]},"blocked":{"download":0,"builds":["hello-x"]},
                "packages":["hello","python3Packages.rich"],"run":{"package":"gnome-calculator","apps":["org.gnome.Calculator"]}}"""
            )
        )
        assertEquals(Plan(1048576, listOf("portal-1.0")), u.plan)
        assertEquals(listOf("hello-x"), u.blocked?.builds)
        assertEquals(listOf("hello", "python3Packages.rich"), u.packages)
        assertEquals(RunResult("gnome-calculator", listOf("org.gnome.Calculator"), null), u.run)
    }

    private fun job(name: String = """"backup"""", conditions: String = """["charging"]""", interval: String = "86400", limit: String = "3600") = """{"name":$name,"conditions":$conditions,"intervalSeconds":$interval,"limitSeconds":$limit}"""

    private fun jobs(vararg jobs: String) = GuestConfig.parse("""{"type":"config","hostname":"phone","jobs":[${jobs.joinToString(",")}]}""", mapOf("jobs" to 1)).jobs

    @Test
    fun parsesJobs() {
        val all = jobs(job(conditions = """["charging","unmetered"]"""), job(""""sync-mail"""", """["unmetered"]""", "3600", "60"), job(""""any_time"""", "[]"))
        assertEquals(
            listOf(
                GuestJob("backup", charging = true, unmetered = true, intervalMs = 86_400_000, limitMs = 3_600_000),
                GuestJob("sync-mail", charging = false, unmetered = true, intervalMs = 3_600_000, limitMs = 60_000),
                GuestJob("any_time", charging = false, unmetered = false, intervalMs = 86_400_000, limitMs = 3_600_000)
            ),
            all
        )
        assertEquals("as the app stores them", all, GuestJob.parseAll(JSONArray(JSONArray(all.map { it.json() }).toString())))
    }

    @Test
    fun aJobWithAnUnknownConditionIsDropped() {
        assertEquals(listOf("kept"), jobs(job(conditions = """["charging","idle"]"""), job(""""kept"""")).map { it.name })
    }

    @Test
    fun aMalformedJobIsDroppedAndTheRestKept() {
        val bad = listOf(
            "7", "null", "[]", "{}", """"backup"""",
            job("null"), job("7"), job(""""""""), job(""""a b""""), job(""""../x""""), job(""""backup\n""""),
            job(conditions = "null"), job(conditions = """"charging""""), job(conditions = "{}"), job(conditions = "[null]"), job(conditions = "[1]"), job(conditions = """[["charging"]]"""),
            job(interval = "null"), job(interval = """"86400""""), job(interval = "1.5"), job(interval = "1e99"), job(interval = "99999999999999999999"), job(interval = "true"),
            job(limit = "0"), job(limit = "-5"), job(limit = "null"), job(limit = "[]"),
            """{"name":"backup","intervalSeconds":86400,"limitSeconds":3600}"""
        )
        for (one in bad) assertEquals(one, listOf("kept"), jobs(one, job(""""kept"""")).map { it.name })
    }

    @Test
    fun aJobListThatIsNoListIsNoJobs() {
        for (list in listOf("null", "7", "{}", """"backup"""")) {
            val c = GuestConfig.parse("""{"type":"config","hostname":"phone","jobs":$list}""", mapOf("jobs" to 1))
            assertEquals(list, emptyList<GuestJob>(), c.jobs)
            assertEquals("the rest of the config is there", "phone", c.hostname)
        }
    }

    /** The agent runs the first by a name, whose terms may be the ones that couldn't be read. */
    @Test
    fun jobsThatShareANameAreAllDropped() {
        assertEquals(listOf("kept"), jobs(job(), job(conditions = "[]"), job(""""kept"""")).map { it.name })
        assertEquals(emptyList<GuestJob>(), jobs(job(conditions = """["idle"]"""), job(conditions = "[]")))
    }

    @Test
    fun aJobsTimesStayInBounds() {
        for (short in listOf("899", "0", "-86400")) assertEquals(short, 900_000, jobs(job(interval = short)).single().intervalMs)
        val endless = jobs(job(interval = "${Long.MAX_VALUE}", limit = "${Long.MAX_VALUE}")).single()
        val year = 365L * 24 * 60 * 60 * 1000
        assertTrue("$endless", endless.intervalMs >= 50 * year && endless.limitMs >= 50 * year)
        assertTrue("$endless", System.currentTimeMillis() + 2 * endless.intervalMs > 0)
    }

    private fun jobState(json: String) = JobState.parse(JSONObject(json))

    @Test
    fun parsesJobStates() {
        val running = jobState("""{"type":"job-state","job":"backup","ref":"r1","phase":"running"}""")
        assertEquals(JobState("backup", "r1", "running", emptyList()), running)
        assertFalse(running!!.ended)
        for (phase in listOf("done", "failed", "overrun", "stopped", "newer")) assertTrue(phase, jobState("""{"type":"job-state","job":"backup","ref":"r1","phase":"$phase"}""")!!.ended)
    }

    @Test
    fun aJobStatesLogIsFitToShow() {
        val log = JSONArray(listOf("first") + List(19) { "line $it" } + listOf("esc\u001b[31m\nnext", 7, "x".repeat(10_000)))
        val state = JobState.parse(JSONObject().put("type", "job-state").put("job", "backup").put("ref", "r1").put("phase", "failed").put("log", log))!!
        assertFalse("only the last ones", "first" in state.log)
        assertTrue("${state.log}", "esc[31mnext" in state.log)
        assertTrue("${state.log.last().length}", state.log.last().length in 500..510)
        assertEquals("not a list", emptyList<String>(), jobState("""{"type":"job-state","job":"backup","ref":"r1","phase":"failed","log":"x"}""")!!.log)
    }

    @Test
    fun aJobStateWithoutItsRunIsNone() {
        for (bad in listOf(
            """{"type":"wake","job":"backup","ref":"r1","phase":"done"}""",
            """{"type":"job-state","ref":"r1","phase":"done"}""",
            """{"type":"job-state","job":"backup","ref":7,"phase":"done"}""",
            """{"type":"job-state","job":"backup","ref":"r1"}""",
            """{"type":"job-state","job":"backup","ref":"r1","phase":""}"""
        )) {
            assertNull(bad, jobState(bad))
        }
    }
}
