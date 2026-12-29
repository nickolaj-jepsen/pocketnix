package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.nickolaj.pocketnix.BuildConfig
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.FullScreenSheet
import dev.nickolaj.pocketnix.coreui.SectionCard
import dev.nickolaj.pocketnix.coreui.SheetLinkRow

private const val ASSETS_DIR = "licences"

/** One row of `licences/index.tsv`; [texts] are paths under that directory. The third-party-notices plugin renders it. */
internal data class Notice(
    val name: String,
    val version: String,
    val licence: String,
    val upstream: String,
    val carried: String,
    val texts: List<String>
)

/** The rows of an `index.tsv`: name, version, licence, upstream, how it's carried, its files, its texts. */
internal fun parseNotices(tsv: String): List<Notice> = tsv.lineSequence().filter { it.isNotEmpty() }.map { line ->
    val f = line.split('\t')
    Notice(f[0], f[1], f[2], f[3], f[4], f[6].split(',').filter { it.isNotEmpty() })
}.toList()

/** Where the release of [version] publishes QEMU's source, beside its APK. */
internal fun qemuSourceUrl(version: String): String = Wire.RELEASE_URL_FORMAT.format(version) + Wire.RELEASE_QEMU_SOURCE_FORMAT.format(version)

/** What the app carries and under which licences, each with its texts. */
@Composable
fun LicencesDialog(onDismiss: () -> Unit) {
    val assets = LocalContext.current.assets
    val notices = remember { parseNotices(assets.open("$ASSETS_DIR/index.tsv").bufferedReader().use { it.readText() }) }
    var open by remember { mutableStateOf<Notice?>(null) }
    val shown = open
    FullScreenSheet(
        title = shown?.name ?: "Licences",
        onDismiss = onDismiss,
        dismissLabel = "Close",
        onBack = shown?.let { { open = null } }
    ) {
        if (shown == null) {
            NoticeList(notices, Modifier.weight(1f)) { open = it }
        } else {
            val texts = remember(shown) {
                shown.texts.map { assets.open("$ASSETS_DIR/$it").bufferedReader().use { r -> r.readText() } }
            }
            NoticeTexts(shown, texts, Modifier.weight(1f))
        }
    }
}

@Composable
private fun NoticeList(notices: List<Notice>, modifier: Modifier, onOpen: (Notice) -> Unit) {
    val uri = LocalUriHandler.current
    val source = remember { qemuSourceUrl(BuildConfig.VERSION_NAME.removeSuffix("-debug")) }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            SectionCard {
                Column(Modifier.fillMaxWidth().clickable { guard("opening QEMU's source") { uri.openUri(source) } }.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "This app carries a modified QEMU: its row lists the changes. Its source is published beside the APK:",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        items(notices) { notice ->
            SectionCard {
                SheetLinkRow(
                    label = listOf(notice.name, notice.version).filter { it.isNotEmpty() }.joinToString(" "),
                    detail = notice.licence,
                    onClick = { onOpen(notice) }
                )
            }
        }
    }
}

@Composable
private fun NoticeTexts(notice: Notice, texts: List<String>, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    SelectionContainer(modifier) {
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                SectionCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(notice.licence, style = MaterialTheme.typography.titleMedium)
                        Text(notice.upstream, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        Text(notice.carried, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
            items(texts) {
                SectionCard {
                    Text(it, Modifier.padding(14.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
