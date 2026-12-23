package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nickolaj.pocketnix.Vm

/** What stands under the zoomed strip: search, and a few apps. [close] ends the overview once something was opened. */
@Composable
internal fun OverviewPane(vm: Vm, close: () -> Unit, modifier: Modifier = Modifier) = Unit
