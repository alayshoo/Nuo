package com.alayshoo.nuo.ui.shell

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.alayshoo.nuo.R

/** The top-level places, in dock order: the chat with Nuo first, and where the app opens. */
enum class Destination(@DrawableRes val icon: Int, @StringRes val label: Int) {
    Nuo(R.drawable.ic_tab_nuo, R.string.tab_nuo),
    Calendar(R.drawable.ic_tab_calendar, R.string.tab_calendar),
    Notes(R.drawable.ic_tab_notes, R.string.tab_notes),
    Health(R.drawable.ic_tab_health, R.string.tab_health),
    Finance(R.drawable.ic_tab_finance, R.string.tab_finance),
}
