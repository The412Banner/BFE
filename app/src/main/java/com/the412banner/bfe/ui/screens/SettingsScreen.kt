package com.the412banner.bfe.ui.screens

import com.the412banner.bfe.util.AppSnackbar
import kotlinx.coroutines.launch
import com.the412banner.bfe.storage.RootAccess
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material.icons.filled.AdminPanelSettings
import com.the412banner.bfe.i18n.L
import com.the412banner.bfe.i18n.Lang
import com.the412banner.bfe.ui.components.bfeTopBarColors
import androidx.activity.compose.BackHandler
import androidx.compose.material3.RadioButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.filled.Translate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Gavel
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.the412banner.bfe.BuildConfig
import com.the412banner.bfe.ui.components.BRAND_NAME
import com.the412banner.bfe.ui.components.PalettePicker
import com.the412banner.bfe.ui.screens.home.HomePrefs
import com.the412banner.bfe.ui.screens.server.ServerScreen
import com.the412banner.bfe.ui.theme.LocalGlass
import com.the412banner.bfe.ui.theme.Glass
import com.the412banner.bfe.ui.theme.GlassLevel
import com.the412banner.bfe.ui.theme.glass
import com.the412banner.bfe.ui.theme.isAurora
import com.the412banner.bfe.ui.components.SectionLabel
import com.the412banner.bfe.ui.theme.LookTransition
import com.the412banner.bfe.ui.theme.ThemeSettings
import com.the412banner.bfe.ui.theme.UiStyle
import com.the412banner.bfe.update.UpdateManager
import com.the412banner.bfe.update.UpdateManager.CheckState
import com.the412banner.bfe.util.ScreenRotation
import com.the412banner.bfe.util.DefaultApps
import com.the412banner.bfe.util.ErrorLog
import com.the412banner.bfe.cloud.RemoteThumbs
import com.the412banner.bfe.media.MediaPrefs
import com.the412banner.bfe.security.SecretVault
import com.the412banner.bfe.security.VaultProtection
import com.the412banner.bfe.unpack.UnpackManager
import com.the412banner.bfe.unpack.UnpackSchedule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** One viewable license/notice bundled under assets (sourced from the repo's licenses/ folder). */
private data class LicenseDoc(val title: String, val subtitle: String, val asset: String)

private val LICENSE_DOCS = listOf(
    LicenseDoc(BRAND_NAME, L("GNU General Public License v3.0"), "LICENSE_BFE_GPL-3.0.txt"),
    LicenseDoc("7-Zip", "GNU LGPL v2.1+ with unRAR restriction", "NOTICE_7ZIP.txt"),
    LicenseDoc(L("7-Zip license"), L("Full license text"), "License_7zip.txt"),
    LicenseDoc("innoextract", "zlib License, with Boost / liblzma / libiconv", "NOTICE_INNOEXTRACT.txt"),
    LicenseDoc("unarc (FreeArc)", L("License and source notice"), "NOTICE_UNARC.txt"),
    LicenseDoc("unarc rebuilt + bfeext", L("GNU GPL; FreeArc 0.67 with BFE's patches, for layered archives"), "NOTICE_UNARCX.txt"),
    LicenseDoc(L("precomp 0.4.4 - 0.4.8"), "Apache License 2.0, with packJPG / packMP3 (LGPL v3) and others", "NOTICE_PRECOMP.txt"),
    LicenseDoc(L("FFmpeg + x264"), L("GNU GPL v2 or later"), "NOTICE_FFMPEG.txt"),
    LicenseDoc("lunzip (lzip)", L("GNU GPL v2 or later"), "NOTICE_LUNZIP.txt"),
    LicenseDoc("lzop + LZO", L("GNU GPL v2 or later"), "NOTICE_LZOP.txt"),
    LicenseDoc("lz4", L("GNU GPL v2 or later; library BSD 2-Clause"), "NOTICE_LZ4.txt"),
    LicenseDoc("unecm (ecm-tools)", L("GNU GPL v3 or later"), "NOTICE_UNECM.txt"),
    LicenseDoc("unalz", "zlib License, with bzip2 / libiconv (LGPL v2.1+)", "NOTICE_UNALZ.txt"),
    LicenseDoc("unace 1.2b", L("GNU GPL v2 or later"), "NOTICE_UNACE.txt"),
    LicenseDoc("lzx (amiga-lzx)", L("WTFPL, with MIT / Apache-2.0 crates"), "NOTICE_LZX.txt"),
    LicenseDoc(L("EGG / AZO"), L("EggDotNet (MIT), xunazo (zlib)"), "NOTICE_EGG.txt"),
    LicenseDoc(L("OTA payload"), L("AOSP update_engine format (Apache 2.0)"), "NOTICE_OTA_PAYLOAD.txt"),
    LicenseDoc("NanoHTTPD", L("BSD 3-Clause License"), "NOTICE_NANOHTTPD.txt"),
    LicenseDoc(L("Apache FtpServer + MINA"), L("Apache License 2.0"), "NOTICE_APACHE_FTPSERVER.txt"),
    LicenseDoc("rclone", L("MIT; downloaded on first use of Cloud / Remote"), "NOTICE_RCLONE.txt"),
    LicenseDoc("libVLC for Android", "GNU LGPL v2.1 or later (the video / audio player)", "NOTICE_LIBVLC.txt"),
    LicenseDoc(L("commonmark-java + autolink-java"), L("BSD 2-Clause and MIT (the document viewer's Markdown)"), "NOTICE_COMMONMARK.txt"),
    LicenseDoc(L("Libraries"), L("AndroidX, Coil, telephoto, Haze, libsu, Shizuku API, Commons Compress, XZ for Java, zstd-jni, ARSCLib, apksig, Bouncy Castle, SLF4J, QR Code generator, commonmark-java, smali, ANTLR 3 runtime, Guava, JCommander, ASM"), "THIRD_PARTY_LIBRARIES.txt"),
)

/**
 * Settings + About, a full-screen page over the file manager: updates, appearance, default apps,
 * where the credential key lives, and the about block (version, GitHub, licenses). Sub-pages (default apps, a license text) are
 * simple in-screen states; system Back walks back out of them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    var page by rememberSaveable { mutableStateOf("main") }
    var licenseAsset by rememberSaveable { mutableStateOf<String?>(null) }

    // "Access from network" lives here until the Home dashboard links to it; it has its own app bar.
    if (page == "server") {
        ServerScreen(onBack = { page = "main" })
        return
    }

    BackHandler {
        when {
            licenseAsset != null -> licenseAsset = null
            page != "main" -> page = "main"
            else -> onBack()
        }
    }

    val title = when {
        licenseAsset != null -> LICENSE_DOCS.firstOrNull { it.asset == licenseAsset }?.title ?: L("License")
        page == "licenses" -> L("Open-source licenses")
        page == "defaults" -> L("Default apps")
        else -> L("Settings")
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(title) },
            navigationIcon = {
                IconButton(onClick = {
                    when {
                        licenseAsset != null -> licenseAsset = null
                        page != "main" -> page = "main"
                        else -> onBack()
                    }
                }) { Icon(Icons.Filled.ArrowBack, L("Back")) }
            },
            colors = bfeTopBarColors(TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)),
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                licenseAsset != null -> LicenseText(licenseAsset!!)
                page == "licenses" -> LicenseList { licenseAsset = it }
                page == "defaults" -> DefaultAppsPage()
                else -> MainSettings(
                    onOpenLicenses = { page = "licenses" },
                    onOpenDefaults = { page = "defaults" },
                    onOpenLicense = { licenseAsset = it },
                    onOpenServer = { page = "server" },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainSettings(
    onOpenLicenses: () -> Unit,
    onOpenDefaults: () -> Unit,
    onOpenLicense: (String) -> Unit,
    onOpenServer: () -> Unit,
) {
    val context = LocalContext.current
    val check by UpdateManager.check.collectAsState()
    var auto by remember { mutableStateOf(UpdateManager.isAutoCheck(context)) }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // ── Updates ──
        SectionHeader(L("Updates"))
        SettingRow(
            icon = Icons.Filled.SystemUpdate,
            title = L("Check for updates automatically"),
            subtitle = L("Looks for a new stable release when BFE opens, at most every 6 hours."),
            onClick = { auto = !auto; UpdateManager.setAutoCheck(context, auto) },
            trailing = { Switch(checked = auto, onCheckedChange = { auto = it; UpdateManager.setAutoCheck(context, it) }) },
        )
        val last = UpdateManager.lastCheck(context)
        val status = when (val c = check) {
            CheckState.Checking -> L("Checking…")
            is CheckState.UpToDate -> L("You're up to date.")
            is CheckState.Available -> L("%1\$s %2\$s is available.", BRAND_NAME, c.info.versionName)
            CheckState.Failed -> L("Couldn't reach GitHub. Check your connection.")
            CheckState.Idle -> if (last > 0) L("Last checked %1\$s.", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(last))) else L("Not checked yet.")
        }
        SettingRow(
            icon = Icons.Filled.NewReleases,
            title = L("Version %1\$s", BuildConfig.VERSION_NAME),
            subtitle = status,
            trailing = {
                when (val c = check) {
                    CheckState.Checking -> CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    is CheckState.Available -> Button(onClick = { UpdateManager.showOffer(c.info) }) { Text(L("Update")) }
                    else -> OutlinedButton(onClick = { UpdateManager.checkNow(context) }) { Text(L("Check now")) }
                }
            },
        )

        SettingsDivider()
        // ── Appearance ──
        SectionHeader(L("Appearance"))
        LanguageRow()
        // Look: Aurora Glass or the original Classic UI. Switching crossfades from the current screen.
        val view = LocalView.current
        val aurora = ThemeSettings.style == UiStyle.AURORA
        // In Aurora every appearance change crossfades; Classic keeps its instant theme switches.
        fun change(block: () -> Unit) = if (aurora) LookTransition.run(view, block) else block()
        Column(modifier = Modifier.settingsBlock()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(L("Look"), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (aurora) L("Frosted glass over a soft, living backdrop.") else L("BFE's original look."),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            val looks = UiStyle.values()
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                looks.forEachIndexed { i, l ->
                    SegmentedButton(
                        selected = ThemeSettings.style == l,
                        onClick = { if (ThemeSettings.style != l) LookTransition.run(view) { ThemeSettings.setStyle(context, l) } },
                        shape = SegmentedButtonDefaults.itemShape(i, looks.size),
                    ) { Text(l.label) }
                }
            }
        }
        if (aurora) {
            Column(modifier = Modifier.settingsBlock()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Palette, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                    Text(L("Palette"), style = MaterialTheme.typography.bodyLarge)
                }
                Spacer(Modifier.height(8.dp))
                PalettePicker(
                    selected = ThemeSettings.palette,
                    dark = LocalGlass.current.palette.dark,
                    onPick = { p -> if (p != ThemeSettings.palette) change { ThemeSettings.setPalette(context, p) } },
                )
            }
        }
        Column(modifier = Modifier.settingsBlock()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Palette, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Text(L("Theme"), style = MaterialTheme.typography.bodyLarge)
            }
            Spacer(Modifier.height(8.dp))
            val modes = ThemeSettings.Mode.values()
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = ThemeSettings.mode == m,
                        onClick = { change { ThemeSettings.setMode(context, m) } },
                        shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                    ) {
                        Text(when (m) { ThemeSettings.Mode.SYSTEM -> L("System"); ThemeSettings.Mode.LIGHT -> L("Light"); ThemeSettings.Mode.DARK -> L("Dark") })
                    }
                }
            }
        }
        if (ThemeSettings.dynamicSupported) {
            SettingRow(
                icon = Icons.Filled.Palette,
                title = L("Dynamic color"),
                subtitle = if (aurora) L("Tint the accent and the glass with colors from your wallpaper.")
                    else L("Use colors from your wallpaper instead of BFE blue."),
                onClick = { change { ThemeSettings.setDynamic(context, !ThemeSettings.dynamicColor) } },
                trailing = { Switch(checked = ThemeSettings.dynamicColor, onCheckedChange = { on -> change { ThemeSettings.setDynamic(context, on) } }) },
            )
        }
        // Screen rotation lock for every BFE screen (ScreenRotation.kt); the video player keeps its own.
        Column(modifier = Modifier.settingsBlock()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ScreenRotation, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(L("Screen rotation"), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        when (ScreenRotation.mode) {
                            ScreenRotation.Mode.AUTO -> L("Follows your device's rotation setting.")
                            ScreenRotation.Mode.PORTRAIT -> L("BFE always stays upright.")
                            ScreenRotation.Mode.LANDSCAPE -> L("BFE always stays sideways.")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            val rotations = ScreenRotation.Mode.values()
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                rotations.forEachIndexed { i, r ->
                    SegmentedButton(
                        selected = ScreenRotation.mode == r,
                        onClick = { if (ScreenRotation.mode != r) ScreenRotation.set(context, r) },
                        shape = SegmentedButtonDefaults.itemShape(i, rotations.size),
                    ) { Text(r.label) }
                }
            }
        }
        // Launcher icon picker (AppIconSetting.kt).
        AppIconSetting()

        SettingsDivider()
        // ── Files ──
        SectionHeader(L("Files"))
        // Which screen BFE opens on: the Home dashboard, or straight into the last folder you had open.
        Column(modifier = Modifier.settingsBlock()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Home, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Text(L("Start on"), style = MaterialTheme.typography.bodyLarge)
            }
            Spacer(Modifier.height(8.dp))
            var startOn by remember { mutableStateOf(HomePrefs.startOn(context)) }
            val choices = listOf(HomePrefs.START_HOME to L("Home"), HomePrefs.START_LAST_FOLDER to L("Last folder"))
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                choices.forEachIndexed { i, (value, label) ->
                    SegmentedButton(
                        selected = startOn == value,
                        onClick = { startOn = value; HomePrefs.setStartOn(context, value) },
                        shape = SegmentedButtonDefaults.itemShape(i, choices.size),
                    ) { Text(label) }
                }
            }
        }
        SettingRow(
            icon = Icons.Filled.Apps,
            title = L("Default apps"),
            subtitle = L("Apps chosen with “Always use” in Open with."),
            onClick = onOpenDefaults,
            trailing = { Icon(Icons.Filled.ChevronRight, null) },
        )
        SettingRow(
            icon = Icons.Filled.Wifi,
            title = L("Access from network"),
            subtitle = L("Share files with other devices on your Wi-Fi through a browser or FTP."),
            onClick = onOpenServer,
            trailing = { Icon(Icons.Filled.ChevronRight, null) },
        )

        var unpackLimit by remember { mutableStateOf(UnpackManager.limit(context)) }
        SettingRow(
            icon = Icons.Filled.Unarchive,
            title = L("Unpacks at the same time"),
            subtitle = L("More start together, each one gets slower. The rest wait for their turn."),
            onClick = { unpackLimit = unpackLimit % UnpackSchedule.MAX_LIMIT + 1; UnpackManager.setLimit(context, unpackLimit) },
            trailing = { Text("$unpackLimit", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary) },
        )

        SettingsDivider()
        // ── Photo viewer & player ──
        SectionHeader(L("Photos, video & music"))
        var rememberPos by remember { mutableStateOf(MediaPrefs.rememberPosition(context)) }
        SettingRow(
            icon = Icons.Filled.History,
            title = L("Remember playback position"),
            subtitle = L("Offers “Resume from …” for videos and tracks longer than a minute. Off also forgets the saved spots."),
            onClick = { rememberPos = !rememberPos; MediaPrefs.setRememberPosition(context, rememberPos) },
            trailing = { Switch(checked = rememberPos, onCheckedChange = { rememberPos = it; MediaPrefs.setRememberPosition(context, it) }) },
        )
        var pip by remember { mutableStateOf(MediaPrefs.pipOnLeave(context)) }
        SettingRow(
            icon = Icons.Filled.PictureInPictureAlt,
            title = L("Picture-in-picture when leaving"),
            subtitle = L("A playing video shrinks into a floating window on Home or Back instead of stopping."),
            onClick = { pip = !pip; MediaPrefs.setPipOnLeave(context, pip) },
            trailing = { Switch(checked = pip, onCheckedChange = { pip = it; MediaPrefs.setPipOnLeave(context, it) }) },
        )
        SettingRow(
            icon = Icons.Filled.Cloud,
            title = L("Thumbnails for network folders"),
            subtitle = L("Image previews in SMB, cloud and other remote folders. Camera photos use the small preview stored in the file; other images up to 30 MB are fetched once and kept in BFE's cache."),
            onClick = { RemoteThumbs.setEnabled(context, !RemoteThumbs.enabled) },
            trailing = { Switch(checked = RemoteThumbs.enabled, onCheckedChange = { RemoteThumbs.setEnabled(context, it) }) },
        )

        SettingsDivider()
        // ── Security ──
        SectionHeader(L("Security"))
        CredentialProtectionRow()
        RootAccessRow()

        SettingsDivider()
        // ── Troubleshooting ──
        SectionHeader(L("Troubleshooting"))
        var errorLog by remember { mutableStateOf(ErrorLog.isEnabled(context)) }
        SettingRow(
            icon = Icons.Filled.BugReport,
            title = L("Save error logs"),
            subtitle = L("When something fails, BFE adds a dated entry to Download/BFE to attach to a bug report. File names, accounts, addresses and passwords are left out."),
            onClick = { errorLog = !errorLog; ErrorLog.setEnabled(context, errorLog) },
            trailing = { Switch(checked = errorLog, onCheckedChange = { errorLog = it; ErrorLog.setEnabled(context, it) }) },
        )
        var fullUnpackLog by remember { mutableStateOf(com.the412banner.bfe.util.FullUnpackLog.isEnabled(context)) }
        SettingRow(
            icon = Icons.Filled.Description,
            title = L("Keep full unpack logs"),
            subtitle = L("When an unpack fails, BFE saves everything the unpacker printed to Download/BFE (BFE-unpack-….log). Unlike the error log it includes file and folder names, so check it before sharing."),
            onClick = { fullUnpackLog = !fullUnpackLog; com.the412banner.bfe.util.FullUnpackLog.setEnabled(context, fullUnpackLog) },
            trailing = {
                Switch(checked = fullUnpackLog, onCheckedChange = { fullUnpackLog = it; com.the412banner.bfe.util.FullUnpackLog.setEnabled(context, it) })
            },
        )

        SettingsDivider()
        // ── About ──
        SectionHeader(L("About"))
        SettingRow(
            icon = Icons.Filled.Description,
            title = "$BRAND_NAME ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            subtitle = L("A file manager and archive tool for Android. Free software under the GPL-3.0."),
        )
        SettingRow(
            icon = Icons.Filled.Code,
            title = L("Source code on GitHub"),
            subtitle = "github.com/The412Banner/BFE",
            onClick = { UpdateManager.openUrl(context, UpdateManager.REPO_PAGE) },
            trailing = { Icon(Icons.Filled.OpenInNew, null) },
        )
        SettingRow(
            icon = Icons.Filled.NewReleases,
            title = L("Release notes"),
            subtitle = L("What changed in each version"),
            onClick = { UpdateManager.openUrl(context, UpdateManager.REPO_PAGE + "/releases") },
            trailing = { Icon(Icons.Filled.OpenInNew, null) },
        )
        SettingRow(
            icon = Icons.Filled.Gavel,
            title = L("License"),
            subtitle = L("GNU General Public License v3.0"),
            onClick = { onOpenLicense("LICENSE_BFE_GPL-3.0.txt") },
            trailing = { Icon(Icons.Filled.ChevronRight, null) },
        )
        SettingRow(
            icon = Icons.Filled.Gavel,
            title = L("Open-source licenses"),
            subtitle = L("7-Zip, innoextract, unarc, FFmpeg, x264, libVLC, NanoHTTPD, Apache FtpServer and libraries"),
            onClick = onOpenLicenses,
            trailing = { Icon(Icons.Filled.ChevronRight, null) },
        )
        Spacer(Modifier.height(24.dp))
    }
}

/** Read-only: where the credential vault's key lives (StrongBox / TEE / software), as the keystore reports it. */
/** Whether BFE may use root, and whether it has it. */
@Composable
private fun RootAccessRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var has by remember { mutableStateOf(RootAccess.available) }
    var busy by remember { mutableStateOf(false) }
    val on = RootAccess.allowed && has != false
    fun switch() {
        if (busy) return
        busy = true
        val want = !on
        scope.launch {
            val ok = withContext(Dispatchers.IO) { RootAccess.allow(want) }
            has = ok
            busy = false
            if (want && !ok) AppSnackbar.show(context, L("BFE didn't get root. Allow it in your root app (Magisk, KernelSU), then try again."), long = true)
        }
    }
    SettingRow(
        icon = Icons.Filled.AdminPanelSettings,
        title = L("Root access"),
        subtitle = when {
            has == true -> L("BFE has root")
            on -> L("Asked for when something needs it")
            else -> L("Off")
        },
        onClick = { switch() },
        trailing = { Switch(checked = on, enabled = !busy, onCheckedChange = { switch() }) },
    )
}

/** BFE's language; picking another starts BFE again in it. */
@Composable
private fun LanguageRow() {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val current = remember { Lang.tag(context) }
    SettingRow(
        icon = Icons.Filled.Translate,
        title = L("Language"),
        subtitle = if (current.isEmpty()) L("Same as the phone") else Lang.LANGUAGES.firstOrNull { it.first == current }?.second,
        onClick = { open = true },
    )
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(L("Language")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((tag, name) in Lang.LANGUAGES) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            open = false
                            if (tag != current) (context as? android.app.Activity)?.let { Lang.set(it, tag) }
                        }.padding(vertical = 6.dp),
                    ) {
                        RadioButton(selected = tag == current, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(name.ifEmpty { L("Same as the phone") }, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(L("Cancel")) } },
    )
}

@Composable
private fun CredentialProtectionRow() {
    val context = LocalContext.current
    val vault by produceState<Result<VaultProtection>?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { SecretVault.protection(context) } }
    }
    val level = vault?.getOrNull()
    val weak = vault != null && level != VaultProtection.STRONGBOX && level != VaultProtection.TEE && level != VaultProtection.SECURE_HARDWARE
    val covers = " " + L("Covers Cloud and Remote accounts, the Access from network password and signing-key passwords.")
    SettingRow(
        icon = if (weak) Icons.Filled.Warning else Icons.Filled.VerifiedUser,
        iconTint = if (weak) MaterialTheme.colorScheme.error else null,
        title = L("Credential encryption"),
        subtitle = when (level) {
            null -> if (vault == null) L("Checking…") else L("The credential key isn't available right now. Saved sign-ins stay locked until it is.")
            VaultProtection.STRONGBOX -> L("Credentials are encrypted with a hardware key (StrongBox, a separate security chip).%1\$s", covers)
            VaultProtection.TEE -> L("Credentials are encrypted with a hardware key (Trusted Execution Environment).%1\$s", covers)
            VaultProtection.SECURE_HARDWARE -> L("Credentials are encrypted with a hardware key (secure hardware).%1\$s", covers)
            VaultProtection.SOFTWARE -> L("Credentials are encrypted, but this device has no secure hardware for the key: Android protects it in software only.%1\$s", covers)
            VaultProtection.UNKNOWN -> L("Credentials are encrypted with an Android Keystore key; this device doesn't report whether it's held in hardware.%1\$s", covers)
        },
    )
}

@Composable
private fun SectionHeader(text: String) {
    if (isAurora) {
        SectionLabel(text, Modifier.padding(start = 16.dp, end = 16.dp))
        return
    }
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
    )
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    iconTint: Color? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            // Aurora Glass: each row is its own glass card.
            .then(if (isAurora) Modifier.padding(horizontal = 12.dp, vertical = 3.dp).glass(Glass.Chip, GlassLevel.Panel) else Modifier)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Icon(icon, null, tint = iconTint ?: MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

/** A settings block (a heading + its control). Classic: padded on the page. Aurora: a glass card. */
@Composable
private fun Modifier.settingsBlock(): Modifier =
    if (isAurora) padding(horizontal = 12.dp, vertical = 3.dp).glass(Glass.Chip, GlassLevel.Panel).padding(horizontal = 16.dp, vertical = 12.dp)
    else padding(horizontal = 16.dp, vertical = 8.dp)

/** The rule between settings sections. Aurora: space instead (the cards separate themselves). */
@Composable
private fun SettingsDivider() {
    if (isAurora) Spacer(Modifier.height(4.dp))
    else HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun LicenseList(onOpen: (String) -> Unit) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(LICENSE_DOCS) { doc ->
            SettingRow(
                icon = Icons.Filled.Gavel,
                title = doc.title,
                subtitle = doc.subtitle,
                onClick = { onOpen(doc.asset) },
                trailing = { Icon(Icons.Filled.ChevronRight, null) },
            )
        }
    }
}

@Composable
private fun LicenseText(asset: String) {
    val context = LocalContext.current
    val text by produceState<String?>(null, asset) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.assets.open(asset).bufferedReader().use { it.readText() } }
                .getOrElse { L("This license text is missing from the build.") }
        }
    }
    val t = text
    if (t == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else {
        // Notices are pre-formatted plain text: monospace, scrollable both ways, selectable.
        SelectionContainer {
            Text(
                t,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                modifier = Modifier
                    .fillMaxSize()
                    // Aurora: the notice reads on a glass panel over the backdrop.
                    .then(if (isAurora) Modifier.padding(12.dp).glass(Glass.Card, GlassLevel.Raised) else Modifier)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(16.dp),
            )
        }
    }
}

@Composable
private fun DefaultAppsPage() {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val entries = remember(tick) { DefaultApps.all(context) }
    if (entries.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(Icons.Filled.Apps, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(L("No default apps yet"), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                L("Turn on “Always use for .ext” in the Open with sheet to remember an app for a file type."),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(entries, key = { it.ext }) { e ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(".${e.ext}", style = MaterialTheme.typography.bodyLarge)
                    Text(e.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { DefaultApps.remove(context, e.ext); tick++ }) {
                    Icon(Icons.Filled.Close, L("Clear default for .%1\$s", e.ext))
                }
            }
        }
        item {
            TextButton(
                onClick = { DefaultApps.clear(context); tick++ },
                modifier = Modifier.padding(16.dp),
            ) { Text(L("Clear all defaults")) }
        }
    }
}
