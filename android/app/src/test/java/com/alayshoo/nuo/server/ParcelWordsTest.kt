package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.parcels.Parcel
import com.alayshoo.nuo.ui.parcels.ParcelEvent
import com.alayshoo.nuo.ui.parcels.headline
import com.alayshoo.nuo.ui.parcels.line
import com.alayshoo.nuo.ui.parcels.plainNumber
import com.alayshoo.nuo.ui.parcels.short
import com.alayshoo.nuo.ui.parcels.whenAndWhere
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a parcel's card says, and which pasted texts are a number by themselves. */
class ParcelWordsTest {
    private val now = LocalDateTime.of(2026, 12, 30, 10, 0) // a Wednesday
    private val lisbon = ZoneId.of("Europe/Lisbon")
    private fun parcel(stage: String?, inDays: Long? = null) =
        Parcel("RR123456785PT", carrierName = "CTT", stage = stage, expected = inDays?.let { now.toLocalDate().plusDays(it) })

    @Test
    fun theHeadlineSaysWhenItComesOrWhatToDo() {
        assertEquals("Arrives today", parcel("in_transit", 0).headline(now))
        assertEquals("Arrives tomorrow", parcel("in_transit", 1).headline(now))
        assertEquals("Arrives Sat", parcel("in_transit", 3).headline(now))
        assertEquals("Arrives 12 Jan", parcel("customs", 13).headline(now))
        // The day gone by, it no longer says so.
        assertEquals("On the way", parcel("in_transit", -1).headline(now))
        assertEquals("Arrives today", parcel("out_for_delivery").headline(now))
        assertEquals("Collect by Fri", parcel("ready_for_pickup").copy(collectBy = now.toLocalDate().plusDays(2)).headline(now))
        assertEquals("Ready to collect", parcel("ready_for_pickup").headline(now))
        assertEquals("Looking it up", parcel(null).headline(now))
        assertEquals("No news yet", parcel(null).copy(problem = "CTT doesn't know this number yet.").headline(now))
    }

    @Test
    fun theLineUnderItAddsWhereItIsAndWhoHasIt() {
        assertEquals("On the way · CTT", parcel("in_transit", 3).line(now, lisbon))
        assertEquals("Out for delivery · CTT", parcel("out_for_delivery").line(now, lisbon))
        assertEquals("Locker 4 · CTT", parcel("ready_for_pickup").copy(collectAt = "Locker 4").line(now, lisbon))
        val done = parcel("delivered").copy(events = listOf(ParcelEvent("2026-12-29T17:00:00Z", "Delivered", null)))
        assertEquals("Yesterday · CTT", done.line(now, lisbon))
        assertEquals("RR12…85PT", Parcel("RR123456785PT").line(now, lisbon))
        assertEquals("RR12…85PT", parcel(null).short)
    }

    @Test
    fun aScanIsToldInTheReadersTime() {
        val paris = ZoneId.of("Europe/Paris")
        assertEquals("Today, 09:12 · Lisboa", ParcelEvent("2026-12-30T08:12:00Z", "x", "Lisboa").whenAndWhere(now, paris))
        assertEquals("Today, 08:12", ParcelEvent("2026-12-30T08:12:00", "x", null).whenAndWhere(now, paris))
        assertEquals("28 Dec · Madrid", ParcelEvent("2026-12-28", "x", "Madrid").whenAndWhere(now, paris))
        assertEquals("", ParcelEvent(null, "x", null).whenAndWhere(now, paris))
    }

    @Test
    fun aNumberByItselfNeedsNoLookingUp() {
        assertEquals("RR123456785PT", plainNumber(" rr 123 456 785 pt "))
        assertEquals("1Z999AA10123456784", plainNumber("1Z 999 AA1 01 2345 6784"))
        for (t in listOf("", "hello", "Your order 123456", "https://ctt.pt/?n=RR123456785PT", "12")) assertNull(t, plainNumber(t))
    }
}
