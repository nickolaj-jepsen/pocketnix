package dev.nickolaj.pocketnix.coreui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.agent.ExtraKey
import dev.nickolaj.pocketnix.agent.GuestConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Used until the agent sends the module's rows (Termux's defaults). */
val defaultExtraKeys = listOf(
    listOf(ExtraKey("ESC", null, null), ExtraKey("/", "\\", null), ExtraKey("-", "|", null), ExtraKey("HOME", null, null), ExtraKey("UP", null, null), ExtraKey("END", null, null), ExtraKey("PGUP", null, null)),
    listOf(ExtraKey("TAB", null, null), ExtraKey("CTRL", null, null), ExtraKey("ALT", null, null), ExtraKey("LEFT", null, null), ExtraKey("DOWN", null, null), ExtraKey("RIGHT", null, null), ExtraKey("PGDN", null, null))
)

/** The module's rows, or [defaultExtraKeys] while it has declared none. */
fun extraKeyRows(config: GuestConfig?): List<List<ExtraKey>> = config?.extraKeys?.takeIf { it.isNotEmpty() } ?: defaultExtraKeys

/** The module's extra-keys rows, in the content colour: tap a key, swipe up for its popup, hold to repeat. */
@Composable
fun ExtraKeysBar(rows: List<List<ExtraKey>>, modifiers: Modifiers, revision: Int, onKey: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp)) {
        for (row in rows) {
            Row(Modifier.fillMaxWidth().height(40.dp)) {
                for (key in row) {
                    ExtraKeyButton(key, modifiers, revision, onKey, Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
    }
}

@Composable
private fun ExtraKeyButton(key: ExtraKey, modifiers: Modifiers, revision: Int, onKey: (String) -> Unit, modifier: Modifier) {
    val foreground = LocalContentColor.current
    val scope = rememberCoroutineScope()
    val action = remember(key.key) { ExtraKeys.action(key.key) }
    val modState = (action as? KeyAction.Toggle)?.let { revision.let { _ -> modifiers.state(it.modifier) } }
    val fill = when (modState) {
        Modifiers.State.ONCE -> foreground.copy(alpha = 0.25f)
        Modifiers.State.LOCKED -> foreground.copy(alpha = 0.5f)
        else -> Color.Transparent
    }
    Box(
        modifier
            .padding(1.dp)
            .background(fill, RoundedCornerShape(4.dp))
            .pointerInput(key) {
                val swipe = 24.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var swiped = false
                    var repeated = false
                    var repeat: Job? = null
                    // Holding a key that isn't a modifier repeats it, as a hardware key would.
                    if (action !is KeyAction.Toggle) {
                        repeat = scope.launch {
                            delay(400)
                            repeated = true
                            while (true) {
                                onKey(key.key)
                                delay(50)
                            }
                        }
                    }
                    // The gesture is cancelled when the key changes under the finger (a live config push).
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (down.position.y - change.position.y > swipe && key.popup != null) {
                                swiped = true
                                repeat?.cancel()
                            }
                            if (!change.pressed) break
                        }
                    } finally {
                        repeat?.cancel()
                    }
                    when {
                        swiped -> onKey(key.popup!!)
                        !repeated -> onKey(key.key)
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(key.label ?: ExtraKeys.label(key.key), color = foreground, fontSize = 14.sp, maxLines = 1)
        key.popup?.let {
            Text(
                ExtraKeys.label(it),
                color = foreground.copy(alpha = 0.5f),
                fontSize = 9.sp,
                modifier = Modifier.align(Alignment.TopEnd).padding(end = 3.dp)
            )
        }
    }
}
