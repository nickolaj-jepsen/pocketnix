package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobValues
import kotlinx.coroutines.flow.StateFlow

/** The terminal's user settings, [textSize] (as [TextSize] has it) and [keepScreenOn], in [values] under the knobs the app declares. */
class TerminalSettings(private val values: KnobValues, private val textSizeKnob: Knob<Int>, private val keepScreenOnKnob: Knob<Boolean>) {
    var textSize: Int
        get() = values[textSizeKnob]
        set(px) {
            values[textSizeKnob] = px
        }

    val textSizeFlow: StateFlow<Int> get() = values.flow(textSizeKnob)

    val keepScreenOn: Boolean get() = values[keepScreenOnKnob]

    val keepScreenOnFlow: StateFlow<Boolean> get() = values.flow(keepScreenOnKnob)
}
