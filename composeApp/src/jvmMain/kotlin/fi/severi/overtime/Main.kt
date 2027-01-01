package fi.severi.overtime

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.window.WindowPosition
import fi.severi.overtime.model.WindowBounds
import java.awt.Dimension
import java.awt.Frame
import javax.swing.Timer
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Window as AwtWindow
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import kotlin.math.roundToInt
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import fi.severi.overtime.data.FileStore
import fi.severi.overtime.data.Repository
import fi.severi.overtime.player.VlcInstall
import fi.severi.overtime.player.VlcMissingException
import fi.severi.overtime.player.VlcPlayer
import fi.severi.overtime.ui.App
import fi.severi.overtime.ui.ShortcutGuard
import fi.severi.overtime.model.AppSettings
import fi.severi.overtime.player.REWIND_STEP_MS
import fi.severi.overtime.ui.OvertimeTheme
import fi.severi.overtime.ui.contentColorFor
import fi.severi.overtime.ui.isLightColor
import fi.severi.overtime.ui.sidebarColorOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.Image

private const val GUIDE_STEP_MS = 30 * 60_000L

/** Smallest window, frame included (590 is where the wrapped player controls just fit). */
private const val MIN_WINDOW_WIDTH = 590
private const val MIN_WINDOW_HEIGHT = 480

/** Time for the window to leave fullscreen before it is maximised again. */
private const val FULLSCREEN_EXIT_SETTLE_MS = 150L

/** True when a usable part of the saved window lies on a connected screen (a monitor may have been unplugged). */
internal fun isOnScreen(b: WindowBounds): Boolean = runCatching {
    // AWT screen bounds use the same scaled units as Compose's dp window position.
    val rect = Rectangle(b.x, b.y, b.width, b.height)
    GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any { device ->
        val visible = device.defaultConfiguration.bounds.intersection(rect)
        visible.width >= 200 && visible.height >= 100
    }
}.getOrDefault(false)

/**
 * After the window comes back from picture-in-picture, makes sure its title bar isn't left above the top
 * of the screen (it can be, if the window came back un-maximised at its maximised bounds).
 */
private fun keepTitleBarOnScreen(window: Frame) {
    Timer(TITLE_BAR_CHECK_DELAY_MS) {
        if (window.extendedState and Frame.MAXIMIZED_BOTH != 0 || window.isUndecorated) return@Timer
        val screen = window.graphicsConfiguration?.bounds ?: return@Timer
        if (window.y < screen.y) window.setLocation(window.x, screen.y)
    }.apply { isRepeats = false }.start()
}

/** Time for the window to finish restoring before its position is checked. */
private const val TITLE_BAR_CHECK_DELAY_MS = 300

/** Window and taskbar icon; the exe and installer use composeApp/icons/overtime.ico. */
private fun loadAppIcon(): Painter? = runCatching {
    val bytes = object {}.javaClass.getResourceAsStream("/overtime_icon.png")!!.use { it.readBytes() }
    BitmapPainter(Image.makeFromEncoded(bytes).toComposeImageBitmap())
}.getOrNull()

/** A held play / pause key is let go when [window] loses the keyboard: its key-up goes elsewhere. */
@Composable
internal fun ReleaseKeyOnFocusLoss(window: AwtWindow, vm: AppViewModel) {
    DisposableEffect(window, vm) {
        val listener = object : WindowAdapter() {
            override fun windowLostFocus(e: WindowEvent?) = vm.playPauseKey.cancel()
        }
        window.addWindowFocusListener(listener)
        onDispose { window.removeWindowFocusListener(listener) }
    }
}

/** Shown instead of the app when VLC is missing or won't start. */
@Composable
private fun PlayerMissing(problem: Throwable?, onRetry: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        ) {
            Text(
                problem?.message ?: "Could not start the video player.",
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 480.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRetry, shapes = ButtonDefaults.shapes()) { Text("Try again") }
                if (problem is VlcMissingException) {
                    Button(onClick = { uriHandler.openUri(VlcInstall.DOWNLOAD_URL) }, shapes = ButtonDefaults.shapes()) { Text("Download VLC") }
                }
            }
        }
    }
}

/** [args]: Windows passes the file's path when a video is opened with Overtime. */
fun main(args: Array<String>) {
    StartupLog.mark("java")
    ErrorLog.install()
    val file = args.map(::File).firstOrNull { it.isFile }?.absolutePath
    val opened = Channel<String>(Channel.UNLIMITED)
    val instance = SingleInstance(File(FileStore().directory))
    // Already running: the file plays there, and this start is done.
    if (!instance.claim { opened.trySend(it) } && file != null && instance.send(file)) return
    runApp(file, opened)
}

/** [file] is played at start; those arriving in [opened] when they're opened while the app runs. */
private fun runApp(file: String?, opened: ReceiveChannel<String>) = application {
    // Try again, after installing VLC, starts everything afresh.
    var attempt by remember { mutableStateOf(0) }
    key(attempt) { OvertimeApp(file, opened, onRetry = { attempt++ }) }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ApplicationScope.OvertimeApp(file: String?, opened: ReceiveChannel<String>, onRetry: () -> Unit) {
    val appIcon = remember { loadAppIcon() }
    val repo = remember { Repository(FileStore()) }
    // VLC takes the subtitle look at start-up, so it comes from the saved settings.
    val playerResult = remember { runCatching { repo.loadSettings().let { VlcPlayer(it.subtitles, it.audio) } }.also { StartupLog.mark("vlc") } }
    // Settings, sources and the cached channel lists.
    val vm = remember { playerResult.getOrNull()?.let { AppViewModel(repo, it, file) }.also { StartupLog.mark("data") } }

    val saved = remember { vm?.settings?.value?.window }
    val windowState = rememberWindowState(
        placement = if (saved?.maximized == true) WindowPlacement.Maximized else WindowPlacement.Floating,
        position = saved?.takeIf(::isOnScreen)?.let { WindowPosition(it.x.dp, it.y.dp) }
            ?: WindowPosition.PlatformDefault,
        size = DpSize((saved?.width ?: 1280).dp, (saved?.height ?: 800).dp),
    )
    // Size and position while floating, so a maximised or fullscreen window still remembers its normal bounds.
    var floating by remember { mutableStateOf(saved?.copy(maximized = false)) }
    // Briefly Floating while leaving fullscreen for a maximised window; those bounds aren't the normal size.
    var leavingFullscreen by remember { mutableStateOf(false) }
    LaunchedEffect(windowState) {
        snapshotFlow { Triple(windowState.placement, windowState.position, windowState.size) }.collect { (placement, pos, size) ->
            if (placement == WindowPlacement.Floating && pos.isSpecified && !leavingFullscreen) {
                floating = WindowBounds(pos.x.value.roundToInt(), pos.y.value.roundToInt(), size.width.value.roundToInt(), size.height.value.roundToInt())
            }
        }
    }
    val fullscreen by (vm?.fullscreen ?: MutableStateFlow(false)).collectAsState()
    val settingsFlow = remember { vm?.settings ?: MutableStateFlow(AppSettings()) }
    val settings by settingsFlow.collectAsState()
    val titleBarColor = sidebarColorOf(settings.sidebarColor)
    // Leaving fullscreen returns to whatever the window was before (maximised or floating).
    var beforeFullscreen by remember { mutableStateOf(windowState.placement) }
    LaunchedEffect(fullscreen) {
        if (fullscreen) {
            if (windowState.placement != WindowPlacement.Fullscreen) beforeFullscreen = windowState.placement
            windowState.placement = WindowPlacement.Fullscreen
        } else if (windowState.placement == WindowPlacement.Fullscreen) {
            // Compose's Maximized setter doesn't clear fullscreen, so leave it via Floating and maximise after.
            if (beforeFullscreen == WindowPlacement.Maximized) {
                leavingFullscreen = true
                windowState.placement = WindowPlacement.Floating
                delay(FULLSCREEN_EXIT_SETTLE_MS)
                windowState.placement = WindowPlacement.Maximized
                delay(FULLSCREEN_EXIT_SETTLE_MS)
                leavingFullscreen = false
            } else {
                windowState.placement = WindowPlacement.Floating
            }
        }
    }

    // Picture-in-picture: the main window is minimised while the small one shows the video. Minimising it
    // while something plays switches to picture-in-picture too, and restoring it from the taskbar ends it.
    val pip by (vm?.pip ?: MutableStateFlow(false)).collectAsState()
    var mainWindow by remember { mutableStateOf<Frame?>(null) }
    LaunchedEffect(pip) { if (pip) windowState.isMinimized = true }
    LaunchedEffect(windowState) {
        snapshotFlow { windowState.isMinimized }.collect { minimized ->
            if (vm == null) return@collect
            if (minimized && !vm.pip.value && vm.isPlaying) vm.enterPip()
            if (!minimized && vm.pip.value) vm.leavePip()
        }
    }

    // Back from picture-in-picture or minimised, and in front of other windows.
    fun showMainWindow() {
        vm?.leavePip()
        val main = mainWindow
        if (main == null || !TitleBar.bringToFront(main)) windowState.isMinimized = false
        main?.let(::keepTitleBarOnScreen)
    }
    LaunchedEffect(Unit) {
        // Without VLC the files wait until trying again works.
        if (vm != null) for (path in opened) {
            showMainWindow()
            withContext(Dispatchers.IO) { vm.openFile(path) }
        }
    }

    // Errors are logged to error.log; a harmless Compose teardown error is not shown.
    CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides ErrorLog.windowHandlerFactory) {
        Window(
            onCloseRequest = {
                if (vm != null) {
                    val placement = if (windowState.placement == WindowPlacement.Fullscreen) beforeFullscreen else windowState.placement
                    floating?.let { bounds -> vm.updateSettings { it.copy(window = bounds.copy(maximized = placement == WindowPlacement.Maximized)) } }
                }
                // Trakt hears that playback stopped (waiting at most a few seconds).
                vm?.let { runBlocking { withTimeoutOrNull(3_000) { it.finishTrakt() } } }
                vm?.shutdown()
                exitApplication()
            },
            state = windowState,
            title = "Overtime",
            icon = appIcon,
            onKeyEvent = { event ->
                if (event.type == KeyEventType.KeyUp && vm?.playPauseKey?.release(event.key.keyCode) == true) return@Window true
                if (event.type != KeyEventType.KeyDown || vm == null) return@Window false
                // Settings or Sources open, or typing in a search field: the keys belong to that.
                if (ShortcutGuard.active) return@Window false
                val combo = event.toCombo() ?: return@Window false
                val keys = vm.shortcuts.value
                fun pressed(action: Shortcut) = combo in keys.getValue(action)
                // The library is a browsing page: only closing keys and playback basics apply.
                if (vm.library.visible.value) {
                    return@Window when {
                        pressed(Shortcut.BACK) || pressed(Shortcut.LIBRARY) -> { vm.library.close(); true }
                        pressed(Shortcut.PLAY_PAUSE) -> { vm.playPauseKey.press(event.key.keyCode); true }
                        pressed(Shortcut.FULLSCREEN) -> { vm.toggleFullscreen(); true }
                        pressed(Shortcut.PIP) -> { vm.enterPip(); true }
                        else -> false
                    }
                }
                // In the guide its own keys (moving through time) come first; the rest work as usual.
                if (vm.guideVisible.value) {
                    when {
                        pressed(Shortcut.GUIDE_EARLIER) -> { vm.shiftGuide(-GUIDE_STEP_MS); return@Window true }
                        pressed(Shortcut.GUIDE_LATER) -> { vm.shiftGuide(GUIDE_STEP_MS); return@Window true }
                        pressed(Shortcut.GUIDE_EARLIER_MORE) -> { vm.shiftGuide(-3 * GUIDE_STEP_MS); return@Window true }
                        pressed(Shortcut.GUIDE_LATER_MORE) -> { vm.shiftGuide(3 * GUIDE_STEP_MS); return@Window true }
                        pressed(Shortcut.GUIDE_NOW) -> { vm.guideToNow(); return@Window true }
                    }
                }
                val onDemand = vm.currentVod.value != null
                when {
                    pressed(Shortcut.FULLSCREEN) -> { vm.toggleFullscreen(); true }
                    pressed(Shortcut.PIP) -> { vm.enterPip(); true }
                    pressed(Shortcut.GUIDE) -> { vm.toggleGuide(); true }
                    pressed(Shortcut.LIBRARY) -> { if (vm.hasLibrary.value) vm.openLibrary(); true }
                    pressed(Shortcut.BACK) -> when {
                        vm.guideVisible.value -> { vm.closeGuide(); true }
                        fullscreen -> { vm.setFullscreen(false); true }
                        !vm.showGroupList.value -> { vm.backToGroups(); true }
                        else -> false
                    }
                    pressed(Shortcut.PLAY_PAUSE) -> { vm.playPauseKey.press(event.key.keyCode); true }
                    pressed(Shortcut.MUTE) -> { vm.player.toggleMute(); true }
                    pressed(Shortcut.SIDEBAR) -> { vm.toggleSidebar(); true }
                    pressed(Shortcut.STREAM_INFO) -> { vm.toggleStats(); true }
                    pressed(Shortcut.AUDIO_TRACK) -> { vm.cycleAudioTrack(); true }
                    pressed(Shortcut.SUBTITLES) -> { vm.cycleSubtitles(); true }
                    pressed(Shortcut.NEXT_EPISODE) -> { vm.playNextEpisode(); true }
                    // Movies seek with these; live TV changes channel.
                    pressed(Shortcut.PREVIOUS) -> { if (onDemand) vm.seekBy(-REWIND_STEP_MS) else vm.step(-1); true }
                    pressed(Shortcut.NEXT) -> { if (onDemand) vm.seekBy(REWIND_STEP_MS) else vm.step(1); true }
                    pressed(Shortcut.REWIND) -> { vm.seekBy(-REWIND_STEP_MS); true }
                    pressed(Shortcut.FORWARD) -> { vm.seekBy(REWIND_STEP_MS); true }
                    pressed(Shortcut.CHANNEL_UP) -> { vm.step(-1); true }
                    pressed(Shortcut.CHANNEL_DOWN) -> { vm.step(1); true }
                    pressed(Shortcut.GO_LIVE) -> { vm.goLive(); true }
                    pressed(Shortcut.VOLUME_UP) -> { vm.adjustVolume(+5); true }
                    pressed(Shortcut.VOLUME_DOWN) -> { vm.adjustVolume(-5); true }
                    else -> false
                }
            },
        ) {
            // Narrowest the player controls fit (rewind bar and two button rows), and tall enough for them
            // and the channel title. In the same scaled units as dp.
            LaunchedEffect(window) {
                window.minimumSize = Dimension(MIN_WINDOW_WIDTH, MIN_WINDOW_HEIGHT)
                mainWindow = window
            }
            if (vm != null) ReleaseKeyOnFocusLoss(window, vm)
            LaunchedEffect(Unit) {
                withFrameNanos { }
                StartupLog.finish()
            }
            // Re-applied after fullscreen changes in case the native window was recreated.
            LaunchedEffect(window, fullscreen, titleBarColor) {
                TitleBar.apply(
                    window,
                    caption = titleBarColor,
                    text = contentColorFor(titleBarColor),
                    darkMode = !isLightColor(titleBarColor),
                )
            }

            if (vm != null) {
                App(vm)
            } else {
                OvertimeTheme {
                    PlayerMissing(playerResult.exceptionOrNull(), onRetry)
                }
            }
        }
        if (vm != null && pip) {
            PipWindow(
                vm,
                icon = appIcon,
                onBack = ::showMainWindow,
                onClose = { vm.closePip() },
            )
        }
    }
}
