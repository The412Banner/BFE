package com.the412banner.bfe.ui.screens.nearby

import com.the412banner.bfe.i18n.L
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.the412banner.bfe.cloud.CloudSection
import com.the412banner.bfe.cloud.RcloneManager
import com.the412banner.bfe.core.StorageRoots
import com.the412banner.bfe.nearby.NearbyDevice
import com.the412banner.bfe.nearby.NearbyManager
import com.the412banner.bfe.server.SharedFolder
import com.the412banner.bfe.storage.RemoteBackend
import com.the412banner.bfe.ui.components.bfeCardBorder
import com.the412banner.bfe.ui.components.bfeCardColors
import com.the412banner.bfe.ui.components.bfeTopBarColors
import com.the412banner.bfe.ui.screens.OutlinedAlertDialog
import com.the412banner.bfe.ui.screens.cloud.InstallGate
import com.the412banner.bfe.ui.screens.home.FmLocationRequest
import com.the412banner.bfe.util.AppSnackbar
import com.the412banner.bfe.util.DirPicker
import java.io.File

/** "Nearby devices": the switch, the devices around on this Wi-Fi, and what each paired one may do here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyScreen(onBack: () -> Unit, onOpenInFiles: (FmLocationRequest) -> Unit) {
    val context = LocalContext.current
    val st by NearbyManager.state.collectAsState()
    var settingsFor by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf(false) }
    // A device tapped before rclone was downloaded: opens by itself once the engine is in.
    var waiting by remember { mutableStateOf<NearbyDevice?>(null) }
    remember { RcloneManager.refresh(context) }
    val engine by RcloneManager.state.collectAsState()

    fun open(d: NearbyDevice) = onOpenInFiles(FmLocationRequest.altStack(RemoteBackend.stackFor(d.remote, "", ""), d.name))

    waiting?.let { d ->
        LaunchedEffect(engine) { if (engine is RcloneManager.State.Installed) { waiting = null; open(d) } }
        InstallGate(CloudSection.REMOTE, engine, onBack = { waiting = null })
        return
    }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { NearbyManager.scan() }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(L("Nearby devices")) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, L("Back")) } },
            colors = bfeTopBarColors(TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)),
        )
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NearbyCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { NearbyManager.setEnabled(!st.enabled) },
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(L("Nearby devices"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            L("See and copy files between devices running BFE on the same Wi-Fi. This device can be found only while BFE is open or copying."),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = st.enabled, onCheckedChange = { NearbyManager.setEnabled(it) })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(L("Shown to others as %1\$s", st.name), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    IconButton(onClick = { renaming = true }) { Icon(Icons.Filled.Edit, L("Change the name")) }
                }
                st.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                if (st.enabled && !st.onNetwork) Text(L("Not on Wi-Fi"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }

            if (st.sending.isNotEmpty()) NearbyCard {
                Text(L("Copying with %1\$s", st.sending.joinToString()), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            val paired = st.devices.filter { it.paired }
            val others = st.devices.filter { !it.paired }
            if (paired.isNotEmpty()) NearbyCard {
                Text(L("Paired"), style = sectionStyle())
                paired.forEachIndexed { i, d ->
                    if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DeviceRow(
                        d, if (!d.online) L("Not around") else if (d.fullAccess) L("Tap to open · has full access here") else L("Tap to open"),
                        enabled = d.online,
                        onClick = { if (engine is RcloneManager.State.Installed) open(d) else waiting = d },
                    ) { IconButton(onClick = { settingsFor = d.id }) { Icon(Icons.Filled.Settings, L("Settings for %1\$s", d.name)) } }
                }
            }
            if (st.enabled) NearbyCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(L("On this Wi-Fi"), style = sectionStyle(), modifier = Modifier.weight(1f))
                    if (st.scanning) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(L("Looking…"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 14.dp))
                    } else TextButton(onClick = { NearbyManager.scan() }) { Text(L("Scan Wi-Fi")) }
                }
                if (others.isEmpty() && !st.scanning) Text(
                    if (paired.any { it.online }) L("No other devices found") else L("No devices found. Open BFE on the other device and turn on Nearby devices there."),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                others.forEach { d ->
                    val ask = { NearbyManager.pair(d) { m -> if (m != null) AppSnackbar.show(context, m) } }
                    DeviceRow(d, L("Not paired"), enabled = true, onClick = ask) { TextButton(onClick = ask) { Text(L("Pair")) } }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    settingsFor?.let { id ->
        val d = st.devices.firstOrNull { it.id == id && it.paired }
        if (d == null) settingsFor = null else DeviceSettings(d, onDismiss = { settingsFor = null })
    }
    if (renaming) {
        var name by remember { mutableStateOf(st.name) }
        OutlinedAlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text(L("This device's name")) },
            text = { OutlinedTextField(name, { name = it.take(40) }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { NearbyManager.setName(name); renaming = false }) { Text(L("Save")) } },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text(L("Cancel")) } },
        )
    }
}

@Composable
private fun DeviceRow(d: NearbyDevice, status: String, enabled: Boolean, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 10.dp),
    ) {
        Icon(Icons.Filled.Devices, null, tint = if (d.online) MaterialTheme.colorScheme.primary else quiet)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(d.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (enabled) MaterialTheme.colorScheme.onSurface else quiet)
            Text(status, style = MaterialTheme.typography.bodySmall, color = if (d.fullAccess) MaterialTheme.colorScheme.error else quiet)
        }
        trailing()
    }
}

/** What one paired device may see and do on this device. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceSettings(d: NearbyDevice, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var warn by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val path = DirPicker.resolvePath(r.data) ?: run {
            AppSnackbar.show(context, L("That folder can't be shared (pick one on internal storage or an SD card)."), long = true)
            return@rememberLauncherForActivityResult
        }
        if (d.folders.any { it.path == path }) return@rememberLauncherForActivityResult
        val label = StorageRoots.list(context).firstOrNull { it.dir.absolutePath == path }?.label ?: File(path).name.ifEmpty { path }
        NearbyManager.setAccess(d.id, wholeStorage = false, folders = d.folders + SharedFolder(path, readOnly = true, label = label))
    }

    OutlinedAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(d.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(L("What it can see here"), style = sectionStyle())
                Spacer(Modifier.height(8.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(d.wholeStorage, { NearbyManager.setAccess(d.id, true, d.folders) }, SegmentedButtonDefaults.itemShape(0, 2)) { Text(L("Everything")) }
                    SegmentedButton(!d.wholeStorage, { NearbyManager.setAccess(d.id, false, d.folders) }, SegmentedButtonDefaults.itemShape(1, 2)) { Text(L("Folders")) }
                }
                if (!d.wholeStorage) {
                    if (d.folders.isEmpty()) Text(L("Nothing chosen yet"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 10.dp))
                    d.folders.forEach { f ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(f.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(f.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { NearbyManager.setAccess(d.id, false, d.folders - f) }) { Icon(Icons.Filled.Close, L("Stop sharing %1\$s", f.label)) }
                        }
                    }
                    OutlinedButton(onClick = { picker.launch(DirPicker.buildDirIntent()) }, modifier = Modifier.padding(top = 8.dp)) {
                        Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(L("Add folder…"))
                    }
                }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val toggle = { if (d.fullAccess) NearbyManager.setFullAccess(d.id, false) else warn = true }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(onClick = toggle).padding(vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(L("Full access"), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (d.fullAccess) L("It can add, change and delete files here") else L("Off: it can only view and copy"),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (d.fullAccess) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = d.fullAccess, onCheckedChange = { toggle() })
                }
                TextButton(onClick = { forget = true }) { Text(L("Forget this device"), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L("Done")) } },
    )

    if (warn) {
        var understood by remember { mutableStateOf(false) }
        OutlinedAlertDialog(
            onDismissRequest = { warn = false },
            icon = { Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(L("Give %1\$s full access?", d.name)) },
            text = {
                Column {
                    Text(
                        L("Anyone using %1\$s will be able to add, replace, rename and delete files", d.name) + " " +
                            (if (d.wholeStorage) L("anywhere in this device's storage") else L("in the folders you share with it")) +
                            ". " + L("Deleted files can't be brought back."),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { understood = !understood }.padding(top = 10.dp)) {
                        Checkbox(checked = understood, onCheckedChange = { understood = it })
                        Text(L("I understand and trust this device"), modifier = Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = understood, onClick = { NearbyManager.setFullAccess(d.id, true); warn = false }) { Text(L("Turn on")) }
            },
            dismissButton = { TextButton(onClick = { warn = false }) { Text(L("Cancel")) } },
        )
    }
    if (forget) OutlinedAlertDialog(
        onDismissRequest = { forget = false },
        title = { Text(L("Forget %1\$s?", d.name)) },
        text = { Text(L("It can't open this device's files any more. To use it again, pair again.")) },
        confirmButton = { TextButton(onClick = { NearbyManager.forget(d.id); onDismiss() }) { Text(L("Forget"), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { forget = false }) { Text(L("Cancel")) } },
    )
}

/** The pairing questions, shown over whatever screen BFE is on. */
@Composable
fun NearbyPairHost() {
    val st by NearbyManager.state.collectAsState()
    st.incoming?.let { i ->
        OutlinedAlertDialog(
            onDismissRequest = { },
            title = { Text(if (i.answered) L("Waiting for %1\$s…", i.name) else L("Allow %1\$s?", i.name)) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        if (i.answered) L("Confirm the code on %1\$s to finish.", i.name)
                        else L("Allow it only if %1\$s shows this same code. It will be able to view and copy files here.", i.name),
                    )
                    Code(i.code)
                }
            },
            confirmButton = { if (!i.answered) Button(onClick = { NearbyManager.answerIncoming(true) }) { Text(L("Allow")) } },
            dismissButton = { if (!i.answered) TextButton(onClick = { NearbyManager.answerIncoming(false) }) { Text(L("Don't allow")) } },
        )
    }
    st.outgoing?.let { o ->
        OutlinedAlertDialog(
            onDismissRequest = { },
            title = { Text(if (o.code == null) L("Asking %1\$s…", o.name) else if (o.confirmed) L("Waiting for %1\$s…", o.name) else L("Same code on %1\$s?", o.name)) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    val code = o.code
                    if (code == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                    else {
                        Text(if (o.confirmed) L("Tap Allow on %1\$s.", o.name) else L("Once paired, %1\$s can also view and copy files here.", o.name))
                        Code(code)
                    }
                }
            },
            confirmButton = { if (o.code != null && !o.confirmed) Button(onClick = { NearbyManager.confirmOutgoing() }) { Text(L("Same code")) } },
            dismissButton = { TextButton(onClick = { NearbyManager.cancelPairing() }) { Text(L("Cancel")) } },
        )
    }
}

@Composable
private fun Code(code: String) = Text(
    code,
    style = MaterialTheme.typography.displaySmall,
    fontFamily = FontFamily.Monospace,
    color = MaterialTheme.colorScheme.primary,
    textAlign = TextAlign.Center,
    modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
)

@Composable
private fun sectionStyle() = MaterialTheme.typography.labelLarge.copy(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)

@Composable
private fun NearbyCard(content: @Composable ColumnScope.() -> Unit) = Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(12.dp),
    colors = bfeCardColors(CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)),
    border = bfeCardBorder(BorderStroke(1.dp, MaterialTheme.colorScheme.outline)),
) { Column(Modifier.fillMaxWidth().padding(14.dp), content = content) }
