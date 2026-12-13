package com.example.camera.ui.ios26

import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.camera.model.CameraAspectRatio
import com.example.camera.model.CameraMode
import com.example.camera.model.FlashMode
import com.example.camera.model.GridType
import com.example.camera.model.TimerMode
import com.example.camera.model.CameraResolution as OppoResolution
import com.example.camera.viewmodel.CameraViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * iOS 26 presentation layer bridged to Oppocam's Camera2 ViewModel.
 * The preview surface, capture engine, recording session and camera lifecycle
 * remain owned by Oppocam; this composable only supplies the replacement UI.
 */
@Composable
fun IosCameraChrome(
    viewModel: CameraViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val state = remember { CameraState(context) }
    val discoveredCaps = remember(context) { computeCaps(context) }

    val cameraMode by viewModel.cameraMode.collectAsStateWithLifecycle()
    val selectedLens by viewModel.selectedLens.collectAsStateWithLifecycle()
    val capabilities by viewModel.capabilities.collectAsStateWithLifecycle()
    val flashMode by viewModel.flashMode.collectAsStateWithLifecycle()
    val timerMode by viewModel.timerMode.collectAsStateWithLifecycle()
    val gridType by viewModel.gridType.collectAsStateWithLifecycle()
    val exposure by viewModel.exposureCompensation.collectAsStateWithLifecycle()
    val zoom by viewModel.currentZoom.collectAsStateWithLifecycle()
    val recording by viewModel.isRecordingVideo.collectAsStateWithLifecycle()
    val duration by viewModel.videoDurationSeconds.collectAsStateWithLifecycle()
    val selectedAspect by viewModel.selectedAspectRatio.collectAsStateWithLifecycle()
    val videoFps by viewModel.videoFps.collectAsStateWithLifecycle()
    val videoResolution by viewModel.engine.selectedVideoResolution.collectAsStateWithLifecycle()
    val supportedVideoResolutions = capabilities.supportedVideoResolutions
    val lastMedia by viewModel.lastCapturedMedia.collectAsStateWithLifecycle()
    val instantSwitch by viewModel.instantSwitchState.collectAsStateWithLifecycle()
    val actualEis by viewModel.actualEisHardwareActive.collectAsStateWithLifecycle()

    LaunchedEffect(
        cameraMode, selectedLens, capabilities, flashMode, timerMode, gridType,
        exposure, zoom, recording, duration, selectedAspect, videoFps,
        videoResolution, instantSwitch, actualEis
    ) {
        state.mode = if (cameraMode == CameraMode.PHOTO) CamMode.PHOTO else CamMode.VIDEO
        state.facingFront = selectedLens?.facing == CameraCharacteristics.LENS_FACING_FRONT
        state.flash = when (flashMode) {
            FlashMode.AUTO -> FlashSetting.AUTO
            FlashMode.ON -> FlashSetting.ON
            else -> FlashSetting.OFF
        }
        state.videoTorch = flashMode == FlashMode.TORCH
        state.timerSec = timerMode.seconds
        state.gridOn = gridType != GridType.NONE
        state.exposureIndex = exposure
        state.exposureMin = capabilities.minExposureCompensation
        state.exposureMax = capabilities.maxExposureCompensation
        state.exposureStep = capabilities.exposureCompensationStep
        state.zoomRatio = zoom
        state.zoomTarget = zoom
        state.currentSessionRatio = selectedLens?.baseZoomRatio ?: 1f
        state.sessionMinZoom = viewModel.getMinSupportedZoom()
        state.sessionMaxZoom = viewModel.getMaxSupportedZoom()
        state.isRecording = recording
        state.recordSeconds = duration
        state.fps = videoFps
        state.videoResOptions = buildVideoOptions(supportedVideoResolutions)
        state.videoRes = videoResolution?.let(::toVideoOption)
        state.caps = discoveredCaps.copy(
            fpsOptions = videoResolution?.let { viewModel.getSupportedFpsForResolution(it) }
                ?: capabilities.supportedFpsRanges,
            maxFps = capabilities.supportedFpsRanges.maxOrNull() ?: 30,
            hasFlashUnit = capabilities.supportsFlash,
            // Oppocam's EIS compatibility shim is deliberately disabled; do
            // not expose the source app's ACTION switch as a fake capability.
            videoStabilization = false,
            oisAvailable = false
        )
        state.capsReady = true
        state.nightExtAvailable = false
        state.bokehExtAvailable = false
        state.eisActive = actualEis
        state.eisCapped = false
        state.actionOn = false
        state.lensAutoSwitchEnabled = instantSwitch.isAutoSwitchToUltraWide
        state.lensTransitionAnimationEnabled = instantSwitch.isLensSwitchOverlapAnimationEnabled
        state.aspect = when (selectedAspect) {
            CameraAspectRatio.RATIO_16_9, CameraAspectRatio.RATIO_9_16 -> PhotoAspect.RATIO_16_9
            CameraAspectRatio.RATIO_1_1 -> PhotoAspect.SQUARE
            else -> PhotoAspect.RATIO_4_3
        }
    }

    LaunchedEffect(lastMedia?.uri) {
        val uri = lastMedia?.uri
        state.thumbBitmap = if (uri == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream -> BitmapFactory.decodeStream(stream) }
                }.getOrNull()
            }
        }
    }

    BackHandler(enabled = state.settingsOpen || state.sheet != SheetKind.NONE || state.dialVisible) {
        when {
            state.settingsOpen -> state.settingsOpen = false
            state.sheet != SheetKind.NONE -> state.sheet = SheetKind.NONE
            state.dialVisible -> state.dialVisible = false
        }
    }

    val actions = remember(viewModel, context) {
        CameraActions(
            onModeSelect = { mode ->
                state.mode = mode
                when (mode) {
                    CamMode.PHOTO -> viewModel.setCameraMode(CameraMode.PHOTO)
                    CamMode.VIDEO -> viewModel.setCameraMode(CameraMode.VIDEO)
                    else -> state.toast = "${mode.label} is not supported by the Camera2 screen yet"
                }
            },
            onOpenSheet = { state.sheet = it },
            onCloseSheet = { state.sheet = SheetKind.NONE },
            onShutterTap = { viewModel.onMainActionButtonClick() },
            onShutterHoldStart = {
                if (state.mode == CamMode.PHOTO) {
                    if (viewModel.isUltraFastShutterEnabled.value) viewModel.onFastShutterHoldStart()
                } else {
                    viewModel.onMainActionButtonClick()
                }
            },
            onShutterHoldEnd = {
                if (state.mode == CamMode.PHOTO) {
                    if (viewModel.isUltraFastShutterEnabled.value) viewModel.onFastShutterHoldEnd()
                } else if (viewModel.isRecordingVideo.value) {
                    viewModel.onMainActionButtonClick()
                }
            },
            onFlip = { viewModel.toggleCameraFacing() },
            onZoomTo = { viewModel.setZoom(it, isPresetTap = true) },
            onZoomDial = { viewModel.setZoom(it, isPresetTap = false) },
            onDialShow = { state.dialVisible = true },
            onFlash = { setting ->
                viewModel.setFlashMode(
                    when (setting) {
                        FlashSetting.OFF -> FlashMode.OFF
                        FlashSetting.AUTO -> FlashMode.AUTO
                        FlashSetting.ON -> FlashMode.ON
                    }
                )
            },
            onToggleTorch = { viewModel.cycleFlashMode() },
            onTimer = { seconds ->
                viewModel.setTimerMode(
                    when (seconds) {
                        3 -> TimerMode.SEC_3
                        5 -> TimerMode.SEC_5
                        10 -> TimerMode.SEC_10
                        else -> TimerMode.OFF
                    }
                )
            },
            onAspect = { aspect ->
                state.aspect = aspect
                state.previewFilled = false
                viewModel.engine.setPreviewAspectRatio(
                    when (aspect) {
                        PhotoAspect.RATIO_4_3 -> 4f / 3f
                        PhotoAspect.RATIO_16_9 -> 16f / 9f
                        PhotoAspect.SQUARE -> 1f
                    }
                )
            },
            onExposure = { viewModel.setExposureCompensation(it) },
            onVideoRes = { option ->
                supportedVideoResolutions
                    .filter { qualityName(it) == option.qualityName }
                    .maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?.let(viewModel::selectVideoResolution)
                    ?: run { state.toast = "${option.label} is not available on this lens" }
            },
            onFps = { viewModel.setVideoFps(it) },
            onToggleGrid = {
                viewModel.setGridType(if (gridType == GridType.NONE) GridType.THIRDS else GridType.NONE)
            },
            onToggleNight = {
                state.toast = "Night mode is not exposed by the active Camera2 engine"
            },
            onThumbnailTap = { viewModel.openGallery(context) },
            onPanoCancel = {}
        )
    }

    Box(modifier.fillMaxSize()) {
        Controls26(state = state, actions = actions)
        if (state.settingsOpen) {
            IosCameraSettingsScreen(
                state = state,
                onBack = { state.settingsOpen = false },
                onGridChanged = { enabled ->
                    viewModel.setGridType(if (enabled) GridType.THIRDS else GridType.NONE)
                },
                onLensAutoSwitchChanged = { viewModel.setAutoSwitchToUltraWide(it) },
                onLensTransitionAnimationChanged = { viewModel.setLensSwitchOverlapAnimationEnabled(it) },
                onPreferredUltraWideCameraSelected = { cameraId ->
                    val lens = cameraId?.let { id ->
                        viewModel.engine.availableLenses.value.firstOrNull { it.cameraId == id }
                    }
                    if (lens != null) viewModel.selectLens(lens) else viewModel.switchToMainInstant()
                }
            )
        }
    }
}

private fun buildVideoOptions(resolutions: List<OppoResolution>): List<VideoResOption> {
    val options = resolutions
        .groupBy(::qualityName)
        .mapNotNull { (quality, entries) ->
            val label = when (quality) {
                "UHD" -> "4K"
                "FHD" -> "HD"
                "HD" -> "720p"
                else -> "SD"
            }
            VideoResOption(label, quality)
        }
    return listOf("UHD", "FHD", "HD", "SD")
        .mapNotNull { name -> options.firstOrNull { it.qualityName == name } }
}

private fun qualityName(resolution: OppoResolution): String = when {
    maxOf(resolution.width, resolution.height) >= 3840 -> "UHD"
    maxOf(resolution.width, resolution.height) >= 1920 -> "FHD"
    maxOf(resolution.width, resolution.height) >= 1280 -> "HD"
    else -> "SD"
}

private fun toVideoOption(resolution: OppoResolution): VideoResOption {
    val quality = qualityName(resolution)
    val label = when (quality) {
        "UHD" -> "4K"
        "FHD" -> "HD"
        "HD" -> "720p"
        else -> "SD"
    }
    return VideoResOption(label, quality)
}
