// SpotifyBaseSettingsScreen.kt
// Dedicated settings page to configure and control Spotify Premium (App Remote SDK) as Mochy's audio engine
// and synchronize the user's Spotify library.

package com.mochyy.mochymusic.ui.screens.settings

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.backend.ServiceIntegrationBackend
import com.mochyy.mochymusic.importer.ServiceSyncEngine
import com.mochyy.mochymusic.module.ServiceIds
import com.mochyy.mochymusic.playback.spotify.SpotifyConnectionState
import com.mochyy.mochymusic.playback.spotify.SpotifyRemoteEngine
import com.mochyy.mochymusic.playback.spotify.SpotifyRemoteEntryPoint
import com.mochyy.mochymusic.ui.component.AppSwitch
import com.mochyy.mochymusic.ui.component.TopToaster
import com.mochyy.mochymusic.ui.screens.settings.integrations.integrationManageRoute
import com.mochyy.mochymusic.ui.theme.CircleShape
import com.mochyy.mochymusic.ui.theme.InterFontFamily
import com.mochyy.mochymusic.ui.theme.RoundedCornerShape
import dagger.hilt.android.EntryPointAccessors

const val SpotifyBaseSettingsRoute = "spotify_base_settings"

private val SpotifyGreen = Color(0xFF1DB954)
private val CardBg = Color(0xFF161618)
private val SubtleText = Color(0xFF9A9AA0)

@Composable
fun SpotifyBaseSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val engine = remember(context) {
        EntryPointAccessors
            .fromApplication(context.applicationContext, SpotifyRemoteEntryPoint::class.java)
            .spotifyRemoteEngine()
    }
    val syncEngine = remember(context) { ServiceSyncEngine.from(context) }

    val authLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        engine.handleAuthorizationResult(result.resultCode, result.data, hostActivity = activity)
    }

    val enabled by engine.enabled.collectAsState()
    val connectionState by engine.connectionState.collectAsState()
    val snapshot by engine.snapshot.collectAsState()
    val hasAutoRefresh by engine.hasRefreshToken.collectAsState()
    val pkceDiagnostic by engine.pkceDiagnostic.collectAsState()
    val queueDiagnostic by engine.queueDiagnostic.collectAsState()
    val savedClientId by engine.clientId.collectAsState()
    val savedRedirectUri by engine.redirectUri.collectAsState()
    val integrationVersion by ServiceIntegrationBackend.stateVersion.collectAsState()
    val syncMap by (syncEngine?.status ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap()) }).collectAsState()
    val spotifySyncStatus = syncMap[ServiceIds.SPOTIFY]

    val spotifyInstalled = remember(context) { engine.isSpotifyInstalled() }
    val appSha1 = remember(context) { SpotifyRemoteEngine.appSigningSha1(context) ?: "No disponible" }
    val packageName = remember(context) { context.packageName }
    val accountSignedIn = remember(integrationVersion) {
        ServiceIntegrationBackend.isSignedIn(ServiceIds.SPOTIFY)
    }

    var clientIdInput by remember(savedClientId) { mutableStateOf(savedClientId) }
    var redirectUriInput by remember(savedRedirectUri) { mutableStateOf(savedRedirectUri) }

    fun authorizeAndConnect(forceDialog: Boolean = false) {
        engine.setClientId(clientIdInput)
        engine.setRedirectUri(redirectUriInput)
        val act = activity
        if (act == null) {
            engine.connect(showAuthView = true)
            return
        }
        engine.launchPkceAuthorization(act, forceDialog = forceDialog)
    }

    fun copyText(label: String, value: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, value))
        TopToaster.show(text = "$label copiado")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(14.dp))

        // Top bar
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(CardBg)
                    .clickable { navController.navigateUp() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.arrow_back),
                    contentDescription = "Back",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Image(
                painter = painterResource(R.drawable.provider_spotify),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = "Spotify Premium (Base)",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 22.sp,
                color = Color.White,
            )
        }

        Spacer(Modifier.height(20.dp))

        // Connection status & master toggle card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(CardBg)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Usar Spotify como motor de audio",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                        color = Color.White,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Reproduce el audio real desde la app oficial de Spotify con Mochy como interfaz.",
                        fontFamily = InterFontFamily,
                        fontSize = 13.sp,
                        color = SubtleText,
                    )
                }
                Spacer(Modifier.width(12.dp))
                AppSwitch(
                    checked = enabled,
                    onCheckedChange = { turnOn ->
                        if (turnOn) {
                            engine.setClientId(clientIdInput)
                            engine.setRedirectUri(redirectUriInput)
                            if (connectionState is SpotifyConnectionState.Connected) {
                                engine.setEnabled(true, hostActivity = activity)
                            } else {
                                engine.setEnabled(true, hostActivity = null)
                                authorizeAndConnect(forceDialog = false)
                            }
                        } else {
                            engine.setEnabled(false)
                        }
                    },
                )
            }

            // Status pill
            val (statusLabel, statusColor) = when (val st = connectionState) {
                is SpotifyConnectionState.Connected -> "Conectado a Spotify App Remote" to SpotifyGreen
                is SpotifyConnectionState.Connecting -> "Conectando con Spotify…" to Color(0xFFFFB340)
                is SpotifyConnectionState.Error -> "Error: ${st.message}" to Color(0xFFFF5C5C)
                is SpotifyConnectionState.Disconnected -> {
                    if (!spotifyInstalled) "App oficial de Spotify no instalada" to Color(0xFFFF5C5C)
                    else "Desconectado" to SubtleText
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = statusLabel,
                    fontFamily = InterFontFamily,
                    fontSize = 13.sp,
                    color = statusColor,
                )
            }

            Text(
                text = if (hasAutoRefresh) {
                    "Sesión OAuth PKCE activa (renovación automática permanente)"
                } else {
                    "Toca «Autorizar PKCE» una vez para activar la cola real y renovación automática"
                },
                fontFamily = InterFontFamily,
                fontSize = 12.sp,
                color = if (hasAutoRefresh) SpotifyGreen.copy(alpha = 0.85f) else Color(0xFFFFB340),
            )

            pkceDiagnostic?.let { diag ->
                Text(
                    text = "PKCE: $diag",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = SubtleText,
                )
            }

            queueDiagnostic?.let { qDiag ->
                Text(
                    text = "Cola Spotify: $qDiag",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = SubtleText,
                )
            }

            snapshot?.song?.let { current ->
                Text(
                    text = "Sonando ahora: ${current.title} — ${current.artists.joinToString { it.name }}",
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.8f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        authorizeAndConnect(forceDialog = !hasAutoRefresh || connectionState is SpotifyConnectionState.Error)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SpotifyGreen,
                        contentColor = Color.Black,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = when {
                            !hasAutoRefresh -> "Autorizar PKCE"
                            connectionState is SpotifyConnectionState.Connected -> "Reconectar"
                            else -> "Autorizar y conectar"
                        },
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (connectionState is SpotifyConnectionState.Connected || connectionState is SpotifyConnectionState.Connecting) {
                    OutlinedButton(
                        onClick = { engine.disconnect() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "Desconectar",
                            fontFamily = InterFontFamily,
                            color = Color.White,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Library & Sync card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(CardBg)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Cuenta y sincronización de biblioteca",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                color = Color.White,
            )
            Text(
                text = if (accountSignedIn) {
                    "Sesión de Spotify vinculada. Puedes sincronizar tus playlists, Me gusta y álbumes."
                } else {
                    "Inicia sesión en el módulo integrado de Spotify para importar y sincronizar tus playlists y Me gusta."
                },
                fontFamily = InterFontFamily,
                fontSize = 13.sp,
                color = SubtleText,
            )
            spotifySyncStatus?.let { st ->
                val text = when {
                    st.running -> st.label.ifBlank { "Sincronizando…" }
                    !st.message.isNullOrBlank() -> st.message
                    else -> null
                }
                if (text != null) {
                    Text(
                        text = text,
                        fontFamily = InterFontFamily,
                        fontSize = 12.sp,
                        color = SpotifyGreen,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = { navController.navigate(integrationManageRoute(ServiceIds.SPOTIFY)) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = if (accountSignedIn) "Gestionar cuenta" else "Iniciar sesión",
                        fontFamily = InterFontFamily,
                        color = Color.White,
                    )
                }
                Button(
                    onClick = {
                        if (!accountSignedIn) {
                            navController.navigate(integrationManageRoute(ServiceIds.SPOTIFY))
                        } else {
                            syncEngine?.syncNow(ServiceIds.SPOTIFY)
                        }
                    },
                    enabled = spotifySyncStatus?.running != true,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = Color.Black,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = if (spotifySyncStatus?.running == true) "Sincronizando…" else "Sincronizar ahora",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Spotify Developers configuration card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(CardBg)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Credenciales de Spotify Developers",
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                color = Color.White,
            )
            Text(
                text = "Pega tu Client ID del Dashboard de Spotify Developers y registra el Package Name, SHA-1 y Redirect URI de abajo.",
                fontFamily = InterFontFamily,
                fontSize = 12.sp,
                color = SubtleText,
            )

            val fieldColors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedBorderColor = SpotifyGreen,
                unfocusedBorderColor = Color.White.copy(alpha = 0.25f),
                focusedLabelColor = SpotifyGreen,
                unfocusedLabelColor = SubtleText,
            )

            OutlinedTextField(
                value = clientIdInput,
                onValueChange = { clientIdInput = it },
                label = { Text("Spotify Client ID") },
                singleLine = true,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = redirectUriInput,
                onValueChange = { redirectUriInput = it },
                label = { Text("Redirect URI") },
                singleLine = true,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    engine.setClientId(clientIdInput)
                    engine.setRedirectUri(redirectUriInput)
                    TopToaster.show(text = "Credenciales de Spotify guardadas")
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White.copy(alpha = 0.14f),
                    contentColor = Color.White,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Guardar credenciales", fontFamily = InterFontFamily, fontWeight = FontWeight.Medium)
            }

            CopyInfoRow(label = "Package Name", value = packageName) { copyText("Package Name", packageName) }
            CopyInfoRow(label = "Redirect URI", value = redirectUriInput.ifBlank { SpotifyRemoteEngine.DEFAULT_REDIRECT_URI }) {
                copyText("Redirect URI", redirectUriInput.ifBlank { SpotifyRemoteEngine.DEFAULT_REDIRECT_URI })
            }
            CopyInfoRow(label = "SHA-1 de esta APK", value = appSha1) { copyText("SHA-1", appSha1) }
        }

        Spacer(Modifier.height(140.dp))
    }
}

@Composable
private fun CopyInfoRow(label: String, value: String, onCopy: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(onClick = onCopy)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = "$label (toca para copiar)",
            fontFamily = InterFontFamily,
            fontSize = 11.sp,
            color = SubtleText,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = Color.White,
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
