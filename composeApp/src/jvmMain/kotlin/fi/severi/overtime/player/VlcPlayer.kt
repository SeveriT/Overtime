package fi.severi.overtime.player

import fi.severi.overtime.model.AudioAdjust
import fi.severi.overtime.model.PictureAdjust
import fi.severi.overtime.model.SubtitleLanguage
import fi.severi.overtime.model.SubtitleStyle
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.player.base.Equalizer
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallbackAdapter
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * libVLC-backed player. Video frames are rendered through a callback surface into a Compose [ImageBitmap],
 * so the picture is an ordinary composable and overlays draw on top of it without AWT interop.
 */
class VlcPlayer(
    private var subtitleStyle: SubtitleStyle = SubtitleStyle(),
    initialAudio: AudioAdjust = AudioAdjust(),
) : VideoPlayer {
    // Replaced together when the subtitle style changes (VLC reads it only at start-up).
    @Volatile private var factory: MediaPlayerFactory
    @Volatile private var player: EmbeddedMediaPlayer

    /** Audio and subtitle track to pick again once playback restarts (seek in the buffer, restyle). */
    @Volatile private var pendingTracks: Pair<Int, Int>? = null

    /** Sound adjustments; levelling is a VLC start-up option, so changing it rebuilds the player. */
    @Volatile private var audioAdjust: AudioAdjust = initialAudio

    /** The equaliser handed to VLC (belongs to [factory]); null while the sound is flat. */
    private var equalizer: Equalizer? = null

    /** The live stream or file being played, for restarting it after a restyle. */
    private data class PlayRequest(val url: String, val networkCachingMs: Int, val userAgent: String)
    @Volatile private var lastPlay: PlayRequest? = null

    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()

    private val _frame = MutableStateFlow<ImageBitmap?>(null)
    val frame: StateFlow<ImageBitmap?> = _frame.asStateFlow()

    private var imageInfo: ImageInfo? = null
    private var pixels = ByteArray(0)

    /** GPU path: I420 frames converted to RGB by a shader. Used whenever the shader compiles. */
    internal val yuv = YuvRenderer()

    @Volatile internal var usingYuv = false
        private set

    private val bufferFormatCallback = object : BufferFormatCallbackAdapter() {
        override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
            if (YuvRenderer.effect != null) {
                // I420 is the decoder's own output, so VLC hands over its planes without RGB conversion.
                // Even sizes keep the half-size chroma planes exact.
                val width = sourceWidth and 1.inv()
                val height = sourceHeight and 1.inv()
                yuv.configure(width, height)
                usingYuv = true
                return BufferFormat(
                    "I420",
                    width,
                    height,
                    intArrayOf(width, width / 2, width / 2),
                    intArrayOf(height, height / 2, height / 2),
                )
            }
            usingYuv = false
            imageInfo = ImageInfo(sourceWidth, sourceHeight, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
            return RV32BufferFormat(sourceWidth, sourceHeight)
        }
    }

    private val renderCallback = object : RenderCallback {
        override fun lock(mediaPlayer: MediaPlayer) = Unit
        override fun unlock(mediaPlayer: MediaPlayer) = Unit
        override fun display(
            mediaPlayer: MediaPlayer,
            nativeBuffers: Array<ByteBuffer>,
            bufferFormat: BufferFormat,
            displayWidth: Int,
            displayHeight: Int,
        ) {
            if (usingYuv) {
                framesDrawn.incrementAndGet()
                yuv.write(nativeBuffers)
            } else {
                renderFrame(nativeBuffers[0], bufferFormat)
            }
        }
    }

    /** Frames handed to the screen so far (for tests and the fps readout). */
    fun framesShown(): Long = framesDrawn.get()

    private val events = object : MediaPlayerEventAdapter() {
        override fun playing(mediaPlayer: MediaPlayer) {
            if (runningSince == 0L) runningSince = System.currentTimeMillis()
            // Each new input starts without the audio delay; not from VLC's event thread.
            if (audioAdjust.delayMs != 0) scope.launch { runCatching { player.audio().setDelay(audioAdjust.delayMs * 1000L) } }
            if (subtitleCheckPending) {
                subtitleCheckPending = false
                scope.launch {
                    delay(TRACK_RESTORE_DELAY_MS * 3)
                    pickSubtitleLanguage()
                }
            }
            if (audioCheckPending) {
                audioCheckPending = false
                // A track the user chose before playback restarted wins over the default.
                if (pendingTracks == null) {
                    scope.launch {
                        delay(TRACK_RESTORE_DELAY_MS * 3)
                        pickAudioLanguage()
                    }
                }
            }
            pendingTracks?.let { (audio, subtitle) ->
                pendingTracks = null
                // Not from VLC's event thread; give the tracks a moment to be listed.
                scope.launch {
                    delay(TRACK_RESTORE_DELAY_MS)
                    if (audio >= 0) player.audio().setTrack(audio)
                    player.subpictures().setTrack(subtitle)
                }
            }
            _state.update { it.copy(playing = true, paused = false, buffering = null, error = null) }
        }

        override fun paused(mediaPlayer: MediaPlayer) {
            if (runningSince != 0L) {
                playedBeforeMs = playedMs()
                runningSince = 0L
            }
            _state.update { it.copy(paused = true) }
        }

        override fun stopped(mediaPlayer: MediaPlayer) {
            _state.update { it.copy(playing = false, paused = false, buffering = null) }
            // While time-shifting, a seek restarts VLC; keep the last frame up instead of flashing black.
            if (recorder == null) {
                _frame.value = null
                yuv.clear()
            }
        }

        override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) {
            _state.update { it.copy(buffering = if (newCache >= 100f) null else newCache) }
        }

        override fun error(mediaPlayer: MediaPlayer) {
            _state.update { it.copy(playing = false, buffering = null, error = "Stream could not be played") }
        }

        override fun finished(mediaPlayer: MediaPlayer) {
            // A buffered input only "ends" because we replaced it (seek) or stopped recording.
            if (recorder != null) return
            // A movie or episode reaching its end is normal; a live stream ending is not.
            if (_state.value.media != null) {
                _state.update { it.copy(playing = false, buffering = null, ended = true) }
            } else {
                _state.update { it.copy(playing = false, buffering = null, error = "Stream ended") }
            }
        }
    }

    init {
        useInstalledVlc()
        if (!NativeDiscovery().discover()) {
            throw VlcMissingException("VLC on this PC could not be loaded. Install VLC 3 (64-bit) again, then try again.")
        }
        factory = newFactory(subtitleStyle)
        player = newPlayer(factory)
    }

    private fun newFactory(style: SubtitleStyle): MediaPlayerFactory {
        // Loudness levelling: VLC's volume normaliser, which pulls loud parts (adverts, explosions) down
        // towards the level of quiet ones; the buffer is ~0.5 s so it reacts without pumping.
        val levellingArgs = if (audioAdjust.levelling) {
            listOf("--audio-filter=normvol", "--norm-buff-size=20", "--norm-max-level=2.0")
        } else {
            emptyList()
        }
        return MediaPlayerFactory(
            *(listOf("--no-video-title-show", "--quiet") + levellingArgs + style.vlcArgs()).toTypedArray(),
        )
    }

    override fun setAudioAdjust(adjust: AudioAdjust) {
        synchronized(sessionLock) {
            val levellingChanged = adjust.levelling != audioAdjust.levelling
            audioAdjust = adjust
            if (levellingChanged) rebuildPlayer() else applyAudioAdjust()
        }
    }

    /** Puts the delay and equaliser on the current player (the delay resets with every new input). */
    private fun applyAudioAdjust() {
        val adjust = audioAdjust
        runCatching { player.audio().setDelay(adjust.delayMs * 1000L) }
        runCatching {
            if (adjust.isFlat) {
                player.audio().setEqualizer(null)
                return@runCatching
            }
            val eq = equalizer ?: factory.equalizer().newEqualizer().also { equalizer = it }
            val bands = factory.equalizer().bands()
            val gains = bands.map { hz ->
                when {
                    hz < EQ_VOICE_FROM_HZ -> adjust.bass
                    hz < EQ_TREBLE_FROM_HZ -> adjust.voice
                    else -> adjust.treble
                }
            }
            gains.forEachIndexed { index, gain -> eq.setAmp(index, gain) }
            // Turn the whole signal down by half the biggest boost, so boosted bands don't clip.
            eq.setPreamp(-0.5f * (gains.maxOrNull() ?: 0f).coerceAtLeast(0f))
            player.audio().setEqualizer(eq)
        }
    }

    private fun newPlayer(factory: MediaPlayerFactory): EmbeddedMediaPlayer =
        factory.mediaPlayers().newEmbeddedMediaPlayer().also {
            it.videoSurface().set(factory.videoSurfaces().newVideoSurface(bufferFormatCallback, renderCallback, true))
            it.events().addMediaPlayerEventListener(events)
            equalizer = null
        }

    // ---- live rewind -------------------------------------------------------------------

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessionLock = Any()
    private val timeshiftRoot = File(System.getProperty("java.io.tmpdir"), "overtime-timeshift")

    init {
        // Buffers left behind by a crash.
        timeshiftRoot.deleteRecursively()
        // Position and length of on-demand files for the seek bar.
        scope.launch {
            while (currentCoroutineContext().isActive) {
                delay(TICK_MS)
                publishMediaProgress()
            }
        }
    }

    /** Seek position is only meaningful for movies and episodes; live HLS reports a sliding "length". */
    @Volatile private var onDemand = false

    @Volatile private var subtitleLanguage: SubtitleLanguage? = null

    /** Look for the preferred subtitles once the newly started movie or episode is playing. */
    @Volatile private var subtitleCheckPending = false

    override fun setSubtitleLanguage(language: SubtitleLanguage?) {
        subtitleLanguage = language
    }

    @Volatile private var audioLanguage: SubtitleLanguage? = null

    /** Look for the preferred audio once the newly started channel, movie or episode is playing. */
    @Volatile private var audioCheckPending = false

    override fun setAudioLanguage(language: SubtitleLanguage?) {
        audioLanguage = language
    }

    /**
     * Switches to the preferred audio if VLC didn't (live channels play through the rewind buffer, which
     * takes no options, and untagged tracks only carry a name like "Finnish" or "Suomi").
     */
    private fun pickAudioLanguage() {
        val language = audioLanguage ?: return
        val match = player.audio().trackDescriptions().firstOrNull { it.id() >= 0 && language.matches(it.description()) } ?: return
        if (player.audio().track() != match.id()) player.audio().setTrack(match.id())
    }

    /**
     * Turns on the preferred subtitles if VLC didn't: tracks that aren't tagged with a language only carry
     * a name ("Finnish", "Suomi"), which the sub-language option can't see.
     */
    private fun pickSubtitleLanguage() {
        val language = subtitleLanguage ?: return
        val match = player.subpictures().trackDescriptions().firstOrNull { it.id() >= 0 && language.matches(it.description()) } ?: return
        if (player.subpictures().track() != match.id()) player.subpictures().setTrack(match.id())
    }

    /** Brightness, contrast and saturation, applied by the surfaces while drawing. */
    internal val picture = MutableStateFlow(PictureAdjust())

    override fun setPicture(adjust: PictureAdjust) {
        picture.value = adjust
    }

    /** Shape of the picture as shown (width / height, pixel aspect included); null until a frame has arrived. */
    internal val displayAspect: Float?
        get() {
            val (width, height) = if (usingYuv) {
                if (!yuv.hasFrame) return null
                yuv.width to yuv.height
            } else {
                frame.value?.let { it.width to it.height } ?: return null
            }
            return if (width > 0 && height > 0) width * pixelAspect / height else null
        }

    /** Sample aspect ratio of the playing video (1 for square pixels), read from the stream. */
    @Volatile internal var pixelAspect = 1f

    private fun publishMediaProgress() {
        if (player.status().isPlaying) {
            pixelAspect = player.media().info()?.videoTracks()?.firstOrNull()
                ?.takeIf { it.sampleAspectRatio() > 0 && it.sampleAspectRatioBase() > 0 }
                ?.let { it.sampleAspectRatio().toFloat() / it.sampleAspectRatioBase() }
                ?.coerceIn(0.5f, 2.5f) ?: 1f
        }
        val length = if (recorder == null && onDemand) player.status().length() else 0L
        val progress = if (length > 0) MediaProgress(player.status().time().coerceIn(0, length), length) else null
        if (progress != _state.value.media) _state.update { it.copy(media = progress) }
    }

    override fun seekMedia(positionMs: Long) {
        val length = _state.value.media?.durationMs ?: return
        if (recorder != null) return
        player.controls().setTime(positionMs.coerceIn(0, length))
        _state.update { it.copy(ended = false) }
        publishMediaProgress()
    }

    @Volatile private var recorder: TimeshiftRecorder? = null
    private var media: TimeshiftMedia? = null

    /** Replaced inputs stay referenced briefly: libVLC may still call their callbacks while closing. */
    private val retired = ArrayDeque<TimeshiftMedia>()
    private var mediaStartWall = 0L
    private var cushionMs = 1_500L
    private var sessionJob: Job? = null

    // Our own playback clock for the current buffered input: VLC reports no time for a live callback
    // input, so count the wall time spent actually playing (paused time excluded).
    @Volatile private var playedBeforeMs = 0L
    @Volatile private var runningSince = 0L

    private fun playedMs(): Long {
        val since = runningSince
        return playedBeforeMs + if (since != 0L) ((System.currentTimeMillis() - since) * speed).toLong() else 0L
    }

    /** VLC's playback rate. Back to 1 whenever a new input starts. */
    @Volatile private var speed = 1f

    override fun setSpeed(speed: Float): Boolean {
        synchronized(sessionLock) {
            if (speed == 1f) {
                resetSpeed()
                return true
            }
            val s = _state.value
            if (!s.playing || s.paused || s.ended || s.error != null) return false
            // A channel can only catch up on what's recorded; at the live edge there's nothing ahead.
            if (if (recorder != null) s.timeshift?.isLive != false else !onDemand) return false
            applySpeed(speed)
            return true
        }
    }

    private fun resetSpeed() {
        if (speed != 1f) applySpeed(1f)
    }

    private fun applySpeed(speed: Float) {
        // What's played so far went by at the old speed.
        playedBeforeMs = playedMs()
        if (runningSince != 0L) runningSince = System.currentTimeMillis()
        this.speed = speed
        player.controls().setRate(speed)
        _state.update { it.copy(speed = speed) }
    }

    private fun playDirect(url: String, networkCachingMs: Int, userAgent: String, startMs: Long = 0) {
        val language = subtitleLanguage?.takeIf { onDemand }
        val options = listOfNotNull(
            ":network-caching=$networkCachingMs",
            ":http-user-agent=$userAgent",
            // Resume part-way into an on-demand file.
            if (startMs > 0) ":start-time=${startMs / 1000.0}" else null,
            // VLC picks a subtitle track tagged with one of these codes by itself.
            language?.let { ":sub-language=" + it.codes.joinToString(",") },
            // And an audio track the same way (pickAudioLanguage covers untagged ones).
            audioLanguage?.let { ":audio-language=" + it.codes.joinToString(",") },
        )
        player.media().play(url, *options.toTypedArray())
    }

    private suspend fun runSession(rec: TimeshiftRecorder, url: String, networkCachingMs: Int, userAgent: String) {
        val status = rec.status.first { it != TimeshiftRecorder.Status.Starting }
        synchronized(sessionLock) {
            if (recorder !== rec) return
            if (status != TimeshiftRecorder.Status.Ready) {
                // Not recordable (or our download failed): VLC may still manage it on its own.
                rec.stop()
                recorder = null
                playDirect(url, networkCachingMs, userAgent)
                return
            }
            // HLS needs a bigger cushion than plain TS; the recorder knows which this is.
            cushionMs = max(cushionMs, rec.liveDelayMs)
            startAt(rec, rec.offsetAt(rec.liveWall - cushionMs))
        }
        while (currentCoroutineContext().isActive) {
            delay(TICK_MS)
            val failed = rec.status.value as? TimeshiftRecorder.Status.Failed
            if (failed != null) {
                _state.update { it.copy(error = "Stream stopped: ${failed.message}") }
                return
            }
            publish(rec)
        }
    }

    /**
     * Points VLC at the keyframe nearest [target] in the buffer (later rather than earlier with
     * [preferLater]), so the picture appears straight away. Caller holds [sessionLock].
     */
    private fun startAt(rec: TimeshiftRecorder, target: Long, preferLater: Boolean = false) {
        resetSpeed()
        val offset = rec.keyframeNear(target, preferLater, limit = rec.offsetAt(rec.liveWall - cushionMs))
        if (player.status().isPlaying) pendingTracks = player.audio().track() to player.subpictures().track()
        media?.let {
            it.cancel()
            retired.addLast(it)
            while (retired.size > 4) retired.removeFirst()
        }
        val next = TimeshiftMedia(rec, offset) {
            // Paused for longer than the buffer: resume from the oldest moment still kept.
            scope.launch { seekTo(rec.earliestWall + cushionMs) }
        }
        media = next
        mediaStartWall = rec.wallAt(offset)
        playedBeforeMs = 0L
        runningSince = 0L
        player.media().play(next)
        publish(rec)
    }

    // What the rewind bar shows, kept smooth across the recorder's steps. Reset per channel.
    @Volatile private var shownLive = 0L
    @Volatile private var shownSpan = 0L

    private fun publish(rec: TimeshiftRecorder) {
        // Sped up all the way to the live edge: normal speed again before the recording runs out.
        if (speed != 1f && mediaStartWall + playedMs() >= rec.liveWall - cushionMs) setSpeed(1f)
        val start = rec.earliestWall
        val dataEdge = max(start, rec.liveWall)
        // HLS data lands a whole segment at a time, so the recorded edge moves in steps. Show the live edge
        // following the clock instead (never more than one segment past the data, never backwards).
        val now = System.currentTimeMillis()
        val live = max(shownLive, now.coerceIn(dataEdge, dataEdge + rec.edgeStepMs))
        shownLive = live
        // A full buffer drops its oldest 10 s chunk at a time; a window that only grows slides smoothly instead.
        shownSpan = max(shownSpan, live - start)
        val position = (mediaStartWall + playedMs()).coerceIn(start, dataEdge)
        // Starting on a keyframe can put live playback up to one keyframe interval further back.
        val tolerance = cushionMs + LIVE_SLACK_MS + rec.edgeStepMs + rec.keyframeIntervalMs.coerceAtMost(MAX_KEYFRAME_SLACK_MS)
        _state.update { it.copy(timeshift = TimeshiftState(live - shownSpan, live, position, liveToleranceMs = tolerance)) }
    }

    private fun endSession() {
        sessionJob?.cancel()
        sessionJob = null
        media?.cancel()
        media?.let(retired::addLast)
        media = null
        recorder?.stop()
        recorder = null
    }

    override fun seekTo(wallMs: Long) = seekTimeshift(wallMs, preferLater = false)

    private fun seekTimeshift(wallMs: Long, preferLater: Boolean) {
        synchronized(sessionLock) {
            val rec = recorder ?: return
            if (media == null) return
            val newest = rec.liveWall - cushionMs
            val target = wallMs.coerceIn(rec.earliestWall, max(rec.earliestWall, newest))
            startAt(rec, rec.offsetAt(target), preferLater)
        }
    }

    override fun seekBy(deltaMs: Long) {
        _state.value.timeshift?.let {
            // Forward skips land on the next keyframe, so a long keyframe interval can't pull them backwards.
            seekTimeshift(it.position + deltaMs, preferLater = deltaMs > 0)
            return
        }
        _state.value.media?.let { seekMedia(it.positionMs + deltaMs) }
    }

    override fun goLive() = seekTo(Long.MAX_VALUE)

    // ---- stream info ------------------------------------------------------------------

    private val framesDrawn = AtomicLong()
    private var fpsSampleAt = 0L
    private var fpsSampleFrames = 0L

    override fun streamStats(): StreamStats? {
        val info = player.media().info() ?: return null
        val videoTrackId = player.video().track()
        val video = info.videoTracks().let { tracks -> tracks.firstOrNull { it.id() == videoTrackId } ?: tracks.firstOrNull() }
        val audioTrackId = player.audio().track()
        val audio = info.audioTracks().let { tracks -> tracks.firstOrNull { it.id() == audioTrackId } ?: tracks.firstOrNull() }
        val stats = info.statistics()

        // Measured fps over the time since the previous call (the panel polls about once a second).
        val now = System.currentTimeMillis()
        val frames = framesDrawn.get()
        val measured = if (fpsSampleAt != 0L && now - fpsSampleAt in 250..5_000) {
            (frames - fpsSampleFrames) * 1000.0 / (now - fpsSampleAt)
        } else {
            null
        }
        fpsSampleAt = now
        fpsSampleFrames = frames

        val rec = recorder
        val dimension = player.video().videoDimension()
        return StreamStats(
            width = video?.width()?.takeIf { it > 0 } ?: dimension?.width,
            height = video?.height()?.takeIf { it > 0 } ?: dimension?.height,
            frameRate = video?.takeIf { it.frameRate() > 0 && it.frameRateBase() > 0 }
                ?.let { it.frameRate().toDouble() / it.frameRateBase() },
            measuredFps = measured,
            videoCodec = video?.let { describeVideoCodec(it.codecName(), it.codecDescription(), it.profile(), it.level()) },
            // libVLC reports bytes per millisecond (×8000 = kbit/s), as VLC's own statistics dialog does.
            bitrateKbps = stats?.demuxBitrate()?.takeIf { it > 0f }?.let { (it * 8000).toInt() },
            droppedFrames = stats?.picturesLost(),
            displayedFrames = stats?.picturesDisplayed(),
            audioCodec = audio?.let { describeAudioCodec(it.codecName(), it.codecDescription()) },
            audioChannels = audio?.channels()?.takeIf { it > 0 },
            audioSampleRate = audio?.rate()?.takeIf { it > 0 },
            source = if (rec != null) "${rec.formatLabel ?: "Stream"} · recorded for rewind" else "Direct",
            bufferMs = rec?.let { it.liveWall - it.earliestWall },
            bufferBytes = rec?.let { it.latestOffset - it.earliestOffset },
        )
    }

    private fun renderFrame(buffer: ByteBuffer, format: BufferFormat) {
        framesDrawn.incrementAndGet()
        val info = imageInfo ?: return
        val source = buffer.duplicate()
        source.clear()
        if (pixels.size != source.remaining()) pixels = ByteArray(source.remaining())
        source.get(pixels, 0, min(pixels.size, source.remaining()))
        _frame.value = Image.makeRaster(info, pixels, format.pitches[0]).toComposeImageBitmap()
    }

    override fun play(url: String, networkCachingMs: Int, userAgent: String, rewindBufferMs: Long, startMs: Long, onDemand: Boolean) {
        synchronized(sessionLock) {
            endSession()
            resetSpeed()
            this.onDemand = onDemand
            lastPlay = PlayRequest(url, networkCachingMs, userAgent)
            subtitleCheckPending = onDemand && subtitleLanguage != null
            audioCheckPending = audioLanguage != null
            pixelAspect = 1f
            pendingTracks = null
            shownLive = 0L
            shownSpan = 0L
            _state.update {
                it.copy(playing = false, paused = false, buffering = 0f, error = null, timeshift = null, media = null, ended = false)
            }
            if (rewindBufferMs <= 0) {
                _frame.value = null; yuv.clear()
                playDirect(url, networkCachingMs, userAgent, startMs)
                return
            }
            // Start this far behind live so short network hiccups never starve playback.
            cushionMs = networkCachingMs.toLong().coerceAtLeast(MIN_CUSHION_MS)
            val rec = TimeshiftRecorder(
                url = url,
                userAgent = userAgent,
                bufferMs = rewindBufferMs,
                readyAfterMs = cushionMs,
                dir = File(timeshiftRoot, UUID.randomUUID().toString()),
            )
            recorder = rec
            _frame.value = null; yuv.clear()
            rec.start()
            sessionJob = scope.launch { runSession(rec, url, networkCachingMs, userAgent) }
        }
    }

    override fun stop() {
        synchronized(sessionLock) {
            endSession()
            resetSpeed()
            lastPlay = null
        }
        player.controls().stop()
        _state.update { it.copy(timeshift = null) }
    }

    override fun togglePause() {
        if (_state.value.ended) {
            // Play again from the start after a movie finished.
            _state.update { it.copy(ended = false) }
            player.controls().play()
            return
        }
        if (_state.value.playing || _state.value.paused) player.controls().pause()
    }

    /** Kept here rather than in [state] so volume steps don't redraw everything that watches the player. */
    @Volatile private var volume = 100

    override fun setVolume(volume: Int) {
        this.volume = volume.coerceIn(0, 100)
        player.audio().setVolume(vlcVolume(this.volume))
    }

    override fun toggleMute() {
        player.audio().mute()
        _state.update { it.copy(muted = !it.muted) }
    }

    // ---- audio & subtitle tracks ---------------------------------------------------------

    override fun tracks(): TrackInfo? {
        if (!player.status().isPlayable && !_state.value.playing && !_state.value.paused) return null
        return TrackInfo(
            audio = player.audio().trackDescriptions().map { MediaTrack(it.id(), tidyTrackName(it.id(), it.description())) },
            audioSelected = player.audio().track(),
            subtitles = player.subpictures().trackDescriptions().map { MediaTrack(it.id(), tidyTrackName(it.id(), it.description())) },
            subtitleSelected = player.subpictures().track(),
        )
    }

    override fun selectAudioTrack(id: Int) {
        player.audio().setTrack(id)
    }

    override fun selectSubtitleTrack(id: Int) {
        player.subpictures().setTrack(id)
    }

    override fun setSubtitleStyle(style: SubtitleStyle) {
        synchronized(sessionLock) {
            if (style == subtitleStyle) return
            subtitleStyle = style
            rebuildPlayer()
        }
    }

    /**
     * Replaces VLC with one made from the current start-up options (subtitle look, loudness levelling)
     * and carries on with what was playing, where it was. Caller holds [sessionLock].
     */
    private fun rebuildPlayer() {
        run {
            val style = subtitleStyle
            val s = _state.value
            val request = lastPlay
            val wasRunning = player.status().isPlaying || s.paused
            val tracks = if (wasRunning) player.audio().track() to player.subpictures().track() else null
            val position = s.media?.positionMs ?: 0L
            val wall = s.timeshift?.position
            resetSpeed()

            val oldPlayer = player
            val oldFactory = factory
            oldPlayer.controls().stop()
            factory = newFactory(style)
            player = newPlayer(factory)
            oldPlayer.release()
            oldFactory.release()
            player.audio().setVolume(vlcVolume(volume))
            if (s.muted) player.audio().setMute(true)
            applyAudioAdjust()

            if (request == null || s.error != null || s.ended) return
            pendingTracks = tracks
            subtitleCheckPending = false
            val rec = recorder
            when {
                // Recording live: carry on from the same moment in the buffer, which is kept.
                rec != null && media != null -> startAt(rec, rec.offsetAt(wall ?: (rec.liveWall - cushionMs)))
                // Still filling the buffer: the session starts VLC itself once it's ready.
                rec != null -> Unit
                else -> playDirect(request.url, request.networkCachingMs, request.userAgent, if (onDemand) position else 0L)
            }
        }
    }

    override fun release() {
        synchronized(sessionLock) { endSession() }
        scope.cancel()
        player.release()
        factory.release()
        yuv.release()
        timeshiftRoot.deleteRecursively()
    }

    private companion object {
        /**
         * VLC cubes its volume before handing it to the Windows session volume, which is already shaped
         * to hearing; together most of the slider was near-silent and the change all came at the top,
         * so it felt late. Taking the cube root cancels VLC's curve: the slider sets the same value the
         * Windows volume mixer shows (50 here = 50 there).
         */
        fun vlcVolume(volume: Int): Int = (Math.cbrt(volume / 100.0) * 100).roundToInt().coerceIn(0, 100)

        const val TICK_MS = 500L

        /** Equaliser bands below this are "bass", up to [EQ_TREBLE_FROM_HZ] "voice", above it "treble". */
        const val EQ_VOICE_FROM_HZ = 250f
        const val EQ_TREBLE_FROM_HZ = 4_000f
        const val TRACK_RESTORE_DELAY_MS = 400L
        const val MAX_KEYFRAME_SLACK_MS = 10_000L
        const val MIN_CUSHION_MS = 1_500L
        const val LIVE_SLACK_MS = 4_000L
    }
}

@Composable
actual fun VideoSurface(player: VideoPlayer, modifier: Modifier) {
    val vlc = player as? VlcPlayer ?: return
    val frame by vlc.frame.collectAsState()
    val yuvVersion by vlc.yuv.version.collectAsState()
    val adjust by vlc.picture.collectAsState()
    // The RGB fallback path gets the same adjustments as a colour matrix.
    val colorFilter = remember(adjust) { if (adjust.isDefault) null else ColorFilter.colorMatrix(adjust.toColorMatrix()) }
    Canvas(modifier) {
        // Read both frame sources before choosing a path: usingYuv isn't observable state, and at start-up
        // the first draw happens before VLC picks the YUV path. Reading only the RGB frame then meant new
        // YUV frames never redrew the picture (black until the window was resized).
        @Suppress("UNUSED_EXPRESSION") yuvVersion
        val rgbFrame = frame
        if (vlc.usingYuv) {
            val renderer = vlc.yuv
            if (renderer.width == 0 || !renderer.hasFrame) return@Canvas
            val r = videoRect(size, renderer.width, renderer.height, vlc.pixelAspect)
            drawIntoCanvas { renderer.draw(it.skiaCanvas, r.left, r.top, r.width / renderer.width, r.height / renderer.height, adjust) }
            return@Canvas
        }
        val image = rgbFrame ?: return@Canvas
        val r = videoRect(size, image.width, image.height, vlc.pixelAspect)
        drawImage(
            image = image,
            dstOffset = IntOffset(r.left.roundToInt(), r.top.roundToInt()),
            dstSize = IntSize(r.width.roundToInt(), r.height.roundToInt()),
            // High = cubic/mipmapped scaling, so subtitles drawn into the frame stay sharp in a window.
            filterQuality = FilterQuality.High,
            colorFilter = colorFilter,
        )
    }
}

/** The shader's adjustments as a colour matrix: contrast and brightness first, then saturation. */
private fun PictureAdjust.toColorMatrix(): ColorMatrix {
    val k = contrast
    val offset = (0.5f - 0.5f * k + brightness) * 255f
    val contrastBrightness = ColorMatrix(
        floatArrayOf(
            k, 0f, 0f, 0f, offset,
            0f, k, 0f, 0f, offset,
            0f, 0f, k, 0f, offset,
            0f, 0f, 0f, 1f, 0f,
        ),
    )
    return ColorMatrix().apply {
        setToSaturation(saturation)
        timesAssign(contrastBrightness)
    }
}

/** Points vlcj at the VLC installed on this PC (it looks in jna.library.path first). */
private fun useInstalledVlc() {
    if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return
    val existing = System.getProperty("jna.library.path")
    System.setProperty("jna.library.path", listOfNotNull(VlcInstall.find().path, existing).joinToString(File.pathSeparator))
}
