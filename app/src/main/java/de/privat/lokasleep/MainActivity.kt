// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep

import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import de.privat.lokasleep.links.YoutubeLinks
import de.privat.lokasleep.playback.PlaybackService
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[ListenModel::class.java] }
    private val languagePreferences by lazy { AppLanguage.preferences(this) }
    private var language by mutableStateOf<AppLanguage?>(null)
    private var controller by mutableStateOf<MediaController?>(null)
    private var future: ListenableFuture<MediaController>? = null
    private var showIntro by mutableStateOf(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        language = AppLanguage.selected(languagePreferences)
        showIntro = savedInstanceState == null && intent?.action == Intent.ACTION_MAIN &&
            intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true
        // Android 12+: nur ein dunkler Systemhintergrund, kein zweites Logo davor.
        if (Build.VERSION.SDK_INT >= 31) splashScreen.setOnExitAnimationListener { it.remove() }
        if (!model.initialized) {
            model.input = savedInstanceState?.getString("input").orEmpty()
            model.editing = savedInstanceState?.getBoolean("editing") == true
            model.initialized = true
        }
        receive(intent)
        setContent {
            val selectedLanguage = language
            val configuration = LocalConfiguration.current
            val appResources = remember(selectedLanguage, configuration) {
                (selectedLanguage ?: AppLanguage.GERMAN).resources(this)
            }
            CompositionLocalProvider(LocalResources provides appResources) {
                MaterialTheme(colorScheme = darkColorScheme(
                    primary = Color(0xFF8BBFFF), onPrimary = Color(0xFF10243F), background = Color(0xFF10151F),
                    surface = Color(0xFF1A2230), onSurface = Color(0xFFE9EEF7), onBackground = Color(0xFFE9EEF7),
                    onSurfaceVariant = Color(0xFFB3C0D1), secondaryContainer = Color(0xFF203149))) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize()) {
                            if (selectedLanguage != null) {
                                SleepScreen(model, controller, selectedLanguage, ::chooseLanguage, ::confirm,
                                    ::resume, ::cancel, ::dispatchIfReady, ::connect)
                            } else if (!showIntro) {
                                LanguageDialog(null, ::chooseLanguage)
                            }
                            if (showIntro) StartIntro { showIntro = false }
                        }
                    }
                }
            }
        }
    }

    private fun chooseLanguage(choice: AppLanguage) {
        languagePreferences.edit { putString(AppLanguage.KEY, choice.tag) }
        language = choice
    }
    override fun onStart() {
        super.onStart()
        connect()
    }
    private fun connect() {
        if (controller != null || future != null) return
        val pending = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(changed: MediaController, extras: Bundle) {
                    if (controller === changed) model.restingExtras = Bundle(extras)
                }
                override fun onDisconnected(disconnected: MediaController) {
                    if (controller !== disconnected) return
                    // Ein getrennter MediaController liefert bereits leere Extras.
                    model.restingExtras = Bundle(model.restingExtras).apply {
                        putBoolean("preparing", false); putBoolean("timerActive", false); putBoolean("timerStopped", false)
                        putLong("playlistRevision", 0)
                    }
                    model.discardPending(); controller = null
                    future?.let { MediaController.releaseFuture(it) }; future = null
                }
            }).buildAsync()
        future = pending
        pending.addListener({
            if (future === pending) {
                controller = runCatching { pending.get() }.getOrNull()
                controller?.let { model.restingExtras = Bundle(it.sessionExtras) }
                if (controller == null) {
                    model.discardPending(); model.commandError = true; model.editing = true
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }
    override fun onStop() {
        showIntro = false
        // Ein ungesendeter Auftrag darf nach späterem normalem Öffnen nicht überraschend starten.
        // Ein Konfigurationswechsel behält ihn im ViewModel, ohne ihn doppelt zu senden.
        if (!isChangingConfigurations) model.discardPending()
        controller = null
        future?.let { MediaController.releaseFuture(it) }; future = null
        super.onStop()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("input", model.input)
        outState.putBoolean("editing", model.editing)
        super.onSaveInstanceState(outState)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); showIntro = false; setIntent(intent); receive(intent)
    }
    private fun receive(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain" && intent.hasExtra(Intent.EXTRA_TEXT)) {
            model.edit(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
            model.editing = true
            // Eine spätere Activity-Neuerstellung soll keine alte Teilen-Absicht wiederholen.
            intent.removeExtra(Intent.EXTRA_TEXT)
        }
    }

    private fun confirm(value: String) { if (model.confirm(value)) { connect(); dispatchIfReady() } }
    private fun resume() { model.resume(); connect(); dispatchIfReady() }

    private fun dispatchIfReady() {
        val connected = controller ?: return
        val request = model.starts.takeWhenReady(connected.sessionExtras.getBoolean("ready")) ?: return
        model.queued = false
        val action = if (request.text == null) PlaybackService.RESUME else PlaybackService.START
        val result = connected.sendCustomCommand(SessionCommand(action, Bundle.EMPTY),
            Bundle().apply { request.text?.let { putString("link", it) } })
        result.addListener({
            if (model.starts.finish(request)) {
                model.commandError = runCatching { result.get().resultCode != SessionResult.RESULT_SUCCESS }.getOrDefault(true)
                if (model.commandError) model.editing = true
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun cancel() {
        model.cancel()
        controller?.sendCustomCommand(SessionCommand(PlaybackService.CANCEL, Bundle.EMPTY), Bundle.EMPTY)
    }
}

@Composable
private fun SleepScreen(model: ListenModel, controller: MediaController?, language: AppLanguage,
    chooseLanguage: (AppLanguage) -> Unit, start: (String) -> Unit,
    resume: () -> Unit, cancel: () -> Unit, dispatchIfReady: () -> Unit, connect: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var tick by remember { mutableIntStateOf(0) }
    var about by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var pickingLanguage by remember { mutableStateOf(false) }
    var timerDialog by remember { mutableStateOf(false) }
    var timerMinutes by remember { mutableIntStateOf(30) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    // Die vorhandene Zustandsabfrage bemerkt auch die asynchrone Speicher-/Controllerbereitschaft.
    // takeWhenReady verbraucht den Auftrag vor dem Senden, unabhängig von Recomposition.
    LaunchedEffect(controller) { while (true) { dispatchIfReady(); tick++; delay(400) } }
    @Suppress("UNUSED_VARIABLE") val redraw = tick
    val extras = controller?.sessionExtras ?: model.restingExtras
    val serviceStatus = extras.getInt("statusResource").takeIf { it != 0 }?.let(resources::getString).orEmpty()
    val listRevision = extras.getLong("playlistRevision")
    val listPosition = extras.getInt("playlistPosition", -1)
    var pickingTitle by remember(controller, listRevision) { mutableStateOf(false) }
    val preparing = extras.getBoolean("preparing")
    val busy = preparing || model.queued
    val active = controller?.currentMediaItem
    val duration = (controller?.duration ?: 0).takeIf { it != C.TIME_UNSET && it > 0 } ?: extras.getLong("duration")
    val position = (controller?.currentPosition ?: 0).coerceAtLeast(0)
    val lastId = extras.getString("lastId")
    val lastPosition = extras.getLong("lastPosition")
    val timerStopped = extras.getBoolean("timerStopped")
    val showResume = !busy && lastId != null && (active == null || timerStopped)
    val showLinkAction = active != null || busy || model.editing
    val showPlaylistAction = !busy && controller != null && listRevision != 0L
    val positionLabel = stringResource(R.string.position)
    fun confirmInput(value: String) {
        start(value)
        if (!model.invalid) { keyboard?.hide(); focus.clearFocus() }
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
        .imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.app_name), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { settings = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings))
            }
        }
        if (showLinkAction || showPlaylistAction) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val minActionWidth = 112.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
                val actionSize = Modifier.weight(1f).widthIn(min = minActionWidth).heightIn(min = 48.dp)
                val actionPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                if (showLinkAction) FilledTonalButton(onClick = {
                    model.discardPending()
                    model.editing = !model.editing
                    if (!model.editing) {
                        keyboard?.hide()
                        focus.clearFocus()
                    }
                }, modifier = actionSize, contentPadding = actionPadding) {
                    Text(stringResource(if (model.editing) R.string.hide_link else R.string.other_link), textAlign = TextAlign.Center)
                }
                if (showPlaylistAction) Button(onClick = { pickingTitle = true },
                    modifier = actionSize, contentPadding = actionPadding) {
                    Text(stringResource(R.string.playlist_picker), textAlign = TextAlign.Center)
                }
            }
        }
        if (model.editing || (active == null && !busy)) SleepCard {
            OutlinedTextField(model.input, model::edit, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.link_label)) }, placeholder = { Text(stringResource(R.string.link_placeholder)) },
                shape = RoundedCornerShape(16.dp), singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { confirmInput(model.input) }, onDone = { confirmInput(model.input) },
                    onSend = { confirmInput(model.input) }), isError = model.invalid)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    val value = runCatching { clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() }.getOrNull().orEmpty()
                    model.edit(value)
                    confirmInput(model.input)
                }, modifier = Modifier.weight(1.9f).heightIn(min = 48.dp), contentPadding = PaddingValues(8.dp)) {
                    Text(stringResource(R.string.paste))
                }
                // Für den bereits geladenen Titel bleibt die Playersteuerung die einzige sichtbare Play-Aktion.
                if (active == null || YoutubeLinks.parse(model.input)?.videoId != active.mediaId) {
                    Button(onClick = { confirmInput(model.input) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(8.dp)) {
                        Text(stringResource(R.string.start))
                    }
                }
            }
            if (model.invalid) Text(stringResource(R.string.error_link), color = MaterialTheme.colorScheme.error)
        }
        FilledTonalButton(onClick = { connect(); timerDialog = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(if (extras.getBoolean("timerActive")) resources.getString(R.string.timer_remaining,
                time(extras.getLong("timerRemaining") + 999)) else resources.getString(R.string.timer_off))
        }
        if (showResume) SleepCard {
            Text(stringResource(R.string.last), style = MaterialTheme.typography.labelLarge)
            Button(onClick = resume, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.resume, time(lastPosition)))
            }
            Text(extras.getString("lastTitle").orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium)
            extras.getIntArray("lastPlaylistNumbers")?.let {
                Text(resources.playlistLabel(it), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val state = when {
            model.commandError -> resources.getString(R.string.error_source)
            model.queued -> resources.getString(R.string.state_connecting)
            preparing -> resources.getString(R.string.state_preparing)
            timerStopped -> resources.getString(R.string.timer_finished)
            model.canceled && active == null -> resources.getString(R.string.state_canceled)
            controller?.playerError != null -> serviceStatus
            controller?.playbackState == Player.STATE_ENDED -> resources.getString(R.string.state_ended)
            controller?.isPlaying == true -> resources.getString(R.string.state_playing)
            controller?.playbackState == Player.STATE_BUFFERING -> resources.getString(R.string.state_buffering)
            active != null -> resources.getString(R.string.state_paused)
            else -> serviceStatus
        }
        if (!busy) Text(state, color = if (model.commandError || !extras.getString("problem").isNullOrBlank())
            MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (busy) SleepCard {
            Text(extras.getString("loadingTitle").takeUnless { it.isNullOrBlank() }
                ?: stringResource(R.string.state_preparing), style = MaterialTheme.typography.titleMedium,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            OutlinedButton(onClick = cancel, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.cancel))
            }
        }
        if (extras.getBoolean("storeError")) Text(stringResource(R.string.error_store), color = MaterialTheme.colorScheme.error)
        val playlistNote = extras.getInt("playlistNoteResource")
        if (!busy && playlistNote != 0) Text(resources.getString(playlistNote),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (active != null && !timerStopped && !busy) SleepCard {
            Text(active.mediaMetadata.title?.toString().orEmpty(), style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(active.mediaMetadata.artist?.toString().orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (listPosition >= 0) extras.getIntArray("playlistNumbers")?.let {
                Text(resources.playlistLabel(it), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Slider(value = dragging ?: position.toFloat().coerceIn(0f, duration.toFloat().coerceAtLeast(1f)),
                onValueChange = { dragging = it }, onValueChangeFinished = { dragging?.let { controller.seekTo(it.toLong()) }; dragging = null },
                valueRange = 0f..duration.toFloat().coerceAtLeast(1f), enabled = duration > 0 && !busy,
                modifier = Modifier.semantics { contentDescription = positionLabel })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(time(position)); Text(time(duration)) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { controller.seekBack() }, enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(4.dp)) { Text(stringResource(R.string.back)) }
                Button(onClick = { if (controller.playWhenReady) controller.pause() else controller.play() },
                    enabled = !busy, modifier = Modifier.weight(1.6f).heightIn(min = 48.dp), contentPadding = PaddingValues(4.dp)) {
                    Text(stringResource(if (controller.playWhenReady) R.string.pause else R.string.play))
                }
                OutlinedButton(onClick = { controller.seekForward() }, enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(4.dp)) { Text(stringResource(R.string.forward)) }
            }
            if (extras.getBoolean("hasPlaylist")) FilledTonalButton(onClick = {
                controller.sendCustomCommand(SessionCommand(PlaybackService.NEXT, Bundle.EMPTY), Bundle().apply {
                    putString("fromId", active.mediaId); putInt("fromPosition", listPosition)
                })
            }, enabled = extras.getBoolean("canNext") && !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.next_title)) }
        }
    }
    if (pickingTitle && controller != null) PlaylistDialog(controller, listRevision, listPosition, enabled = !busy,
        dismiss = { pickingTitle = false }, select = { position ->
            controller.sendCustomCommand(SessionCommand(PlaybackService.SELECT_TITLE, Bundle.EMPTY), Bundle().apply {
                putLong("revision", listRevision); putInt("position", position)
            })
            pickingTitle = false
        })
    if (timerDialog) TimerDialog(timerMinutes, dismiss = { timerDialog = false }, set = { minutes ->
            timerMinutes = minutes
            controller?.sendCustomCommand(SessionCommand(PlaybackService.TIMER, Bundle.EMPTY),
                Bundle().apply { putInt("minutes", minutes) })
            timerDialog = false
        }, disable = {
            controller?.sendCustomCommand(SessionCommand(PlaybackService.TIMER, Bundle.EMPTY), Bundle().apply { putInt("minutes", 0) })
            timerDialog = false
        })
    if (settings) AlertDialog(
        onDismissRequest = { settings = false },
        title = { Text(stringResource(R.string.settings)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TextButton(onClick = { settings = false; pickingLanguage = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.language_setting, language.label))
                }
                TextButton(onClick = { settings = false; about = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.about))
                }
            }
        },
        confirmButton = { TextButton(onClick = { settings = false }) { Text(stringResource(R.string.close)) } })
    if (pickingLanguage) LanguageDialog(language, { choice ->
        chooseLanguage(choice)
        pickingLanguage = false
    }, { pickingLanguage = false })
    if (about) AlertDialog(onDismissRequest = { about = false }, title = { Text(stringResource(R.string.about)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.tagline))
            val versionLabel = if (BuildConfig.DEBUG) R.string.test_version else R.string.release_version
            Text(stringResource(versionLabel, BuildConfig.VERSION_NAME))
            Text(stringResource(R.string.note))
            Text(stringResource(R.string.about_text))
        } },
        confirmButton = { TextButton(onClick = { about = false }) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun LanguageDialog(current: AppLanguage?, choose: (AppLanguage) -> Unit, dismiss: () -> Unit = {}) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (current == null) R.string.language_first else R.string.language_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppLanguage.entries.forEach { choice ->
                    FilledTonalButton(onClick = { choose(choice) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .semantics { if (current != null) selected = choice == current }) {
                        Text(choice.label)
                    }
                }
            }
        },
        confirmButton = {
            if (current != null) TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        })
}

@Composable
private fun SleepCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

fun time(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
}
