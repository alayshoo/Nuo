package com.alayshoo.nuo

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.animation.PathInterpolator
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.animation.doOnEnd
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.splashscreen.SplashScreenViewProvider
import androidx.activity.viewModels
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alayshoo.nuo.server.KeystoreCredentialStore
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.server.authenticate
import com.alayshoo.nuo.ui.connect.ConnectFlow
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme

/** Holds the session across rotations, so a turn of the phone doesn't ask for a fingerprint again. */
class SessionModel(app: android.app.Application) : AndroidViewModel(app) {
    val session = Session(KeystoreCredentialStore(app), scope = viewModelScope).apply { start() }
}

/** A FragmentActivity, since the fingerprint prompt is a fragment. */
class MainActivity : FragmentActivity() {
    private val model: SessionModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        splash.setOnExitAnimationListener(::playSplashExit)

        // Transparent system bars whose icons follow the light or dark theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )

        val session = model.session
        // The prompt belongs to whichever activity is showing.
        session.authenticate = { title -> authenticate(title) }

        setContent {
            NuoTheme {
                ConnectFlow(session) { NuoShell(session) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Back after a while, the ledger may have changed on the server.
        model.session.refreshIfStale()
    }

    /**
     * Nuo shrinks and fades away, then the splash dissolves into the app.
     * The splash and the app share the canvas colour, so only Nuo visibly moves.
     * Uses M3's emphasized-accelerate easing, the curve for elements leaving
     * the screen.
     */
    private fun playSplashExit(provider: SplashScreenViewProvider) {
        val icon: View = provider.iconView
        val emphasizedAccelerate = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
        val iconOut = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(icon, View.SCALE_X, 1f, 0.7f),
                ObjectAnimator.ofFloat(icon, View.SCALE_Y, 1f, 0.7f),
                ObjectAnimator.ofFloat(icon, View.ALPHA, 1f, 0f),
            )
            duration = 200
            interpolator = emphasizedAccelerate
        }
        val viewOut = ObjectAnimator.ofFloat(provider.view, View.ALPHA, 1f, 0f).apply {
            duration = 150
        }
        AnimatorSet().apply {
            playSequentially(iconOut, viewOut)
            doOnEnd { provider.remove() }
            start()
        }
    }
}
