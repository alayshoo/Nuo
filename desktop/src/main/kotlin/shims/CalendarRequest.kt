package com.alayshoo.nuo.widget

import com.alayshoo.nuo.ui.calendar.EventFill
import java.time.LocalDate

/** What the phone's widget asks of its Calendar tab; nothing asks it here. */
data class CalendarRequest(val day: LocalDate?, val add: Boolean, val event: EventFill? = null)
