package com.github.jvsena42.mandacaru.presentation.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.flow.first

/**
 * Scrolls a tab to what [aboveBar] marks. The bar of tabs is drawn over the end of the tab, so a
 * plain scroll stops with it at the edge of the screen, behind the bar.
 */
@OptIn(ExperimentalFoundationApi::class)
class AboveBar {
    internal val requester = BringIntoViewRequester()
    internal var size by mutableStateOf(IntSize.Zero)

    /** With [coveredPx] the height of what covers the end of the tab. */
    suspend fun bringIntoView(coveredPx: Float) {
        val measured = snapshotFlow { size }.first { it != IntSize.Zero }
        requester.bringIntoView(Rect(0f, 0f, measured.width.toFloat(), measured.height + coveredPx))
    }
}

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.aboveBar(target: AboveBar): Modifier =
    onSizeChanged { target.size = it }.bringIntoViewRequester(target.requester)

/**
 * Whether [page] is the open tab, and no other one was tapped. [AboveBar] moves the tabs too, so a
 * page that is only built beside the open one, or is being left, must not use it.
 */
fun PagerState.isOpenTab(page: Int): Boolean = settledPage == page && targetPage == page
