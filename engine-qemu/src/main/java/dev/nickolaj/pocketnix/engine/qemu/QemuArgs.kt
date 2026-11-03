package dev.nickolaj.pocketnix.engine.qemu

import org.json.JSONObject

/**
 * The children's command lines, kept in the resource [RESOURCE] so that the
 * desktop check (`checks.qemu-engine`) boots with the same ones. An argument's
 * `{name}` stands for that value of the launch's, or of the file's own `values`.
 */
internal class QemuArgs(text: String) {
    private val json = JSONObject(text)

    /** What the file itself chooses: QEMU's vCPUs when it may have more than one. */
    val smp: Int = json.getJSONObject("values").getInt("smp")

    /** QEMU's own arguments. @throws IllegalArgumentException for a name [values] and the file don't give */
    fun qemu(values: Map<String, String>): List<String> = args("qemu", values)

    /** vhost-device-vsock's arguments; see [qemu]. */
    fun vsock(values: Map<String, String>): List<String> = args("vsock", values)

    private fun args(key: String, values: Map<String, String>): List<String> {
        val own = json.getJSONObject("values").let { v -> v.keys().asSequence().associateWith { v.get(it).toString() } }
        val all = json.getJSONArray(key)
        return List(all.length()) { i ->
            PLACEHOLDER.replace(all.getString(i)) { m ->
                val name = m.groupValues[1]
                requireNotNull(values[name] ?: own[name]) { "no value for {$name}" }
            }
        }
    }

    companion object {
        private const val RESOURCE = "/pocketnix-qemu-argv.json"
        private val PLACEHOLDER = Regex("""\{(\w+)\}""")

        fun load(): QemuArgs = QemuArgs(checkNotNull(QemuArgs::class.java.getResourceAsStream(RESOURCE)) { "no $RESOURCE in this build" }.use { it.readBytes().decodeToString() })
    }
}
