package com.alayshoo.nuo.ui.finance

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class WidgetStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun removingEveryWidgetIsKept() {
        assertEquals(DefaultWidgets, WidgetStore(context).load())
        WidgetStore(context).save(emptyList())
        assertEquals(emptyList<Widget>(), WidgetStore(context).load())
    }
}
