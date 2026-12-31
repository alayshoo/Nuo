package com.alayshoo.nuo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.alayshoo.nuo.ui.nuo.LocalNuoAsleep
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nuo left alone, played frame by frame; the pictures land in build/shots/sleep. */
@OptIn(ExperimentalCoroutinesApi::class)
class SleepTest {
    private val clock = TestCoroutineScheduler()
    private var asleep by mutableStateOf(false)
    private var mood by mutableStateOf(NuoMood.Idle)
    private val shown = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
    private val scene = ImageComposeScene(240, 240, Density(4f), StandardTestDispatcher(clock)) {
        CompositionLocalProvider(LocalNuoAsleep provides asleep, LocalLifecycleOwner provides shown) {
            Box(Modifier.background(Color.White).padding(12.dp)) { NuoBall(mood, size = 34.dp, seed = 4) }
        }
    }

    /** Plays [ms] and says how many frames were asked for, with a picture every [every] ms. */
    private fun play(ms: Int, name: String? = null, every: Int = 400): Int {
        var frames = 0
        for (t in 0 until ms step 16) {
            clock.advanceTimeBy(16); clock.runCurrent()
            if (scene.hasInvalidations()) frames++
            val image = scene.render(clock.currentTime * 1_000_000)
            clock.runCurrent()
            if (name != null && t % every < 16) File(System.getProperty("nuo.shots"), "sleep").apply { mkdirs() }
                .resolve("%s-%05d.png".format(name, t)).writeBytes(image.encodeToData()!!.bytes)
        }
        return frames
    }

    @Test fun leftAloneItSleepsWithoutAFrame() {
        assertTrue(play(5_000) > 0)
        asleep = true
        play(12_000, "doze")
        assertEquals(0, play(120_000))
        asleep = false
        assertTrue(play(2_000, "wake", every = 100) > 0)
    }

    @Test fun workWakesIt() {
        asleep = true
        play(12_000)
        assertEquals(0, play(5_000))
        mood = NuoMood.Working
        assertTrue(play(5_000, "work") > 100)
        // Done with it, it stays up a while, then goes back to sleep.
        mood = NuoMood.Idle
        assertTrue(play(20_000) > 0)
        play(25_000)
        assertEquals(0, play(60_000))
    }
}
