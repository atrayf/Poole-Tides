package uk.org.lilliput.pooletides

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The privacy policy. The same text is published for the Play Store listing at
 * [PRIVACY_URL] from docs/privacy.html; PrivacyPolicyTest checks the two still match,
 * so change both together.
 */
const val PRIVACY_URL = "https://atrayf.github.io/Poole-Tides/privacy.html"
const val PRIVACY_UPDATED = "9 December 2026"

val PRIVACY_INTRO = "Actual Tides UK shows tide heights, weather and tidal streams for Poole Harbour and tide gauges around the UK. " +
    "This policy explains what the app does with information about you. In short: the app does not " +
    "collect, store or share any personal data, and it has no accounts, adverts, analytics or tracking."

val PRIVACY_SECTIONS: List<Pair<String, List<String>>> = listOf(
    "Personal data" to listOf(
        "Actual Tides UK does not ask for your name, email address, location, contacts or any other personal " +
            "information. It has no sign-in and no user accounts.",
        "The app contains no advertising, analytics, crash reporting or tracking code, and the developer " +
            "receives no data from the app at all.",
    ),
    "What is kept on your phone" to listOf(
        "Your settings, including any ADMIRALTY (UKHO) or WorldTides API key you choose to enter, are " +
            "stored only in the app's private storage on your phone. Keys are sent only to the service they " +
            "belong to, as described below.",
        "Downloaded tide, gauge and weather data is saved on the phone so the app can start quickly and " +
            "work offline. UKHO data is kept for no more than 24 hours. Map tiles for the tidal flow chart " +
            "are kept for about a week.",
        "Everything the app stores is deleted when you clear the app's data or uninstall it. If Android " +
            "backup is turned on for your phone, Android may include the app's settings in your own Google " +
            "backup; the developer has no access to that backup.",
    ),
    "Internet requests" to listOf(
        "To show current data, the app (and its home-screen widget) connects directly to the services " +
            "below. Each request goes straight from your phone to that service. Like any internet request, " +
            "it reveals your phone's IP address and basic technical details (such as the app version) to " +
            "that service, which handles them under its own privacy policy. None of these requests " +
            "includes your location: every request asks for data for fixed places: Poole, the tide gauge you pick in the app's gauge list, or a weather location you choose yourself on the map in Settings (its coordinates go to Open-Meteo and MET Norway; the app never reads your phone's location).",
        "Environment Agency flood-monitoring API: readings from the Poole Quay tide gauge, or the gauge you pick. No key is sent.",
        "Open-Meteo: pressure and wind for Bournemouth Airport, the gauge you pick, or your chosen weather location. No key is sent.",
        "MET Norway (api.met.no): the wind forecast for the gauge you pick, or your chosen weather location. No key is sent; requests name the app, as MET Norway asks.",
        "ADMIRALTY UK Tidal API (UK Hydrographic Office): high and low waters for Poole, only if you " +
            "enter your own UKHO key, which is sent with each request.",
        "WorldTides: tide predictions for Poole, only if you enter your own WorldTides key, which is sent " +
            "with each request.",
        "OpenStreetMap and OpenSeaMap tile servers: map and seamark images for the area shown on the " +
            "tidal flow chart. The request reveals which part of the map you are looking at.",
        "The tidal stream data (from the Copernicus Marine Service) and the tide model are built into " +
            "the app, so they need no internet requests.",
        "Links in the app, such as data credits or the contact email address, open in your browser or " +
            "email app, outside Actual Tides UK.",
    ),
    "Permissions" to listOf(
        "The app asks only for internet access and to check whether a network connection is available. " +
            "It does not use location, camera, microphone, contacts, files or any other permission.",
    ),
    "Children" to listOf(
        "The app collects no personal data from anyone, including children.",
    ),
    "Changes to this policy" to listOf(
        "If the app changes in a way that affects your privacy, this policy will be updated and the date " +
            "below changed. The current version is always in the app under About › Privacy policy and at " +
            "$PRIVACY_URL",
    ),
    "Contact" to listOf(
        "Questions about this policy: $CONTACT_EMAIL",
    ),
)

/** Privacy policy page, opened from About. */
@Composable
fun PrivacyDialog(onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    AlertDialog(onDismissRequest = onClose,
        title = { Text("Privacy policy") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(PRIVACY_INTRO, fontSize = 14.sp)
                PRIVACY_SECTIONS.forEach { (head, paras) ->
                    Spacer(Modifier.height(12.dp))
                    Text(head, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    paras.forEach { Text(it, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
                }
                Spacer(Modifier.height(12.dp))
                Text("Last updated $PRIVACY_UPDATED", fontSize = 12.sp, color = muted)
                Text("Open the web version ›", fontSize = 14.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { openUrl(ctx, PRIVACY_URL) }.padding(vertical = 6.dp))
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Back") } })
}
