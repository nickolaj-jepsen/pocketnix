package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.ACTION_CONSOLE
import dev.nickolaj.pocketnix.BANNER_FAILED
import dev.nickolaj.pocketnix.BANNER_SLOW_BOOT
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.ui.BannerLine

/**
 * The features' banners, over the top of the page in front, which makes room for those that stay ([BannerRoom]). Not over
 * the launcher: they would cover the guest's state, so [LauncherPage] has them among its own.
 */
@Composable
internal fun BannerOverlay(vm: Vm, modifier: Modifier = Modifier) {
    val all by vm.ui.banners.collectAsState()
    val strip = vm.strip.strip.collectAsState()
    val overWindow by remember { derivedStateOf { strip.value.focus != Focus.Launcher } }
    val overConsole by remember { derivedStateOf { strip.value.focusedKey?.kind == WindowKind.CONSOLE } }
    val banners = if (overConsole) overConsole(all) else all
    AnimatedVisibility(
        visible = banners.isNotEmpty() && overWindow,
        modifier = modifier.fillMaxWidth(),
        enter = fadeIn(tween(150)) + slideInVertically(tween(180)) { -it / 3 },
        exit = fadeOut(tween(120)) + slideOutVertically(tween(120)) { -it / 3 }
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (b in banners) BannerLine(b, elevation = 4.dp)
        }
    }
}

/**
 * What of [banners] the console's own page shows: it says itself why the VM failed, under where a banner would lie, and the
 * lines of a slow boot need the room more than the note about it, which the launcher has too.
 */
internal fun overConsole(banners: List<Banner>): List<Banner> = banners.filter { it.id != BANNER_FAILED && it.id != BANNER_SLOW_BOOT }.map { b -> b.copy(actions = b.actions.filter { it.label != ACTION_CONSOLE }) }
