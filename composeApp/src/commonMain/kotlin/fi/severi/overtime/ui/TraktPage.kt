package fi.severi.overtime.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fi.severi.overtime.AppViewModel
import fi.severi.overtime.data.TraktDeviceCode
import fi.severi.overtime.data.TraktSignIn
import fi.severi.overtime.data.nowMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TRAKT_NEW_APP_URL = "https://trakt.tv/oauth/applications/new"

/**
 * Settings > Trakt: the user's own Trakt API app (Client ID, and the secret if Trakt gave one), sign-in
 * with a code, and what gets sent while watching. Changes here apply at once, not on Save.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ColumnScope.TraktPage(vm: AppViewModel) {
    val trakt = vm.trakt
    val config by trakt.config.collectAsState()
    val uriHandler = LocalUriHandler.current
    @Suppress("DEPRECATION") // LocalClipboard's ClipEntry has no common text constructor yet.
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf<TraktDeviceCode?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pollJob by remember { mutableStateOf<Job?>(null) }

    fun cancelSignIn() {
        pollJob?.cancel()
        pollJob = null
        code = null
        working = false
    }

    fun startSignIn() {
        cancelSignIn()
        error = null
        working = true
        pollJob = scope.launch {
            val device = try {
                trakt.startSignIn()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e::class.simpleName
                working = false
                return@launch
            }
            code = device
            working = false
            var interval = device.intervalSec.coerceAtLeast(1)
            while (nowMillis() < device.expiresAt) {
                delay(interval * 1000L)
                when (trakt.checkSignIn(device)) {
                    TraktSignIn.PENDING -> Unit
                    TraktSignIn.SLOW_DOWN -> interval = (interval + 5).coerceAtMost(60)
                    TraktSignIn.DONE -> {
                        code = null
                        // The watchlist row shows the next time Movies & series opens.
                        return@launch
                    }
                    TraktSignIn.DENIED -> {
                        code = null
                        error = "Sign-in was declined on Trakt."
                        return@launch
                    }
                    TraktSignIn.EXPIRED -> break
                    TraktSignIn.FAILED -> {
                        code = null
                        error = "Trakt sign-in failed, try again."
                        return@launch
                    }
                }
            }
            code = null
            error = "The code expired. Sign in again."
        }
    }

    if (config.signedIn) {
        SectionHeader("Account")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (config.username.isNotBlank()) "Signed in to Trakt as ${config.username}" else "Signed in to Trakt",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { trakt.signOut() }, shapes = ButtonDefaults.shapes()) { Text("Sign out") }
        }
        Text(
            "Your watchlist shows as a row in Movies & series, with each title found in your provider's library.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SectionHeader("While watching")
        SwitchRow(
            "Scrobble",
            "Shows on Trakt what you're watching and keeps your progress",
            config.scrobble,
            trakt::setScrobble,
        )
        SwitchRow(
            "Mark as watched",
            "A movie or episode played past 80% goes to your Trakt history",
            config.markWatched,
            trakt::setMarkWatched,
        )
        return
    }

    var clientId by remember { mutableStateOf(config.clientId) }
    var clientSecret by remember { mutableStateOf(config.clientSecret) }
    SectionHeader("Trakt API app")
    Text(
        "Overtime signs in with your own Trakt API app. Create one on trakt.tv (any name; Redirect URI: " +
            "urn:ietf:wg:oauth:2.0:oob) and paste its Client ID here, plus the Client secret if Trakt gave one. " +
            "They stay on this PC.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TextButton(onClick = { uriHandler.openUri(TRAKT_NEW_APP_URL) }, shapes = ButtonDefaults.shapes()) {
        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
        Text("Create an app on trakt.tv")
    }
    OutlinedTextField(
        value = clientId,
        onValueChange = { clientId = it },
        label = { Text("Client ID") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = clientSecret,
        onValueChange = { clientSecret = it },
        label = { Text("Client secret (if any)") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
    )
    val changed = clientId.trim() != config.clientId || clientSecret.trim() != config.clientSecret
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(
            onClick = {
                cancelSignIn()
                trakt.setApp(clientId, clientSecret)
            },
            enabled = changed && clientId.isNotBlank(),
            shapes = ButtonDefaults.shapes(),
        ) { Text("Save keys") }
        if (config.hasApp && !changed) {
            Button(onClick = ::startSignIn, enabled = !working && code == null, shapes = ButtonDefaults.shapes()) {
                Text("Sign in to Trakt")
            }
        }
        if (working) LoadingIndicator(Modifier.size(28.dp))
    }
    code?.let { device ->
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Go to ${device.verificationUrl} and enter this code:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectionContainer {
                    Text(
                        device.userCode,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 32.sp,
                        letterSpacing = 4.sp,
                    )
                }
                Button(
                    onClick = {
                        clipboard.setText(AnnotatedString(device.userCode))
                        uriHandler.openUri(device.verificationUrl)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Copy code and open Trakt") }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LoadingIndicator(Modifier.size(20.dp))
                    Text(
                        "Waiting for you to enter the code…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = ::cancelSignIn, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
            }
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
}
