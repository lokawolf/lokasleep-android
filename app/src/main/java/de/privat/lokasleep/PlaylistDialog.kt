// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep

import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.MoreExecutors
import de.privat.lokasleep.playback.PlaybackService
import de.privat.lokasleep.playback.PlaylistPage
import de.privat.lokasleep.playback.PlaylistRow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@Composable
internal fun PlaylistDialog(controller: MediaController, revision: Long, current: Int, enabled: Boolean,
    dismiss: () -> Unit, select: (Int) -> Unit) {
    var query by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.playlist_picker)) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(query, { query = it.take(240) }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.playlist_search)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }))
                key(query) {
                    val rows = remember { mutableStateListOf<PlaylistRow>() }
                    var offset by remember { mutableIntStateOf(0) }
                    var failed by remember { mutableStateOf(false) }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 368.dp).weight(1f, fill = false).selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(rows, key = { it.position }) { row ->
                            PlaylistTitleRow(row, current == row.position, enabled) { select(row.position) }
                        }
                        if (offset >= 0) item("more") {
                            LaunchedEffect(offset, failed) {
                                if (!failed) {
                                    val page = loadPage(controller, revision, query, offset)
                                    if (page == null) failed = true
                                    else {
                                        rows.addAll(page.rows)
                                        offset = page.nextOffset
                                    }
                                }
                            }
                            if (failed) TextButton(onClick = { failed = false }) {
                                Text(stringResource(R.string.playlist_retry))
                            } else LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                        }
                        if (offset < 0 && rows.isEmpty()) item {
                            Text(stringResource(R.string.playlist_empty), Modifier.padding(vertical = 12.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } },
        containerColor = MaterialTheme.colorScheme.surface
    )
}

@Composable
private fun PlaylistTitleRow(row: PlaylistRow, selected: Boolean, enabled: Boolean, select: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Surface(color = if (selected) scheme.secondaryContainer else Color.Transparent, shape = shape) {
        Row(Modifier.fillMaxWidth().clip(shape)
            .selectable(selected = selected, enabled = enabled && row.available, role = Role.RadioButton, onClick = select)
            .heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text((row.position + 1).toString(), Modifier.widthIn(min = 27.dp),
                color = if (selected) scheme.primary else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge)
            Column(Modifier.weight(1f)) {
                Text(row.title ?: stringResource(R.string.playlist_untitled), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (row.available) scheme.onSurface else scheme.onSurfaceVariant)
                if (selected || !row.available) Text(
                    stringResource(if (row.available) R.string.playlist_current else R.string.playlist_unavailable),
                    color = if (selected) scheme.primary else scheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private suspend fun loadPage(controller: MediaController, revision: Long, query: String, offset: Int): PlaylistPage? {
    val future = controller.sendCustomCommand(SessionCommand(PlaybackService.PLAYLIST_PAGE, Bundle.EMPTY), Bundle().apply {
        putLong("revision", revision); putString("query", query); putInt("offset", offset)
    })
    val result = suspendCancellableCoroutine<SessionResult?> { continuation ->
        future.addListener({ continuation.resume(runCatching { future.get() }.getOrNull()) }, MoreExecutors.directExecutor())
        continuation.invokeOnCancellation { future.cancel(false) }
    } ?: return null
    if (result.resultCode != SessionResult.RESULT_SUCCESS) return null
    val extras = result.extras
    val positions = extras.getIntArray("positions") ?: return null
    val titles = extras.getStringArrayList("titles") ?: return null
    val available = extras.getBooleanArray("available") ?: return null
    if (positions.size != titles.size || positions.size != available.size) return null
    return PlaylistPage(positions.mapIndexed { i, position ->
        PlaylistRow(position, titles[i].ifBlank { null }, available[i])
    }, extras.getInt("nextOffset", -1))
}
