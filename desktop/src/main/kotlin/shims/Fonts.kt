package androidx.compose.ui.text.font

import com.alayshoo.nuo.R

// The phone's own font files, by the number the generated `R` gives them. Without defaults, so they're picked
// over the ones in Compose that take a number and only work on Android.

fun Font(resId: Int, weight: FontWeight): Font = androidx.compose.ui.text.platform.Font(R.file(resId), weight)

fun Font(resId: Int, weight: FontWeight, variationSettings: FontVariation.Settings): Font =
    androidx.compose.ui.text.platform.Font(R.file(resId), weight, FontStyle.Normal, variationSettings)
