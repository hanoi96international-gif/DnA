package de.ayutv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import de.ayutv.data.net.DeviceVpn
import de.ayutv.data.net.VpnGuard
import de.ayutv.ui.LocalContainer
import de.ayutv.ui.theme.AyuColors
import kotlinx.coroutines.launch

/** Das VPN des Geräts ist ausgefallen, DnA-TV sendet nichts: sagen, warum, und die VPN-App mit einem Druck öffnen (Startseite). */
@Composable
fun VpnBanner(modifier: Modifier = Modifier) {
    val blocking by DeviceVpn.blocking.collectAsStateWithLifecycle()
    if (!blocking) return
    val container = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberTaskScope()
    val apps = remember { DeviceVpn.apps(context) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Dein VPN ist aus. Bis es wieder läuft, sendet DnA-TV nichts.", fontSize = 15.sp, color = AyuColors.TextSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((name, open) in apps.take(3)) BannerButton("$name öffnen") { runCatching { context.startActivity(open) } }
            BannerButton("Ohne VPN weiter") { scope.launch { container.settings.update { it.copy(vpnGuard = VpnGuard.OFF) } } }
        }
    }
}

@Composable
private fun BannerButton(text: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(containerColor = AyuColors.AccentSoft, focusedContainerColor = AyuColors.Accent),
    ) {
        Text(text, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), fontSize = 15.sp)
    }
}
