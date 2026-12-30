package androidx.compose.ui.res

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import com.alayshoo.nuo.R

/** The phone's own vector files, by the number the generated `R` gives them. */
@Suppress("DEPRECATION")
@Composable
fun painterResource(id: Int): Painter = painterResource(R.file(id))
