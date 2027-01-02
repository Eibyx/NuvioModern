package com.nuvio.tv.ui.screens.stream

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.nuvio.tv.core.cloud.CloudLibraryCheck
import com.nuvio.tv.core.cloud.CloudLibraryItemType
import com.nuvio.tv.core.cloudstorage.LibraryShelf
import com.nuvio.tv.core.cloudstorage.cloudFormatBytes
import com.nuvio.tv.core.util.tr
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.kai.Dialog
import com.nuvio.tv.ui.kai.KaiFullPage
import com.nuvio.tv.ui.kai.KaiOption
import com.nuvio.tv.ui.kai.KaiPill
import com.nuvio.tv.ui.kai.kaiInk
import com.nuvio.tv.ui.screens.settings.SettingsDetailHeader

/**
 * Everything kept in TorBox, to choose by hand what the search by name did not find. What looks
 * like the title being watched comes first. The chosen file plays as that episode or movie.
 */
@Composable
internal fun TorboxLibraryDialog(viewModel: StreamScreenViewModel, onPick: (Stream) -> Unit, onDismiss: () -> Unit) {
    var shelves by remember { mutableStateOf<List<LibraryShelf>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<LibraryShelf?>(null) }
    var lastOpen by remember { mutableStateOf<String?>(null) }
    var check by remember { mutableStateOf<CloudLibraryCheck?>(null) }
    val shelvesState = rememberLazyListState()

    LaunchedEffect(attempt) {
        failed = false
        shelves = null
        check = null
        val read = viewModel.libraryShelves()
        failed = read == null
        shelves = read
        if (read.isNullOrEmpty()) check = viewModel.libraryCheck()
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        KaiFullPage {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 820.dp)
                    .fillMaxWidth()
                    .padding(start = 32.dp, end = 32.dp, top = 32.dp)
            ) {
                val shelf = open
                val all = shelves
                BackHandler(enabled = shelf != null) { open = null }
                SettingsDetailHeader(
                    title = viewModel.libraryLabel.orEmpty(),
                    subtitle = shelf?.item?.name
                        ?: tr("Elige lo que quieres ver. Arriba está lo que más se parece.", "Choose what to watch. What looks most like it is at the top.")
                )
                when {
                    failed || all?.isEmpty() == true -> Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 18.dp)) {
                        Note(
                            if (failed) {
                                tr("TorBox no entregó tu lista completa.", "TorBox did not give your whole list.")
                            } else {
                                tr("No hay videos listos en la cuenta de TorBox de esta TV.", "There are no videos ready in the TorBox account of this TV.")
                            }
                        )
                        check?.let { Answers(it) }
                        KaiPill(
                            text = tr("Reintentar", "Try again"),
                            icon = Icons.Rounded.Refresh,
                            onClick = { attempt++ },
                            height = 38.dp,
                            modifier = Modifier.takesFocus(true)
                        )
                    }
                    all == null -> Note(tr("Leyendo tu lista", "Reading your list"), Modifier.padding(top = 18.dp))
                    shelf != null -> {
                        val first = shelf.files.indexOf(shelf.wanted).coerceAtLeast(0)
                        LazyColumn(
                            state = rememberLazyListState(initialFirstVisibleItemIndex = (first - 2).coerceAtLeast(0)),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(vertical = 16.dp)
                        ) {
                            itemsIndexed(shelf.files, key = { index, file -> "$index:${file.stableKey}" }) { index, file ->
                                KaiOption(
                                    name = file.name.substringAfterLast('/'),
                                    explanation = file.sizeBytes?.takeIf { it > 0 }?.let(::cloudFormatBytes),
                                    icon = Icons.Rounded.Movie,
                                    value = thisOne(file == shelf.wanted),
                                    onClick = { onPick(viewModel.libraryStream(shelf.item, file)) },
                                    modifier = Modifier.takesFocus(index == first)
                                )
                            }
                        }
                    }
                    else -> LazyColumn(
                        state = shelvesState,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(vertical = 16.dp)
                    ) {
                        val back = all.indexOfFirst { it.item.stableKey == lastOpen }.coerceAtLeast(0)
                        itemsIndexed(all, key = { index, it -> "$index:${it.item.stableKey}" }) { index, it ->
                            val only = it.files.singleOrNull()
                            KaiOption(
                                name = it.item.name,
                                explanation = listOfNotNull(
                                    it.files.size.takeIf { count -> count > 1 }?.let { count -> tr("$count videos", "$count videos") },
                                    it.files.sumOf { file -> file.sizeBytes ?: 0L }.takeIf { size -> size > 0 }?.let(::cloudFormatBytes)
                                ).joinToString(", ").ifBlank { null },
                                icon = if (only == null) Icons.Rounded.Folder else Icons.Rounded.Movie,
                                value = thisOne(it.wanted != null),
                                onClick = {
                                    if (only != null) {
                                        onPick(viewModel.libraryStream(it.item, only))
                                    } else {
                                        lastOpen = it.item.stableKey
                                        open = it
                                    }
                                },
                                modifier = Modifier.takesFocus(index == back)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Which account it is and what each list of TorBox has, to know why nothing is shown. */
@Composable
private fun Answers(check: CloudLibraryCheck) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        check.account?.let { Note(tr("Cuenta conectada: $it", "Connected account: $it")) }
        check.lists.forEach { list ->
            val name = when (list.type) {
                CloudLibraryItemType.WebDownload -> tr("Descargas web", "Web downloads")
                CloudLibraryItemType.Usenet -> "Usenet"
                else -> "Torrents"
            }
            val answer = list.error ?: if (list.total == 0) {
                tr("nada guardado", "nothing kept")
            } else {
                tr("${list.total} guardados, ${list.ready} listos para ver", "${list.total} kept, ${list.ready} ready to watch")
            }
            Note("$name: $answer")
        }
    }
    Note(
        if (check.nothingKept) {
            tr(
                "Si en TorBox sí tienes archivos, están en otra cuenta. Conecta esta TV con esa cuenta en Ajustes, Servicios debrid.",
                "If you do have files in TorBox, they are in another account. Connect this TV to that account in Settings, Debrid services."
            )
        } else {
            tr(
                "Lo que aún se descarga aparece al terminar, y los .zip, .rar y .7z no se pueden reproducir.",
                "What is still downloading shows up when it ends, and .zip, .rar and .7z files cannot be played."
            )
        }
    )
}

@Composable
private fun thisOne(yes: Boolean): String? = if (yes) tr("Este parece", "Looks like this one") else null

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text = text, color = kaiInk().copy(alpha = 0.8f), modifier = modifier)
}

/** The row with the focus when the page opens. */
@Composable
private fun Modifier.takesFocus(yes: Boolean): Modifier {
    if (!yes) return this
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { requester.requestFocus() } }
    return this.focusRequester(requester)
}
