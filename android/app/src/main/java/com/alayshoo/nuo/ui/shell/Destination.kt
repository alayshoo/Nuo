package com.alayshoo.nuo.ui.shell

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.alayshoo.nuo.R

/** The four top-level places, in dock order. */
enum class Destination(@DrawableRes val icon: Int, @StringRes val label: Int) {
    Home(R.drawable.ic_tab_home, R.string.tab_home),
    Nuo(R.drawable.ic_tab_nuo, R.string.tab_nuo),
    Health(R.drawable.ic_tab_health, R.string.tab_health),
    Finance(R.drawable.ic_tab_finance, R.string.tab_finance),
}
