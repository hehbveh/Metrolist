package com.metrolist.shared.ui.mobile

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.ui.components.ModalBottomSheet
import com.metrolist.shared.ui.components.rememberModalSheetState
import com.metrolist.shared.ui.mixing.TransitionDiscardGuard
import com.metrolist.shared.ui.mixing.TransitionEditor
import com.metrolist.shared.ui.mixing.TransitionEditorTarget
import com.metrolist.shared.ui.playback.PlaybackController

/** The transition editor for [target]. [isCurrent] turns false once the two songs no longer follow each other. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MobileTransitionEditorSheet(
    target: TransitionEditorTarget,
    isCurrent: Boolean,
    playbackController: PlaybackController,
    onClose: () -> Unit,
) {
    val guard = remember(target) { TransitionDiscardGuard() }
    LaunchedEffect(isCurrent) { if (!isCurrent) guard.request(onClose) }
    DisposableEffect(target, playbackController) {
        val pair = listOf(target.from, target.to)
        playbackController.analyzeMixingFirst(target.playlistId, pair)
        onDispose { playbackController.stopAnalyzingMixingFirst(pair) }
    }
    // A swipe or the scrim would hide the sheet before asking, so unsaved edits keep it open.
    val sheetState =
        rememberModalSheetState { value ->
            val keepOpen = value == SheetValue.Hidden && guard.hasUnsavedEdits
            if (keepOpen) guard.request(onClose)
            !keepOpen
        }
    ModalBottomSheet(onDismissRequest = { guard.request(onClose) }, sheetState = sheetState) {
        TransitionEditor(
            playlistId = target.playlistId,
            from = target.from,
            to = target.to,
            guard = guard,
            onClose = onClose,
        )
    }
}

/** Whether [target]'s songs still follow each other in [songs], apart from unavailable ones. */
internal fun List<SongItem>.hasTransition(target: TransitionEditorTarget): Boolean =
    filterNot { it.isUnavailable }.zipWithNext().any { (from, to) -> from.id == target.from.id && to.id == target.to.id }
