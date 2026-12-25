package dev.nickolaj.pocketnix.coreui

import dev.nickolaj.pocketnix.agent.ExtraKey

/** How a bar divides its width while someone types. In dp. */
data class BarLayout(
    /** There's room for the page's title. Otherwise there's [PLACE_DP] for where it is in the strip. */
    val titled: Boolean,
    /** How wide each key is. */
    val key: Float,
    /** The keys that show at a time, one face after the other: with more than one, the bar has a button that turns them. */
    val faces: List<List<ExtraKey>>
) {
    /** The width of the face with the most keys, which they all take. */
    val keys: Float get() = key * faces.maxOf { it.size }

    companion object {
        const val PLACE_DP = 48f

        /** The width of the menu's button, and of the one that turns the keys. */
        const val BUTTON_DP = 44f
        const val START_DP = 18f
        const val END_DP = 4f

        /** Between the title and the keys, and after them. */
        const val BEFORE_KEYS_DP = 8f
        const val AFTER_KEYS_DP = 4f
    }
}

private const val KEY_DP = 44f

/** Every key in one face may be this narrow. */
private const val KEY_LEAST_DP = 40f

/** What the title keeps beside the first keys, and beside more than those. */
private const val TITLE_LEAST_DP = 64f
private const val TITLE_DP = 96f

// The module's `terminal.extraKeys` description names these and [LAST].
private val START = listOf("ESC", "CTRL", "TAB", ExtraKeys.ARROWS)
private const val LAST = "ENTER"

/**
 * The layout of a bar [width] dp wide. It always has the same few keys; those of the module's [rows] that it lacks stand
 * between them where they fit, and otherwise on faces of their own.
 */
fun barLayout(width: Float, rows: List<List<ExtraKey>>): BarLayout {
    val others = others(rows)
    val few = START.size + 1
    val beside = width - BarLayout.START_DP - BarLayout.END_DP - BarLayout.BEFORE_KEYS_DP - BarLayout.AFTER_KEYS_DP - BarLayout.BUTTON_DP
    val each = (beside - TITLE_DP) / (few + others.size)
    if (each >= KEY_LEAST_DP) return BarLayout(true, minOf(each, KEY_DP), listOf(face(others)))
    val room = beside - BarLayout.BUTTON_DP
    val titled = room - TITLE_LEAST_DP >= few * KEY_DP
    val count = if (titled) maxOf(few, ((room - TITLE_DP) / KEY_DP).toInt()) else few
    return BarLayout(
        titled,
        // The place in the strip stands as near to the bar's start as the menu does to its end.
        key = if (titled) KEY_DP else (room + BarLayout.START_DP - BarLayout.END_DP - BarLayout.PLACE_DP) / few,
        faces = listOf(face(others.take(count - few))) + others.drop(count - few).chunked(count)
    )
}

private fun face(others: List<ExtraKey>) = START.map(::plain) + others + plain(LAST)

private fun plain(name: String) = ExtraKey(name, null, null)

/** The keys of [rows] that the bar doesn't always have, first those that a phone's keyboard has none for. */
private fun others(rows: List<List<ExtraKey>>): List<ExtraKey> = rows.flatten()
    .flatMap { key ->
        val popup = listOfNotNull(key.popup?.let(::plain))
        when {
            isFixed(key) -> popup

            // Held, it's on for other keys instead.
            ExtraKeys.action(key.key) is KeyAction.Toggle -> listOf(key.copy(popup = null)) + popup

            else -> listOf(key)
        }
    }
    .filterNot(::isFixed)
    .distinctBy { (if (isText(it)) it.key else ExtraKeys.canonical(it.key)) to it.popup }
    .sortedBy(::isText)

private fun isFixed(key: ExtraKey) = ExtraKeys.canonical(key.key) in START + LAST

private fun isText(key: ExtraKey) = ExtraKeys.action(key.key) is KeyAction.Text
