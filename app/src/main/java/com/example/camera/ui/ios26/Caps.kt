package com.example.camera.ui.ios26

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A camera route that CameraX can actually bind:
 * - cameraId == null is the default logical rear camera (best route for fused zoom).
 * - a non-null ID must be exposed as an independent CameraX camera.
 *
 * Camera2 physical child IDs are intentionally not published as direct sessions:
 * they can be inspected through their logical parent, but cannot generally be
 * opened as independent CameraX cameras.
 */
enum class LensKind { ULTRA_WIDE, MAIN, TELEPHOTO, MACRO }

data class LensSession(
    val cameraId: String?,
    val ratio: Float,
    val eqMm: Float,
    val label: String,
    val kind: LensKind = when {
        ratio < 0.95f -> LensKind.ULTRA_WIDE
        ratio > 1.30f -> LensKind.TELEPHOTO
        else -> LensKind.MAIN
    }
) {
    val displayName: String
        get() = when (kind) {
            LensKind.ULTRA_WIDE -> "Ultra-wide"
            LensKind.MAIN -> "Main"
            LensKind.TELEPHOTO -> "Telephoto"
            LensKind.MACRO -> "Macro"
        }
}

/** Coarse device performance tier used for optional UI/processing effects. */
enum class PerfTier { ENTRY, MID, FLAGSHIP }

data class DeviceCaps(
    // CameraX-bindable camera routes used by the live preview/capture pipeline.
    val backSessions: List<LensSession> = emptyList(),
    // Camera2 physical child sensors discovered behind logical cameras. These
    // are reported for inventory/settings only, never passed to CameraX bind.
    val physicalLensInventory: List<LensSession> = emptyList(),
    val baseEqMm: Float = 0f,
    val logicalMinZoomRatio: Float = 1f,
    val logicalCameraId: String? = null,
    val discoveredRearCameraCount: Int = 0,
    val supportsLogicalMultiCamera: Boolean = false,
    val fpsOptions: List<Int> = listOf(30),
    val maxFps: Int = 30,
    val hasFlashUnit: Boolean = false,
    val timelapseAvailable: Boolean = false,
    val videoStabilization: Boolean = false,
    val oisAvailable: Boolean = false,
    val gyroAvailable: Boolean = false,
    val perfTier: PerfTier = PerfTier.FLAGSHIP
)

fun formatRatioLabel(ratio: Float): String =
    if (ratio < 0.95f) {
        val v = (ratio * 10).roundToInt() / 10f
        if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
    } else {
        "${ratio.roundToInt()}x"
    }

fun formatZoomValue(ratio: Float): String =
    if (ratio < 0.95f) formatRatioLabel(ratio) + "x"
    else if (ratio == ratio.roundToInt().toFloat()) "${ratio.roundToInt()}x"
    else "${(ratio * 10).roundToInt() / 10f}x"

/**
 * 35mm-equivalent focal length, using the full-frame diagonal.
 * This is the same physical comparison used by Camera-pro's lens discovery;
 * unlike sensor-width-only math it remains consistent across sensor aspect ratios.
 */
private fun equivalentFocalLength(chars: CameraCharacteristics): Float {
    val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        ?.firstOrNull() ?: return 0f
    val size = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
    val diagonal = sqrt(
        (size.width * size.width + size.height * size.height).toDouble()
    ).toFloat()
    if (diagonal <= 0f || !focal.isFinite()) return 0f
    return focal * 43.2666f / diagonal
}

private fun hasLogicalMultiCamera(chars: CameraCharacteristics): Boolean {
    val available = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?: return false
    return available.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
}

fun computeCaps(context: Context): DeviceCaps =
    try {
        computeCapsInternal(context)
    } catch (_: Throwable) {
        DeviceCaps()
    }

private fun computeCapsInternal(context: Context): DeviceCaps {
    val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val publicIds = runCatching { cm.cameraIdList.toList() }.getOrDefault(emptyList())
    val characteristics = mutableMapOf<String, CameraCharacteristics?>()
    fun chars(id: String): CameraCharacteristics? =
        characteristics.getOrPut(id) {
            runCatching { cm.getCameraCharacteristics(id) }.getOrNull()
        }

    val backIds = publicIds.filter { id ->
        chars(id)?.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
    }
    if (backIds.isEmpty()) return DeviceCaps(discoveredRearCameraCount = 0)

    // Prefer a logical multi-camera as the base route. Otherwise use the first
    // public rear camera, which is also the CameraX default rear route on normal HALs.
    val logicalId = backIds.firstOrNull { id -> chars(id)?.let(::hasLogicalMultiCamera) == true }
        ?: backIds.first()
    val logical = chars(logicalId) ?: return DeviceCaps(
        logicalCameraId = logicalId,
        discoveredRearCameraCount = backIds.size
    )
    val logicalZoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        logical.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
    } else null
    val logicalMinZoom = logicalZoomRange?.lower
        ?.takeIf { it.isFinite() && it > 0f } ?: 1f

    // Use the logical camera's advertised focal length as the preferred main
    // reference. If unavailable, infer the main physical lens nearest that
    // reference; then fall back to a conventional ~24mm-equivalent main lens.
    val logicalEq = equivalentFocalLength(logical)
    val physicalIds = runCatching { logical.physicalCameraIds.toList() }
        .getOrDefault(emptyList())
    val physicalEqs = physicalIds.mapNotNull { id ->
        chars(id)?.let { c ->
            equivalentFocalLength(c).takeIf { it > 0f }?.let { eq -> id to eq }
        }
    }
    val mainPhysicalEq = physicalEqs.minByOrNull { (_, eq) ->
        abs(eq - if (logicalEq > 0f) logicalEq else 24f)
    }?.second ?: 0f
    val publicEqs = backIds.mapNotNull { id ->
        chars(id)?.let { c ->
            equivalentFocalLength(c).takeIf { it > 0f }?.let { eq -> id to eq }
        }
    }
    val baseEq = when {
        mainPhysicalEq > 0f -> mainPhysicalEq
        logicalEq > 0f -> logicalEq
        publicEqs.isNotEmpty() -> publicEqs.minByOrNull { abs(it.second - 24f) }!!.second
        else -> 0f
    }

    val sessions = mutableListOf(
        LensSession(cameraId = null, ratio = 1f, eqMm = baseEq, label = "1x", kind = LensKind.MAIN)
    )
    if (baseEq > 0f) {
        for ((id, eq) in publicEqs) {
            // The default logical route already represents the main lens. Only
            // add independently enumerated Camera2 IDs as direct CameraX choices.
            if (id == logicalId) continue
            val ratio = eq / baseEq
            if (!ratio.isFinite() || ratio <= 0f) continue

            val lensChars = chars(id)
            val minFocus = lensChars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                ?: 0f
            val kind = when {
                minFocus >= 30f -> LensKind.MACRO
                ratio < 0.95f -> LensKind.ULTRA_WIDE
                ratio > 1.30f -> LensKind.TELEPHOTO
                else -> LensKind.MAIN
            }
            // Ignore duplicate 1x feeds; retain distinct focal lengths even
            // when the HAL uses non-standard zoom ratios such as 0.6x or 2.5x.
            if (abs(ratio - 1f) < 0.15f && kind != LensKind.MACRO) continue
            sessions += LensSession(
                cameraId = id,
                ratio = ratio,
                eqMm = eq,
                label = formatRatioLabel(ratio),
                kind = kind
            )
        }
    }

    val sortedSessions = sessions
        .distinctBy { it.cameraId ?: "logical:${it.ratio}" }
        .sortedBy { it.ratio }

    val physicalLensInventory = physicalEqs.mapNotNull { (id, eq) ->
        if (baseEq <= 0f) return@mapNotNull null
        val ratio = eq / baseEq
        if (!ratio.isFinite() || ratio <= 0f) return@mapNotNull null
        val physicalChars = chars(id)
        val minFocus = physicalChars
            ?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val kind = when {
            minFocus >= 30f -> LensKind.MACRO
            ratio < 0.95f -> LensKind.ULTRA_WIDE
            ratio > 1.30f -> LensKind.TELEPHOTO
            else -> LensKind.MAIN
        }
        LensSession(id, ratio, eq, formatRatioLabel(ratio), kind)
    }.sortedBy { it.ratio }

    val fpsRanges = logical.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
    val fpsOptions = listOf(24, 30, 60).filter { fps ->
        fpsRanges?.any { it.lower <= fps && it.upper >= fps } == true
    }
    val flash = logical.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
    val stabModes = logical.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
    val stab = stabModes?.any { it == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON } == true
    val oisModes = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
    val ois = oisModes?.any {
        it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
    } == true

    val sensorManager = runCatching {
        context.getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager
    }.getOrNull()
    val gyro = runCatching {
        sensorManager?.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE) != null
    }.getOrDefault(false)

    val perfTier = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val gb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
        when {
            am?.isLowRamDevice == true || gb < 3.5 -> PerfTier.ENTRY
            gb < 6.0 -> PerfTier.MID
            else -> PerfTier.FLAGSHIP
        }
    } catch (_: Throwable) {
        PerfTier.MID
    }

    return DeviceCaps(
        backSessions = sortedSessions,
        physicalLensInventory = physicalLensInventory,
        baseEqMm = baseEq,
        logicalMinZoomRatio = logicalMinZoom,
        logicalCameraId = logicalId,
        discoveredRearCameraCount = backIds.size,
        supportsLogicalMultiCamera = hasLogicalMultiCamera(logical),
        fpsOptions = fpsOptions.ifEmpty { listOf(30) },
        maxFps = fpsRanges?.maxOfOrNull { it.upper } ?: 30,
        hasFlashUnit = flash,
        timelapseAvailable = avcEncoderAvailable(),
        videoStabilization = stab,
        oisAvailable = ois,
        gyroAvailable = gyro,
        perfTier = perfTier
    )
}

private fun avcEncoderAvailable(): Boolean =
    try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            if (!info.isEncoder) return@any false
            val type = info.supportedTypes.firstOrNull {
                it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
            } ?: return@any false
            info.getCapabilitiesForType(type).colorFormats.any {
                it == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar ||
                    it == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            }
        }
    } catch (_: Throwable) {
        false
    }
