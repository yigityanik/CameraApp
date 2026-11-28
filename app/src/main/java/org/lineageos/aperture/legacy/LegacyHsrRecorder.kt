@file:Suppress("DEPRECATION")

package org.lineageos.aperture.legacy

import android.annotation.SuppressLint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.media.CamcorderProfile
import android.media.MediaRecorder
import android.util.Log
import java.io.FileDescriptor
import java.util.Locale
import kotlin.math.abs

class LegacyHsrRecorder(private val cameraId: Int = 0) {
    data class Config(
        val width: Int = 1920,
        val height: Int = 1080,
        val fps: Int = 60,
        val vidhance: Boolean = true,
        val bitRate: Int = 40_000_000,
        val antibanding: String = "auto",
    )

    private var camera: Camera? = null
    private var recorder: MediaRecorder? = null

    var config = Config()
        private set

    val isRecording get() = recorder != null

    var onCameraLost: (() -> Unit)? = null

    fun open() {
        val cam = openLegacy(cameraId)
        cam.setErrorCallback { error, _ ->
            Log.w(TAG, "Camera error $error")
            try {
                camera?.release()
            } catch (_: RuntimeException) {
            }
            camera = null
            recorder?.let {
                try {
                    it.reset()
                    it.release()
                } catch (_: RuntimeException) {
                }
            }
            recorder = null
            onCameraLost?.invoke()
        }
        camera = cam
    }

    fun startPreview(texture: SurfaceTexture, cfg: Config, displayOrientation: Int) {
        val cam = requireNotNull(camera)
        config = cfg
        cam.stopPreview()

        val hsr = cfg.fps > 30
        val p = cam.parameters

        p.set("recording-hint", "true")
        p.set("exposure-time", "0")
        p.set("video-size", "${cfg.width}x${cfg.height}")
        bestPreviewSize(p, cfg)?.let { p.setPreviewSize(it.width, it.height) }

        p.set("video-hfr", "off")
        p.set("video-hsr", if (hsr) cfg.fps.toString() else "off")
        p.supportedPreviewFpsRange
            ?.maxWithOrNull(compareBy<IntArray>({ it[1] }, { it[0] }))
            ?.let { p.setPreviewFpsRange(it[0], it[1]) }
        if (hsr) {
            p.set("preview-fps-range", "${cfg.fps * 1000},${cfg.fps * 1000}")
            p.set("preview-frame-rate", cfg.fps.toString())
        }

        val front = cameraInfo().facing == Camera.CameraInfo.CAMERA_FACING_FRONT
        val eis = cfg.vidhance && !front
        if (p.get("video-stabilization-supported") == "true") {
            p.set("video-stabilization", eis.toString())
        }
        p.videoStabilization = eis

        if (p.supportedAntibanding?.contains(cfg.antibanding) == true) {
            p.antibanding = cfg.antibanding
        }

        if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO in p.supportedFocusModes.orEmpty()) {
            p.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
        }

        try {
            cam.parameters = p
        } catch (e: RuntimeException) {
            if (hsr) {
                Log.e(TAG, "HAL rejected the high frame rate preview range", e)
                p.set("preview-fps-range", "30000,30000")
                p.set("preview-frame-rate", "30")
            } else {
                Log.e(TAG, "setParameters failed, retrying without HSR", e)
                p.set("video-hsr", "off")
            }
            cam.parameters = p
        }

        cam.setDisplayOrientation(displayOrientation)
        cam.setPreviewTexture(texture)
        cam.startPreview()
    }

    @SuppressLint("MissingPermission")
    fun startRecording(fd: FileDescriptor, orientationHint: Int) {
        val cam = requireNotNull(camera)
        val cfg = config
        val hsr = cfg.fps > 30

        val quality = if (
            hsr && CamcorderProfile.hasProfile(cameraId, CamcorderProfile.QUALITY_HIGH_SPEED_1080P)
        ) {
            CamcorderProfile.QUALITY_HIGH_SPEED_1080P
        } else {
            CamcorderProfile.QUALITY_1080P
        }
        val profile = CamcorderProfile.get(cameraId, quality)
        val audio = CamcorderProfile.get(cameraId, CamcorderProfile.QUALITY_1080P)

        cam.unlock()
        val mr = MediaRecorder()
        recorder = mr
        try {
            mr.setCamera(cam)
            mr.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            mr.setVideoSource(MediaRecorder.VideoSource.CAMERA)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoEncodingBitRate(
                if (hsr) maxOf(cfg.bitRate, profile.videoBitRate) else profile.videoBitRate
            )
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioEncodingBitRate(audio.audioBitRate)
            mr.setAudioChannels(audio.audioChannels)
            mr.setAudioSamplingRate(audio.audioSampleRate)
            mr.setVideoSize(cfg.width, cfg.height)
            if (hsr) {
                mr.setCaptureRate(cfg.fps.toDouble())
                mr.setVideoFrameRate(cfg.fps)
            } else {
                mr.setVideoFrameRate(profile.videoFrameRate)
            }
            mr.setOrientationHint(orientationHint)
            mr.setOutputFile(fd)
            mr.prepare()
            mr.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            releaseRecorder()
            throw e
        }
    }

    fun pause() = try {
        recorder?.pause()
        recorder != null
    } catch (e: RuntimeException) {
        Log.e(TAG, "Failed to pause recording", e)
        false
    }

    fun resume() = try {
        recorder?.resume()
        recorder != null
    } catch (e: RuntimeException) {
        Log.e(TAG, "Failed to resume recording", e)
        false
    }

    fun stopRecording() {
        try {
            recorder?.stop()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to stop recording", e)
        }
        releaseRecorder()
    }

    private fun releaseRecorder() {
        recorder?.reset()
        recorder?.release()
        recorder = null
        try {
            camera?.lock()
        } catch (_: RuntimeException) {
        }
    }

    fun close() {
        if (isRecording) {
            stopRecording()
        }
        camera?.stopPreview()
        camera?.release()
        camera = null
    }

    fun cameraInfo() = Camera.CameraInfo().also { Camera.getCameraInfo(cameraId, it) }

    fun focusAt(x: Int, y: Int, callback: (Boolean) -> Unit): Boolean {
        val cam = camera ?: return false
        return try {
            cam.cancelAutoFocus()

            val p = cam.parameters
            val left = (x - FOCUS_AREA_RADIUS).coerceIn(-1000, 1000 - 2 * FOCUS_AREA_RADIUS)
            val top = (y - FOCUS_AREA_RADIUS).coerceIn(-1000, 1000 - 2 * FOCUS_AREA_RADIUS)
            val areas = listOf(
                Camera.Area(
                    Rect(left, top, left + 2 * FOCUS_AREA_RADIUS, top + 2 * FOCUS_AREA_RADIUS),
                    1000
                )
            )
            if (p.maxNumFocusAreas > 0) {
                p.focusAreas = areas
            }
            if (p.maxNumMeteringAreas > 0) {
                p.meteringAreas = areas
            }
            if (Camera.Parameters.FOCUS_MODE_AUTO in p.supportedFocusModes.orEmpty()) {
                p.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
            }
            cam.parameters = p

            cam.autoFocus { success, _ -> callback(success) }
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to focus", e)
            false
        }
    }

    fun resetFocus() {
        val cam = camera ?: return
        try {
            cam.cancelAutoFocus()

            val p = cam.parameters
            if (p.maxNumFocusAreas > 0) {
                p.focusAreas = null
            }
            if (p.maxNumMeteringAreas > 0) {
                p.meteringAreas = null
            }
            if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO in p.supportedFocusModes.orEmpty()) {
                p.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
            }
            cam.parameters = p
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to reset focus", e)
        }
    }

    fun takeVideoSnapshot(jpegRotation: Int, callback: (ByteArray?) -> Unit): Boolean {
        val cam = camera ?: return false
        return try {
            val p = cam.parameters
            if (!p.isVideoSnapshotSupported) {
                return false
            }
            p.setRotation(jpegRotation)
            p.jpegQuality = 95
            cam.parameters = p

            cam.takePicture(null, null) { data, _ -> callback(data) }
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to take video snapshot", e)
            false
        }
    }

    fun setExposureTimeMs(ms: Double?): Boolean {
        val cam = camera ?: return false
        if (isRecording) {
            return false
        }
        return try {
            val p = cam.parameters
            p.set("exposure-time", ms?.let { "%.6f".format(Locale.US, it) } ?: "0")
            p.set("iso", "auto")
            cam.parameters = p
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to set exposure time", e)
            false
        }
    }

    fun currentIso(): Int? {
        val cam = camera ?: return null
        if (isRecording) {
            return null
        }
        return try {
            cam.parameters.get("cur-iso")?.toIntOrNull()
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun bestPreviewSize(p: Camera.Parameters, cfg: Config): Camera.Size? {
        val ratio = cfg.width.toDouble() / cfg.height
        return p.supportedPreviewSizes
            ?.filter { it.width <= cfg.width && abs(it.width.toDouble() / it.height - ratio) < 0.01 }
            ?.maxByOrNull { it.width }
    }

    companion object {
        private const val TAG = "LegacyHsrRecorder"

        private const val CAMERA_HAL_API_VERSION_1_0 = 0x100

        private const val FOCUS_AREA_RADIUS = 100

        private fun openLegacy(id: Int): Camera = try {
            val method = Camera::class.java.getMethod(
                "openLegacy", Int::class.java, Int::class.java
            )
            method.invoke(null, id, CAMERA_HAL_API_VERSION_1_0) as Camera
        } catch (e: Exception) {
            Log.w(TAG, "openLegacy failed, falling back to Camera.open()", e)
            Camera.open(id)
        }
    }
}
