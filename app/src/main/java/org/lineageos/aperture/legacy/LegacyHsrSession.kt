package org.lineageos.aperture.legacy

import android.content.ContentValues
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.TextureView
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LegacyHsrSession(private val context: Context) : TextureView.SurfaceTextureListener {
    sealed interface Event {
        data object Start : Event
        data object Pause : Event
        data object Resume : Event
        data class Finalize(val uri: Uri?) : Event
    }

    private val recorder = LegacyHsrRecorder()

    var fps = 60
    var vidhance = true
    var aspect43 = false

    var onEvent: ((Event) -> Unit)? = null
    var onFirstFrame: (() -> Unit)? = null

    private var texture: TextureView? = null
    private var opened = false
    private var active = false
    private var paused = false
    private var awaitingFirstFrame = false
    private var stopPending = false

    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var startedAt = 0L
    private var pausedTotal = 0L
    private var pauseStart = 0L

    private var exposureCapped = false
    private var lastExposureSwitch = 0L
    private var lastFrameTimestamp = 0L
    private var lastExposureEval = 0L
    private val frameDeltas = ArrayDeque<Long>()

    private var size43 = SIZE_4_3
    private val videoWidth get() = if (aspect43) size43.first else 1920
    private val videoHeight get() = if (aspect43) size43.second else 1080

    val sensorOrientation by lazy { recorder.cameraInfo().orientation }

    val isRecording get() = recorder.isRecording
    val isActive get() = active

    val recordedNanos: Long
        get() {
            if (!recorder.isRecording) {
                return 0L
            }
            val now = SystemClock.elapsedRealtime()
            val pausedTime = pausedTotal + if (paused) now - pauseStart else 0L
            return (now - startedAt - pausedTime) * 1_000_000L
        }

    init {
        recorder.onCameraLost = {
            opened = false
            if (uri != null) {
                finishRecording(success = false)
            }
            reopenSoon()
        }
    }

    fun attach(view: TextureView) {
        texture = view
        view.surfaceTextureListener = this
        active = true
        reopenSoon(300)
    }

    fun detach() {
        active = false
        texture?.removeCallbacks(reopen)
        if (recorder.isRecording) {
            stopRecording(immediate = true)
        }
        recorder.close()
        opened = false
    }

    private val reopen = Runnable {
        val view = texture ?: return@Runnable
        if (active && !opened && view.isAvailable) {
            openAndPreview(view.surfaceTexture!!)
        }
    }

    private fun reopenSoon(delayMs: Long = 600) {
        texture?.let {
            it.removeCallbacks(reopen)
            it.postDelayed(reopen, delayMs)
        }
    }

    fun restartPreview() {
        if (!active || recorder.isRecording) {
            return
        }
        texture?.surfaceTexture?.let { openAndPreview(it) }
    }

    private fun previewConfig() = LegacyHsrRecorder.Config(
        width = videoWidth,
        height = videoHeight,
        fps = fps,
        vidhance = vidhance,
    )

    private fun openAndPreview(surfaceTexture: SurfaceTexture) {
        try {
            if (!opened) {
                recorder.open()
                opened = true
            }
            recorder.startPreview(surfaceTexture, previewConfig(), 90)
            exposureCapped = false
            lastFrameTimestamp = 0L
            frameDeltas.clear()
            lastExposureSwitch = SystemClock.elapsedRealtime()
            awaitingFirstFrame = true
            fitCenter()
        } catch (e: Exception) {
            if (useFallback43Size()) {
                openAndPreview(surfaceTexture)
                return
            }
            Log.e(TAG, "Failed to start preview", e)
            try {
                recorder.close()
            } catch (_: Exception) {
            }
            opened = false
            reopenSoon(1500)
        }
    }

    private fun useFallback43Size(): Boolean {
        if (!aspect43 || size43 == SIZE_4_3_FALLBACK) {
            return false
        }
        Log.w(TAG, "${size43.first}x${size43.second} refused, using fallback 4:3 size")
        size43 = SIZE_4_3_FALLBACK
        return true
    }

    private fun fitCenter() {
        val view = texture ?: return
        view.post {
            val viewWidth = view.width.toFloat()
            val viewHeight = view.height.toFloat()
            if (viewWidth == 0f || viewHeight == 0f) {
                return@post
            }
            val contentWidth = videoHeight.toFloat()
            val contentHeight = videoWidth.toFloat()
            val scale = minOf(viewWidth / contentWidth, viewHeight / contentHeight)
            view.setTransform(Matrix().apply {
                setScale(
                    contentWidth * scale / viewWidth,
                    contentHeight * scale / viewHeight,
                    viewWidth / 2f,
                    viewHeight / 2f
                )
            })
        }
    }

    fun startRecording(): Boolean {
        if (!opened || recorder.isRecording) {
            return false
        }

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "VID_${timestamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val contentResolver = context.contentResolver
        uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        pfd = uri?.let { contentResolver.openFileDescriptor(it, "rw") }

        return try {
            if (fps > 30 && !exposureCapped
                && (recorder.currentIso() ?: Int.MAX_VALUE) > EXPOSURE_CAP_ISO
            ) {
                if (recorder.setExposureTimeMs(1000.0 / fps - 0.3)) {
                    exposureCapped = true
                }
            }
            val fd = requireNotNull(pfd).fileDescriptor
            val orientation = recorder.cameraInfo().orientation
            try {
                recorder.startRecording(fd, orientation)
            } catch (e: Exception) {
                if (!useFallback43Size()) {
                    throw e
                }
                texture?.surfaceTexture?.let { recorder.startPreview(it, previewConfig(), 90) }
                recorder.startRecording(fd, orientation)
            }
            startedAt = SystemClock.elapsedRealtime()
            pausedTotal = 0L
            paused = false
            onEvent?.invoke(Event.Start)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            finishRecording(success = false)
            false
        }
    }

    fun stopRecording(immediate: Boolean = false) {
        if (!recorder.isRecording || stopPending) {
            return
        }

        val stop = Runnable {
            stopPending = false
            if (!recorder.isRecording) {
                return@Runnable
            }
            recorder.stopRecording()
            finishRecording(success = true)
            if (!immediate) {
                restartPreview()
            }
        }

        val view = texture
        if (vidhance && !immediate && !paused && view != null) {
            stopPending = true
            view.postDelayed(stop, VIDHANCE_LATENCY_FRAMES * 1000L / fps + 100L)
        } else {
            stop.run()
        }
    }

    fun pause() {
        if (!recorder.isRecording || paused) {
            return
        }
        if (recorder.pause()) {
            paused = true
            pauseStart = SystemClock.elapsedRealtime()
            onEvent?.invoke(Event.Pause)
        }
    }

    fun resume() {
        if (!recorder.isRecording || !paused) {
            return
        }
        if (recorder.resume()) {
            pausedTotal += SystemClock.elapsedRealtime() - pauseStart
            paused = false
            onEvent?.invoke(Event.Resume)
        }
    }

    private fun finishRecording(success: Boolean) {
        pfd?.close()
        pfd = null
        val savedUri = uri
        uri = null
        paused = false

        savedUri?.let {
            if (success) {
                if (vidhance) {
                    trimAudioTail(it)
                }
                context.contentResolver.update(
                    it,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null,
                    null
                )
            } else {
                context.contentResolver.delete(it, null, null)
            }
        }

        onEvent?.invoke(Event.Finalize(if (success) savedUri else null))
    }

    private val resetFocus = Runnable {
        if (opened) {
            recorder.resetFocus()
        }
    }

    fun focusAt(x: Float, y: Float, callback: (Boolean) -> Unit): Boolean {
        val view = texture ?: return false
        if (!opened) {
            return false
        }

        val viewWidth = view.width.toFloat()
        val viewHeight = view.height.toFloat()
        if (viewWidth == 0f || viewHeight == 0f) {
            return false
        }

        val contentWidth = videoHeight.toFloat()
        val contentHeight = videoWidth.toFloat()
        val scale = minOf(viewWidth / contentWidth, viewHeight / contentHeight)
        val width = contentWidth * scale
        val height = contentHeight * scale
        val normalizedX = (x - (viewWidth - width) / 2f) / width
        val normalizedY = (y - (viewHeight - height) / 2f) / height
        if (normalizedX !in 0f..1f || normalizedY !in 0f..1f) {
            return false
        }

        val sensorX = (normalizedY * 2000f - 1000f).toInt()
        val sensorY = ((1f - normalizedX) * 2000f - 1000f).toInt()

        view.removeCallbacks(resetFocus)
        return recorder.focusAt(sensorX, sensorY) { success ->
            view.post { callback(success) }
            view.postDelayed(resetFocus, FOCUS_HOLD_MS)
        }
    }

    fun takeSnapshot(jpegRotation: Int, callback: (Uri?) -> Unit): Boolean {
        if (!recorder.isRecording) {
            return false
        }

        val view = texture
        return recorder.takeVideoSnapshot(jpegRotation) { data ->
            val savedUri = data?.let { saveJpeg(it) }
            view?.post { callback(savedUri) } ?: callback(savedUri)
        }
    }

    private fun saveJpeg(data: ByteArray): Uri? = try {
        val contentResolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_${timestamp("yyyyMMdd_HHmmss_SSS")}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)?.also {
            contentResolver.openOutputStream(it)?.use { stream -> stream.write(data) }
            contentResolver.update(
                it,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                null,
                null
            )
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to save snapshot", e)
        null
    }

    private fun trimAudioTail(uri: Uri) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { fd ->
                RandomAccessFile("/proc/self/fd/${fd.fd}", "rw").use {
                    Mp4TailTrim.trimAudioToVideo(it.channel)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to trim the audio tail", e)
        }
    }

    private fun updateExposureCap() {
        if (fps <= 30 || recorder.isRecording || frameDeltas.size < 20) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastExposureSwitch < 1500) {
            return
        }
        val frameMs = frameDeltas.sorted()[frameDeltas.size / 4] / 1e6
        val targetMs = 1000.0 / fps
        if (!exposureCapped && frameMs > targetMs + 1.2) {
            if (recorder.setExposureTimeMs(targetMs - 0.3)) {
                exposureCapped = true
                lastExposureSwitch = now
                frameDeltas.clear()
            }
        } else if (exposureCapped
            && (recorder.currentIso() ?: Int.MAX_VALUE) <= EXPOSURE_CAP_ISO
        ) {
            if (recorder.setExposureTimeMs(null)) {
                exposureCapped = false
                lastExposureSwitch = now
                frameDeltas.clear()
            }
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) =
        reopenSoon(300)

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) =
        fitCenter()

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        if (recorder.isRecording) {
            stopRecording(immediate = true)
        }
        recorder.close()
        opened = false
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
        if (awaitingFirstFrame) {
            awaitingFirstFrame = false
            texture?.post { onFirstFrame?.invoke() }
        }

        val timestamp = st.timestamp
        if (lastFrameTimestamp != 0L && timestamp > lastFrameTimestamp) {
            frameDeltas.addLast(timestamp - lastFrameTimestamp)
            if (frameDeltas.size > 60) {
                frameDeltas.removeFirst()
            }
        }
        lastFrameTimestamp = timestamp

        val now = SystemClock.elapsedRealtime()
        if (now - lastExposureEval >= 1000) {
            lastExposureEval = now
            updateExposureCap()
        }
    }

    private fun timestamp(pattern: String = "yyyyMMdd_HHmmss") =
        SimpleDateFormat(pattern, Locale.US).format(Date())

    companion object {
        private const val TAG = "LegacyHsrSession"

        private const val EXPOSURE_CAP_ISO = 110

        private const val VIDHANCE_LATENCY_FRAMES = 32

        private const val FOCUS_HOLD_MS = 5000L

        private val SIZE_4_3 = 1440 to 1080
        private val SIZE_4_3_FALLBACK = 1280 to 960
    }
}
