package ancic.karim.onlyheat.feature.ac

import ancic.karim.onlyheat.ac.*

import ancic.karim.onlyheat.data.Room
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.res.*
import ancic.karim.onlyheat.ui.AcIcon
import ancic.karim.onlyheat.ui.ArrowBack
import ancic.karim.onlyheat.ui.Badge
import ancic.karim.onlyheat.ui.CloseIcon
import ancic.karim.onlyheat.ui.ExpandLessIcon
import ancic.karim.onlyheat.ui.LocalCardShape
import ancic.karim.onlyheat.ui.SignalIcons
import ancic.karim.onlyheat.ui.VisibilityIcon
import ancic.karim.onlyheat.ui.VisibilityOffIcon
import ancic.karim.onlyheat.ui.onCardTonal
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun AcDiscoveryCard(
    discovering: Boolean, enabled: Boolean, modifier: Modifier, onClose: (() -> Unit)?, onDiscover: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        onClick = onDiscover,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        shape = LocalCardShape.current,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerHigh),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Badge(AcIcon, MaterialShapes.Cookie9Sided, accent = 1)
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(if (discovering) Res.string.ac_discovering else Res.string.ac_discover),
                    style = MaterialTheme.typography.titleMediumEmphasized,
                )
                Text(
                    stringResource(Res.string.ac_discovery_wifi),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
            if (discovering) LoadingIndicator(Modifier.size(24.dp))
            else if (onClose != null) IconButton(onClose, shapes = IconButtonDefaults.shapes()) {
                Icon(CloseIcon, stringResource(Res.string.close), tint = scheme.onSurfaceVariant)
            }
            else Icon(ArrowBack, contentDescription = null, Modifier.size(24.dp).rotate(180f), tint = scheme.onSurfaceVariant)
        }
    }
}

/** Card on the Rooms tab when an unassigned AC answers on the Wi-Fi: one tap on a room pairs it.
 *  [minimized]: one row as tall as the All rooms / Away cards, with a button to open it again. */
@Composable
internal fun AcFoundCard(
    rooms: List<Room>, busy: Boolean, minimized: Boolean, modifier: Modifier,
    onRoom: (Room) -> Unit, onMinimize: (Boolean) -> Unit,
    /** Non-null while the AC is on its own Wi-Fi: asks for the home Wi-Fi (from [networks]) instead of a room. */
    onJoinWifi: ((ssid: String, password: String) -> Unit)? = null, networks: List<NearbyWifi> = emptyList(),
) {
    val scheme = MaterialTheme.colorScheme
    var askWifi by remember { mutableStateOf(false) }
    if (askWifi && onJoinWifi != null) WifiDialog(networks, { askWifi = false }) { ssid, password -> askWifi = false; onJoinWifi(ssid, password) }
    Card(
        modifier.fillMaxWidth().animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        shape = LocalCardShape.current,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerHigh),
    ) {
        // On its own Wi-Fi: one row like the minimized card; the home Wi-Fi is asked in a dialog.
        val wifi = onJoinWifi != null
        val oneRow = minimized || wifi
        Column(if (oneRow) Modifier.padding(horizontal = 16.dp, vertical = 10.dp) else Modifier.padding(start = 16.dp, top = 12.dp, end = 4.dp, bottom = 8.dp)) {
            Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) { // QuickCard's stepper height
                Badge(AcIcon, MaterialShapes.Cookie9Sided)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(if (oneRow) Res.string.ac_title else Res.string.ac_found_title),
                        style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (wifi) Text(stringResource(Res.string.ac_wifi_question), style = MaterialTheme.typography.bodyMedium)
                    else if (!minimized) Text(stringResource(Res.string.ac_found_question), style = MaterialTheme.typography.bodyMedium)
                }
                if (wifi) {
                    if (busy) LoadingIndicator(Modifier.size(40.dp))
                    else FilledTonalButton({ askWifi = true }, shapes = ButtonDefaults.shapes(), colors = onCardTonal()) {
                        Text(stringResource(Res.string.ac_wifi_connect))
                    }
                }
                else if (minimized) FilledTonalButton({ onMinimize(false) }, shapes = ButtonDefaults.shapes(), colors = onCardTonal()) {
                    Text(stringResource(Res.string.ac_choose_room))
                }
                else IconButton({ onMinimize(true) }, enabled = !busy, shapes = IconButtonDefaults.shapes()) {
                    Icon(ExpandLessIcon, stringResource(Res.string.ac_minimize))
                }
            }
            if (!oneRow) {
                Spacer(Modifier.height(4.dp))
                if (busy) LoadingIndicator(Modifier.padding(start = 4.dp).size(40.dp))
                else FlowRow(
                    Modifier.padding(end = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), // rows are spaced by each button's 48dp touch target
                ) {
                    val small = ButtonDefaults.ExtraSmallContainerHeight
                    rooms.forEach { r ->
                        FilledTonalButton( // like Set all / Go away
                            onClick = { onRoom(r) }, modifier = Modifier.heightIn(small), shapes = ButtonDefaults.shapesFor(small),
                            colors = onCardTonal(),
                            contentPadding = ButtonDefaults.contentPaddingFor(small),
                        ) { Text(r.name, style = ButtonDefaults.textStyleFor(small)) }
                    }
                }
            }
        }
    }
}

/** The home Wi-Fi for an AC on its own Wi-Fi: picked from the nearby 2.4 GHz networks (or typed, for a hidden one).
 *  It starts as the phone's current Wi-Fi if that's one of them, or wherever the platform can't scan. */
@Composable
private fun WifiDialog(cachedNetworks: List<NearbyWifi>, onDismiss: () -> Unit, onJoin: (ssid: String, password: String) -> Unit) {
    var refreshedNetworks by remember { mutableStateOf<List<NearbyWifi>?>(null) }
    val networks = refreshedNetworks ?: cachedNetworks
    var ssid by rememberSaveable {
        val current = currentWifi()?.takeIf { [s, b] -> hotspotOf(s, b) == null }?.first
        mutableStateOf(current?.takeIf { networks.isEmpty() || networks.any { n -> n.ssid == it } }.orEmpty())
    }
    var picking by remember { mutableStateOf(false) }
    var manualEntry by rememberSaveable { mutableStateOf(false) }
    val typing = manualEntry || networks.isEmpty()
    LaunchedEffect(Unit) {
        refreshedNetworks = attempt { refreshNearbyWifi()?.homeWifiNetworks() }.getOrNull()
    }
    val password = remember { TextFieldState() }
    var showPassword by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(AcIcon, contentDescription = null) },
        title = { Text(stringResource(Res.string.ac_wifi_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ExposedDropdownMenuBox(picking, { picking = it && !typing }) {
                    // A picker while there are networks to pick (no keyboard); a text field after Other network.
                    OutlinedTextField(
                        ssid, { ssid = it; manualEntry = true },
                        Modifier.menuAnchor(
                            if (typing) ExposedDropdownMenuAnchorType.PrimaryEditable else ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                        ).fillMaxWidth(),
                        readOnly = !typing, singleLine = true,
                        label = { Text(stringResource(Res.string.ac_wifi_name)) },
                        supportingText = { Text(stringResource(Res.string.ac_wifi_band)) },
                        trailingIcon = if (typing) null else {
                            { ExposedDropdownMenuDefaults.TrailingIcon(picking) }
                        },
                    )
                    ExposedDropdownMenu(picking && !typing, { picking = false }) {
                        networks.forEach { n ->
                            // Bars like Android's Wi-Fi list: -55 dBm and up is full.
                            val bars = when { n.dbm >= -55 -> 4; n.dbm >= -66 -> 3; n.dbm >= -77 -> 2; else -> 1 }
                            DropdownMenuItem(
                                { Text(n.ssid) }, { ssid = n.ssid; picking = false },
                                trailingIcon = { Icon(SignalIcons[bars - 1], stringResource(Res.string.ac_wifi_signal, bars)) },
                            )
                        }
                        DropdownMenuItem({ Text(stringResource(Res.string.ac_wifi_other)) }, { ssid = ""; manualEntry = true; picking = false })
                    }
                }
                OutlinedSecureTextField( // like the PIN field
                    password, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(Res.string.ac_wifi_password)) },
                    textObfuscationMode = if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    trailingIcon = {
                        IconButton({ showPassword = !showPassword }, shapes = IconButtonDefaults.shapes()) {
                            Icon(
                                if (showPassword) VisibilityOffIcon else VisibilityIcon,
                                stringResource(if (showPassword) Res.string.ac_wifi_hide_password else Res.string.ac_wifi_show_password),
                            )
                        }
                    },
                )
            }
        },
        confirmButton = {
            // A listed name goes out as listed (SSIDs may end in spaces); a typed one loses stray spaces.
            TextButton({ onJoin(if (manualEntry) ssid.trim() else ssid, password.text.toString()) }, enabled = ssid.isNotBlank(), shapes = ButtonDefaults.shapes()) {
                Text(stringResource(Res.string.ac_wifi_connect))
            }
        },
        dismissButton = {
            TextButton(onDismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.cancel)) }
        },
    )
}
