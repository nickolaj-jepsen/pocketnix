package dev.nickolaj.pocketnix.coreui

import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import dev.nickolaj.pocketnix.core.guard

// Takes the touches and Back, but not the phone's keyboard, which would close under it.
private val KEEPS_KEYBOARD = PopupProperties(flags = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)

private val MENU_SHAPE = RoundedCornerShape(16.dp)

/** The menu's top, or the page [title] opened, with its entries as they were then and how far down it is scrolled. */
private class Page(val title: String?, val items: List<MenuAction>) {
    val scroll = ScrollState(0)
}

/**
 * A dropdown of [items], where an entry that [opens][MenuAction.opens] shows a
 * page of its own. [items] is read each time it opens. An open keyboard stays.
 */
@Composable
fun PagedMenu(expanded: Boolean, onDismiss: () -> Unit, items: () -> List<MenuAction>) {
    // The way from the top to the page shown.
    var pages by remember(expanded) { mutableStateOf(listOf(Page(null, if (expanded) items() else emptyList()))) }
    val page = pages.last()
    val colors = MaterialTheme.colorScheme
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        scrollState = page.scroll,
        shape = MENU_SHAPE,
        containerColor = colors.surfaceContainerHigh,
        properties = KEEPS_KEYBOARD
    ) {
        if (page.title != null) {
            DropdownMenuItem(
                text = { Text(page.title, fontWeight = FontWeight.Medium) },
                leadingIcon = { Canvas(Modifier.size(20.dp)) { chevronGlyph(colors.onSurfaceVariant, 270f) } },
                onClick = { pages = pages.dropLast(1) }
            )
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
        }
        val anyChecked = page.items.any { it.checked }
        for (a in page.items) {
            if (a.divided) HorizontalDivider(Modifier.padding(vertical = 6.dp), color = colors.outlineVariant)
            DropdownMenuItem(
                text = { Text(a.label) },
                leadingIcon = if (anyChecked) {
                    {
                        if (a.checked) Canvas(Modifier.size(20.dp)) { checkGlyph(colors.primary) }
                    }
                } else {
                    null
                },
                trailingIcon = if (a.opens || a.leaves) {
                    { Canvas(Modifier.size(20.dp)) { chevronGlyph(colors.onSurfaceVariant, 90f) } }
                } else {
                    null
                },
                enabled = a.enabled,
                onClick = {
                    if (a.opens) {
                        guard("menu: ${a.label}") { pages = pages + Page(a.label, a.open()) }
                    } else {
                        onDismiss()
                        guard("menu: ${a.label}") { a.run() }
                    }
                }
            )
        }
    }
}
