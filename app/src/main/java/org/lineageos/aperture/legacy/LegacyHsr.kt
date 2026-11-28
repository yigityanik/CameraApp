package org.lineageos.aperture.legacy

import android.os.Build
import androidx.camera.video.Quality
import org.lineageos.aperture.models.CameraConfiguration
import org.lineageos.aperture.models.CameraFacing

object LegacyHsr {
    val isSupported by lazy {
        Build.DEVICE.startsWith("GM9PRO", ignoreCase = true)
    }

    fun eligible(cameraConfiguration: CameraConfiguration?) = isSupported
            && cameraConfiguration is CameraConfiguration.Video
            && cameraConfiguration.camera.cameraFacing == CameraFacing.BACK
            && cameraConfiguration.videoQuality == Quality.FHD

    fun shouldOffer(cameraConfiguration: CameraConfiguration?): Boolean {
        if (!eligible(cameraConfiguration)) {
            return false
        }
        cameraConfiguration as CameraConfiguration.Video

        val frameRates = cameraConfiguration.camera.supportedVideoQualities[
            cameraConfiguration.videoQuality
        ]?.supportedFrameRates?.sorted() ?: return true
        val current = cameraConfiguration.videoFrameRate

        return frameRates.isEmpty()
                || current == frameRates.last()
                || (current == null && frameRates.size <= 1)
    }
}
