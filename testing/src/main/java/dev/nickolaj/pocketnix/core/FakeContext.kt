package dev.nickolaj.pocketnix.core

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Resources
import android.util.DisplayMetrics
import java.io.File

/** What the app's stores use of a phone: [files] as its files directory, and preference files in memory. */
class FakeContext(private val files: File) : ContextWrapper(null) {
    private val preferences = HashMap<String, MemoryPrefs>()

    /** Whether a preference file's `commit` says, as on a full phone, that only the memory has it. */
    @Volatile var commitsFail = false

    /** The preference files that exist. */
    val prefsNames: Set<String> get() = synchronized(preferences) { preferences.keys.toSet() }

    override fun getFilesDir(): File = files

    override fun getApplicationContext() = this

    @Suppress("DEPRECATION")
    private val resources = object : Resources(null, null, null) {
        override fun getDisplayMetrics() = DisplayMetrics()
    }

    override fun getResources(): Resources = resources

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = synchronized(preferences) { preferences.getOrPut(name) { MemoryPrefs() } }

    override fun deleteSharedPreferences(name: String): Boolean = synchronized(preferences) { preferences.remove(name) != null }

    override fun checkPermission(permission: String, pid: Int, uid: Int): Int = PackageManager.PERMISSION_DENIED

    override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_DENIED

    private inner class MemoryPrefs : SharedPreferences {
        private val values = HashMap<String, Any?>()

        @Synchronized override fun getAll(): Map<String, *> = HashMap(values)

        @Synchronized override fun getString(key: String, default: String?): String? = values[key] as String? ?: default

        @Suppress("UNCHECKED_CAST")
        @Synchronized
        override fun getStringSet(key: String, default: MutableSet<String>?): MutableSet<String>? = values[key] as MutableSet<String>? ?: default

        @Synchronized override fun getInt(key: String, default: Int): Int = values[key] as Int? ?: default

        @Synchronized override fun getLong(key: String, default: Long): Long = values[key] as Long? ?: default

        @Synchronized override fun getFloat(key: String, default: Float): Float = values[key] as Float? ?: default

        @Synchronized override fun getBoolean(key: String, default: Boolean): Boolean = values[key] as Boolean? ?: default

        @Synchronized override fun contains(key: String): Boolean = key in values

        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class Editor : SharedPreferences.Editor {
            private val changes = ArrayList<(MutableMap<String, Any?>) -> Unit>()

            private fun change(c: (MutableMap<String, Any?>) -> Unit) = apply { changes += c }

            override fun putString(key: String, value: String?) = change { it[key] = value }

            override fun putStringSet(key: String, value: MutableSet<String>?) = change { it[key] = value }

            override fun putInt(key: String, value: Int) = change { it[key] = value }

            override fun putLong(key: String, value: Long) = change { it[key] = value }

            override fun putFloat(key: String, value: Float) = change { it[key] = value }

            override fun putBoolean(key: String, value: Boolean) = change { it[key] = value }

            override fun remove(key: String) = change { it.remove(key) }

            override fun clear() = change { it.clear() }

            override fun commit(): Boolean {
                apply()
                return !commitsFail
            }

            override fun apply() {
                synchronized(this@MemoryPrefs) { changes.forEach { it(values) } }
            }
        }
    }
}
