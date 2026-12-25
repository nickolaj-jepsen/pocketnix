package dev.nickolaj.pocketnix.coreui

import android.view.WindowManager
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import dev.nickolaj.pocketnix.core.guard

// Takes the touches and Back, but not the phone's keyboard, which would close under it.
private val KEEPS_KEYBOARD = PopupProperties(flags = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)

/**
 * A dropdown of [items], whose entries with children open as a page of
 * their own. [items] is read each time it opens. An open keyboard stays.
 */
@Composable
fun PagedMenu(expanded: Boolean, onDismiss: () -> Unit, items: () -> List<MenuAction>) {
    // The page shown, as the path of labels from the top; reset whenever the menu closes.
    var page by remember(expanded) { mutableStateOf<List<String>>(emptyList()) }
    val top = remember(expanded) { if (expanded) items() else emptyList() }
    // One for each page: a page opens at its first entry, and the way back is to where the person was.
    val scrolls = remember(expanded) { HashMap<List<String>, ScrollState>() }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, scrollState = scrolls.getOrPut(page) { ScrollState(0) }, properties = KEEPS_KEYBOARD) {
        var shown = top
        for (label in page) shown = shown.firstOrNull { it.label == label }?.children ?: shown
        if (page.isNotEmpty()) {
            DropdownMenuItem(text = { Text("‹ ${page.last()}") }, onClick = { page = page.dropLast(1) })
        }
        for (a in shown) {
            if (a.divided) HorizontalDivider(Modifier.padding(vertical = 8.dp))
            DropdownMenuItem(
                text = { Text(if (a.children.isNotEmpty()) "${a.label} ›" else a.label) },
                enabled = a.enabled,
                onClick = {
                    if (a.children.isNotEmpty()) {
                        page = page + a.label
                    } else {
                        onDismiss()
                        guard("menu: ${a.label}") { a.run() }
                    }
                }
            )
        }
    }
}
