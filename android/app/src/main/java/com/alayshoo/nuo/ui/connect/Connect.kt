package com.alayshoo.nuo.ui.connect

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Phase
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.components.NuoField
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import com.alayshoo.nuo.ui.theme.Poppins
import kotlinx.coroutines.delay

private val Title = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 34.sp)

/**
 * Everything before the app: the server's address, then setting it up or
 * pairing with it, and unlocking once paired. [app] is shown once ready.
 */
@Composable
fun ConnectFlow(session: Session, app: @Composable () -> Unit) {
    val phase = session.phase
    val fadeInSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val fadeOutSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedContent(
        targetState = phase::class,
        transitionSpec = { fadeIn(fadeInSpec) togetherWith fadeOut(fadeOutSpec) },
        label = "connect",
        // A class hashes differently each time the app starts: under its name, the app finds what it saved before Android closed it.
        contentKey = { it.java.name },
    ) { kind ->
        // Each phase keeps its latest state, read fresh rather than from the transition's snapshot.
        when (kind) {
            Phase.Ready::class -> app()
            Phase.Connect::class -> (session.phase as? Phase.Connect)?.let { p ->
                AddressScreen(p.address, session.busy, session.error, onContinue = session::connect)
            }
            Phase.Setup::class -> (session.phase as? Phase.Setup)?.let { p ->
                SetupScreen(p.address, session.busy, session.error, onSetup = session::setup, onBack = session::changeServer)
            }
            Phase.Pair::class -> (session.phase as? Phase.Pair)?.let { p ->
                PairScreen(p.address, p.note, session.busy, session.error, session.retryAt, onPair = session::pair, onBack = session::changeServer)
            }
            Phase.Locked::class -> {
                // Asks for a fingerprint straight away; the button is there if the prompt was dismissed.
                LaunchedEffect(Unit) { if (session.promptOnLocked) { session.promptOnLocked = false; session.unlock() } }
                LockedScreen(session.busy, session.error, onUnlock = session::unlock)
            }
            else -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
        }
    }
}

/** The server's address on the tailnet. */
@Composable
fun AddressScreen(initial: String, busy: Boolean, error: String?, onContinue: (String) -> Unit) {
    var address by rememberSaveable { mutableStateOf(initial) }
    val ready = address.isNotBlank() && !busy
    val public = address.isNotBlank() && !com.alayshoo.nuo.server.DeviceApi.isPrivate(address)
    ConnectPage(
        title = "Connect to your server",
        body = "Nuo keeps your money, health and chats on your own server, and this phone talks to it over your tailnet. Make sure Tailscale is on, then enter the server's address.",
        busy = busy,
        error = error,
        // Over the open internet, going on is a choice made with the warning in view.
        action = if (busy) "Checking…" else if (public) "Continue anyway" else "Continue",
        actionEnabled = ready,
        onAction = { onContinue(address) },
    ) {
        NuoField(
            address, { address = it.trim() }, "http://nuo-home:8740",
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
            actions = KeyboardActions(onGo = { if (ready) onContinue(address) }),
            enabled = !busy,
        )
        if (public) {
            androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
            Text(
                "This address isn't on your tailnet, so the first time, Nuo can't tell whether it's really your server that answers. Use the server's Tailscale name, or https.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** A server that has never been set up: choose the passphrase that unlocks it. */
@Composable
fun SetupScreen(address: String, busy: Boolean, error: String?, onSetup: (String) -> Unit, onBack: () -> Unit) {
    // Plain remember: a passphrase never goes into saved instance state.
    var passphrase by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val long = passphrase.length >= Session.MinPassphrase
    val same = again.isNotEmpty() && again == passphrase
    BackHandler(enabled = !busy, onBack = onBack)
    ConnectPage(
        title = "Choose a passphrase",
        body = "It unlocks everything on your server, and it's the only way back in: if you forget it, your data is gone for good. Four or five random words, written down somewhere safe, work well.",
        server = address,
        busy = busy,
        error = error,
        action = if (busy) "Setting up…" else "Set up server",
        actionEnabled = long && same && !busy,
        onAction = { onSetup(passphrase) },
        onBack = onBack.takeUnless { busy },
    ) {
        val secret = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Next)
        NuoField(passphrase, { passphrase = it }, "Passphrase", keyboard = secret, secret = true, enabled = !busy)
        Spacer(Modifier.height(10.dp))
        NuoField(again, { again = it }, "Type it again", keyboard = secret.copy(imeAction = ImeAction.Done), secret = true, enabled = !busy)
        Spacer(Modifier.height(16.dp))
        Check("At least ${Session.MinPassphrase} characters", long)
        Spacer(Modifier.height(6.dp))
        Check("Both the same", same)
    }
}

/** A server that is set up already: its passphrase pairs this phone. */
@Composable
fun PairScreen(address: String, note: String?, busy: Boolean, error: String?, retryAt: Long?, onPair: (String) -> Unit, onBack: () -> Unit) {
    var passphrase by remember { mutableStateOf("") }
    // After too many wrong tries the server waits a little; the button counts it down.
    var now by androidx.compose.runtime.remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(retryAt) {
        while (retryAt != null && now < retryAt) { delay(250); now = System.currentTimeMillis() }
    }
    val wait = retryAt?.let { ((it - now + 999) / 1000).coerceAtLeast(0) } ?: 0
    BackHandler(enabled = !busy, onBack = onBack)
    ConnectPage(
        title = "Enter your passphrase",
        body = "This server is set up already. Its passphrase pairs this phone with it; a phone paired before is signed out.",
        server = address,
        note = note,
        busy = busy,
        error = error,
        action = when {
            busy -> "Pairing…"
            wait > 0 -> "Try again in $wait s"
            else -> "Pair this phone"
        },
        actionEnabled = passphrase.isNotEmpty() && !busy && wait == 0L,
        onAction = { onPair(passphrase) },
        onBack = onBack.takeUnless { busy },
    ) {
        NuoField(
            passphrase, { passphrase = it }, "Passphrase",
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            secret = true, enabled = !busy,
        )
    }
}

/** Paired, but the phone's key is behind a fingerprint, face or screen lock. */
@Composable
fun LockedScreen(busy: Boolean, error: String?, onUnlock: () -> Unit) {
    ConnectPage(
        title = "Nuo is locked",
        body = "Unlock with your fingerprint, face or screen lock. Nuo opens your server with it too, if it restarted.",
        busy = busy,
        error = error,
        action = if (busy) "Unlocking…" else "Unlock",
        actionEnabled = !busy,
        onAction = onUnlock,
    ) {}
}

/** The layout every screen here shares: Nuo, a title and a few lines, what to fill in, and one button at the foot. */
@Composable
private fun ConnectPage(
    title: String,
    body: String,
    busy: Boolean,
    error: String?,
    action: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
    server: String? = null,
    note: String? = null,
    onBack: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.surface)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(Modifier.fillMaxWidth().height(com.alayshoo.nuo.ui.components.TopBarHeight).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) NuoIconButton(R.drawable.ic_back, "Back", onClick = onBack)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Spacer(Modifier.height(12.dp))
            NuoBall(if (busy) NuoMood.Working else NuoMood.Idle, size = 56.dp, seed = 7)
            Spacer(Modifier.height(28.dp))
            Text(title, style = Title, color = colors.onSurface)
            Spacer(Modifier.height(10.dp))
            Text(body, style = MaterialTheme.typography.bodyLarge, color = colors.onSecondaryContainer)
            if (server != null) {
                Spacer(Modifier.height(14.dp))
                Row(
                    Modifier.clip(CircleShape).background(colors.surfaceContainer).padding(start = 10.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_server), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(server.removePrefix("http://").removePrefix("https://"), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                }
            }
            if (note != null) {
                Spacer(Modifier.height(16.dp))
                Text(
                    note, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.secondaryContainer).padding(16.dp),
                )
            }
            Spacer(Modifier.height(28.dp))
            content()
            Spacer(Modifier.height(24.dp))
        }
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (error != null) Text(error, style = MaterialTheme.typography.bodyMedium, color = colors.error)
            NuoButton(action, onAction, enabled = actionEnabled)
        }
    }
}

/** A requirement, ticked once met. */
@Composable
private fun Check(label: String, met: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 6.dp)) {
        Box(
            Modifier.size(20.dp).clip(CircleShape).background(if (met) colors.primary else colors.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (met) Icon(painterResource(R.drawable.ic_check), null, tint = colors.onPrimary, modifier = Modifier.size(14.dp))
        }
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = if (met) colors.onSurface else colors.onSurfaceVariant)
    }
}
