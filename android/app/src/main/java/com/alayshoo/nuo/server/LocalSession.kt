package com.alayshoo.nuo.server

import androidx.compose.runtime.staticCompositionLocalOf

/** The app's session with its server, for screens deep in the tree (the goal sheet, settings). */
val LocalSession = staticCompositionLocalOf<Session> { error("No Session provided") }
