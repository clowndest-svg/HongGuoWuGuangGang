package com.hongguotv.nativeapp

import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import org.junit.Assert.assertEquals
import org.junit.Test

@androidx.media3.common.util.UnstableApi
class PlaybackRenderersTest {
    @Test fun rendererRejectsForeignMimeAndConflictingCodecDeclarations() {
        assertEquals(true, allowedVideoFormat("video/avc", "avc3.640028"))
        assertEquals(true, allowedVideoFormat("video/hevc", "hvc1.1.6.L186"))
        assertEquals(true, allowedVideoFormat("video/avc", null))
        assertEquals(false, allowedVideoFormat(null, "avc1"))
        assertEquals(false, allowedVideoFormat("video/vvc", null))
        assertEquals(false, allowedVideoFormat("video/av01", "av01.0.05M.08"))
        for (codec in listOf("vvc1", "av01", "hev1", "unknown", "avc1.640028,vvi1"))
            assertEquals(false, allowedVideoFormat("video/avc", codec))
    }

    private data class Decoder(
        val name: String,
        val software: Boolean,
        val supported: Boolean,
        val levelMismatchOnly: Boolean = false,
        val hardwareAccelerated: Boolean = !software,
    )

    private val supportedHardware = Decoder("supported hardware", software = false, supported = true)
    private val unsupportedHardware = Decoder("unsupported hardware", software = false, supported = false)
    private val levelMismatch = unsupportedHardware.copy(name = "HEVC level mismatch", levelMismatchOnly = true)
    private val software = Decoder("software", software = true, supported = false)
    private val unclassified = supportedHardware.copy(name = "unclassified", hardwareAccelerated = false)

    private fun order(vararg candidates: Decoder, tryCompatibleHardware: Boolean = false) =
        orderVideoDecoders(candidates.toList(), Decoder::software, Decoder::hardwareAccelerated, Decoder::supported) {
            tryCompatibleHardware && it.levelMismatchOnly
        }

    @Test fun supportedHardwareRunsFirstWithSoftwareAsInitializationFallback() {
        assertEquals(
            listOf(supportedHardware, unclassified, software),
            order(software, unsupportedHardware, unclassified, supportedHardware),
        )
    }

    @Test fun softwareReplacesUnsupportedHardwareEvenWhenSoftwareReportsALowerLevel() {
        assertEquals(listOf(software), order(unsupportedHardware, levelMismatch, software))
    }

    @Test fun compatibilityModeTriesHardwareForLevelMismatchAndKeepsSoftwareFallback() {
        assertEquals(
            listOf(supportedHardware, levelMismatch, software),
            order(unsupportedHardware, software, levelMismatch, supportedHardware, tryCompatibleHardware = true),
        )
        assertEquals(listOf(software), order(unsupportedHardware, software, tryCompatibleHardware = true))
    }

    @Test fun automaticModeNeverForcesAnUnsupportedHardwareDecoder() {
        assertEquals(emptyList<Decoder>(), order(unsupportedHardware))
        assertEquals(listOf(supportedHardware), order(unsupportedHardware, supportedHardware))
        assertEquals(listOf(levelMismatch), order(levelMismatch, tryCompatibleHardware = true))
    }

    @Test fun noCandidatesRemainEmpty() {
        assertEquals(emptyList<Decoder>(), order())
    }

    @Test fun platformBuildNeverEnablesExtensions() {
        for (sdk in listOf(21, 22, 23, 30, 36)) {
            assertEquals(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
                audioExtensionRendererMode(sdk, false))
        }
    }
    @Test fun compatibilityBuildOnlyUsesExtensionsOnAndroid5() {
        for (sdk in listOf(21, 22, 23, 30, 36)) {
            val expected = if (sdk <= 22) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
            assertEquals(expected, audioExtensionRendererMode(sdk, true))
        }
    }

    @Test fun lateThresholdAppliesPerDecoderAndConstrainedProfile() {
        assertEquals(C.TIME_UNSET, lateThresholdToDropDecoderInputUs(VideoDecoderMode.AUTOMATIC))
        assertEquals(C.TIME_UNSET, lateThresholdToDropDecoderInputUs(VideoDecoderMode.COMPATIBLE_HARDWARE))
        assertEquals(C.TIME_UNSET, lateThresholdToDropDecoderInputUs(VideoDecoderMode.AUTOMATIC, constrained = true))
        assertEquals(50_000L, lateThresholdToDropDecoderInputUs(VideoDecoderMode.SOFTWARE_ONLY))
        assertEquals(50_000L, lateThresholdToDropDecoderInputUs(VideoDecoderMode.SOFTWARE_ONLY, constrained = true))
    }

    @Test fun legacyTvAsyncCodecOperatingRateAndPcmBufferPolicies() {
        for (sdk in listOf(21, 22, 23, 28, 30, 31, 33)) {
            assertEquals(false, shouldUseAsyncMediaCodecQueueing(sdk))
        }

        assertEquals(true, shouldSuppressOperatingRate(28, constrained = false, codecName = "OMX.amlogic.hevc.decoder.awesome"))
        assertEquals(true, shouldSuppressOperatingRate(30, constrained = false, codecName = "OMX.amlogic.hevc.decoder.awesome"))
        assertEquals(true, shouldSuppressOperatingRate(33, constrained = false, codecName = "OMX.amlogic.hevc.decoder.awesome"))
        assertEquals(true, shouldSuppressOperatingRate(28, constrained = true, codecName = "OMX.google.h264.decoder"))
        assertEquals(false, shouldSuppressOperatingRate(28, constrained = false, codecName = "c2.mtk.hevc.decoder"))

        assertEquals(true, shouldAvoidAmlogicAdaptiveReuse("OMX.amlogic.hevc.decoder.awesome", 1332, 720, 1998, 1080))
        assertEquals(false, shouldAvoidAmlogicAdaptiveReuse("OMX.amlogic.hevc.decoder.awesome", 1920, 1080, 1920, 1080))
        assertEquals(false, shouldAvoidAmlogicAdaptiveReuse("c2.mtk.hevc.decoder", 1332, 720, 1920, 1080))

        assertEquals(650_000, audioMinPcmBufferDurationUs(22, constrained = false))
        assertEquals(250_000, audioMinPcmBufferDurationUs(28, constrained = false))
        assertEquals(250_000, audioMinPcmBufferDurationUs(28, constrained = true))
        assertEquals(250_000, audioMinPcmBufferDurationUs(33, constrained = false))
    }
}
