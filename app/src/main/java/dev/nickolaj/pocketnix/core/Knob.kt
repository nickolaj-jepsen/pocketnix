package dev.nickolaj.pocketnix.core

import kotlinx.coroutines.flow.StateFlow

/**
 * A user- or debug-selectable setting, declared once: the settings dialog's
 * row, `ControlActivity`'s extra and the `knobs` control method all come from
 * the declaration.
 *
 * [id] is also the preference key, unless [storage] keeps the value
 * elsewhere, so a renamed knob loses stored values. An intent without
 * [extra] leaves the knob untouched.
 */
data class Knob<T : Any>(
    val id: String,
    val type: KnobType,
    val default: T,
    val visibility: Visibility,
    val scope: KnobScope,
    /** Stored per guest record ([GuestRecord.prefsName]); else app-wide. */
    val perGuest: Boolean,
    /** `ControlActivity`'s extra name, null for a knob with none. */
    val extra: String? = id,
    /** The `ControlActivity` action [extra] comes with; null for START. */
    val action: String? = null,
    /**
     * Turns the extra's raw value (a Boolean, Int or String from the intent)
     * into the knob's, null to leave it unchanged. Null uses the [type]'s
     * plain conversion, and ignores a value outside [range] or [values].
     */
    val parse: ((Any) -> T?)? = null,
    /** An [KnobType.INT]'s allowed values. */
    val range: IntRange? = null,
    /** An [KnobType.ENUM]'s allowed values. */
    val values: List<String> = emptyList(),
    /** Where the value lives instead of a preference (the `engine` knob: the local record's engine id). */
    val storage: KnobStorage<T>? = null
)

/** A knob value kept outside the preferences. */
interface KnobStorage<T : Any> {
    /** The value for [guest], null for the knob's default. */
    fun read(guest: GuestRecord): T?

    fun write(guest: GuestRecord, value: T)
}

enum class KnobType { BOOL, INT, STRING, ENUM }

/** When applying a changed value takes effect. */
enum class KnobScope {
    /** At the guest's next start; changing it while running asks for a restart. */
    BEFORE_BOOT,

    /** At once. */
    LIVE
}

/**
 * Where a knob is shown and accepted. A knob that isn't visible isn't shown,
 * ignores its extra, and reads its default, or its [Knob.storage]'s value
 * where it has one.
 */
sealed interface Visibility {
    data object Always : Visibility

    data object DebugOnly : Visibility

    data class When(val shown: (VisibilityContext) -> Boolean) : Visibility
}

data class VisibilityContext(
    val app: AppInfo,
    /** Ids of the engines this phone can run. */
    val engines: Set<String>,
    /** The active guest's agent's features map, null before a link or from a legacy agent. */
    val features: Map<String, Int>?
)

/** Stored knob values, for the active guest where [Knob.perGuest]. */
interface KnobValues {
    operator fun <T : Any> get(knob: Knob<T>): T

    operator fun <T : Any> set(knob: Knob<T>, value: T)

    /** [knob]'s value as it changes, including through a switch of the active guest. */
    fun <T : Any> flow(knob: Knob<T>): StateFlow<T>
}
