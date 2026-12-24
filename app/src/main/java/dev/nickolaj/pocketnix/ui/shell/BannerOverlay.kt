package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.ACTION_CONSOLE
import dev.nickolaj.pocketnix.BANNER_FAILED
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.ui.BannerLine

/**
 * The features' banners, over the top of the page in front without resizing it. Not over the launcher: they would cover
 * the guest's state, so [LauncherPage] has them among its own.
 */
@Composable
internal fun BannerOverlay(vm: Vm, modifier: Modifier = Modifier) {
    val all by vm.ui.banners.collectAsState()
    val strip = vm.strip.strip.collectAsState()
    val overWindow by remember { derivedStateOf { strip.value.focus != Focus.Launcher } }
    val overConsole by remember { derivedStateOf { strip.value.focusedKey?.kind == WindowKind.CONSOLE } }
    val banners = if (overConsole) overConsole(all) else all
    if (banners.isEmpty() || !overWindow) return
    Surface(
        modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shadowElevation = 6.dp
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) { for (b in banners) BannerLine(b) }
    }
}

/** What of [banners] the console's own page shows: it says itself why the VM failed, under where a banner would lie. */
internal fun overConsole(banners: List<Banner>): List<Banner> = banners.filter { it.id != BANNER_FAILED }.map { b -> b.copy(actions = b.actions.filter { it.label != ACTION_CONSOLE }) }
