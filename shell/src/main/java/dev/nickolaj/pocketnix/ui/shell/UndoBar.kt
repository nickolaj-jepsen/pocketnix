package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.core.UndoOffer
import dev.nickolaj.pocketnix.core.guard

/** What the person can take back. It has no height without an [offer]. */
@Composable
internal fun UndoBar(offer: UndoOffer?) {
    AnimatedContent(offer, Modifier.fillMaxWidth(), { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) using null }, Alignment.BottomCenter, label = "undo") { o ->
        if (o != null) {
            Box(Modifier.fillMaxWidth(), Alignment.BottomCenter) {
                Snackbar(
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 560.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    action = {
                        TextButton({ guard("shell: undo") { o.undo() } }, colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor)) { Text("Undo") }
                    }
                ) { Text(o.text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}
