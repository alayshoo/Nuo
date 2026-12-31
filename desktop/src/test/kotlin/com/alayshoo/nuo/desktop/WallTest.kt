package com.alayshoo.nuo.desktop

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.notes.WallMotion
import com.alayshoo.nuo.ui.notes.onWall
import com.alayshoo.nuo.ui.notes.rememberWallMotion
import com.alayshoo.nuo.ui.notes.wall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class WallTest {
    /** Scrolled out of view partway to its new place and back, a card is in it, also with the focus, which keeps it up meanwhile. */
    @Test fun aCardScrolledAwayOnItsWayComesBackInPlace() {
        for (focused in listOf(false, true)) runDesktopComposeUiTest(660, 400) {
            var columns by mutableStateOf(3)
            lateinit var motion: WallMotion
            setContent {
                motion = rememberWallMotion()
                LazyVerticalStaggeredGrid(
                    StaggeredGridCells.Fixed(columns), Modifier.size(660.dp, 400.dp).wall(motion, columns, start = 0.dp, end = 0.dp), motion.state, PaddingValues(0.dp),
                ) {
                    items((0 until 60).toList(), key = { it }) { n -> Box(Modifier.fillMaxWidth().height(100.dp).onWall(motion, n, Color.Red).testTag("card-$n").focusable()) }
                }
            }
            if (focused) onNodeWithTag("card-1").requestFocus()
            waitForIdle()
            mainClock.autoAdvance = false
            columns = 2
            repeat(5) { mainClock.advanceTimeByFrame() }
            assertNotEquals("on its way", 330f, onNodeWithTag("card-1").fetchSemanticsNode().positionInRoot.x, 5f)
            runOnIdle { motion.state.dispatchRawDelta(900f) }
            mainClock.advanceTimeByFrame()
            runOnIdle { motion.state.dispatchRawDelta(-900f) }
            mainClock.advanceTimeBy(1_500)
            assertEquals("focused: $focused", 330f, onNodeWithTag("card-1").fetchSemanticsNode().positionInRoot.x, 0.5f)
        }
    }
}
