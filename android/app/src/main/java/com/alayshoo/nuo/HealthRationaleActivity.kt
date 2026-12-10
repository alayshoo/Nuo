package com.alayshoo.nuo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.theme.NuoTheme

/**
 * What Health Connect shows when someone asks why Nuo wants their health data:
 * what it reads, and that it stays on the phone.
 */
class HealthRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NuoTheme {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).safeDrawingPadding()) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(start = 24.dp, end = 24.dp, top = TopBarBottom, bottom = 24.dp),
                    ) {
                        val body = MaterialTheme.typography.bodyLarge
                        val color = MaterialTheme.colorScheme.onSurface
                        Text("Nuo reads what Health Connect already knows about you, so it can show it in one place: activity, heart, sleep, body measurements, vitals, nutrition, cycle and mindfulness.", style = body, color = color)
                        Spacer(Modifier.height(16.dp))
                        Text("It only reads. Nothing is written back to Health Connect, and what it reads is backed up to your own Nuo server, in its encrypted health vault. It isn't sent to any model.", style = body, color = color)
                        Spacer(Modifier.height(16.dp))
                        Text("You can choose which kinds of data Nuo may read, and change that at any time in Health Connect.", style = body, color = color)
                    }
                    NuoTopBar(title = "Nuo and your health data", onOpenMenu = ::finish, icon = R.drawable.ic_back, iconDescription = "Back")
                }
            }
        }
    }
}
