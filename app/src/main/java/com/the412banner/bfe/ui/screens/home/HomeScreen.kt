@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.the412banner.bfe.ui.screens.home

import com.the412banner.bfe.i18n.L
import com.the412banner.bfe.ui.screens.PullRefreshBox
import android.content.res.Configuration
import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FiberNew
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.the412banner.bfe.ui.components.BfeDropdownMenu
import com.the412banner.bfe.ui.icons.FileTypeIcon
import com.the412banner.bfe.BuildConfig
import com.the412banner.bfe.core.StringUtils
import com.the412banner.bfe.nearby.NearbyManager
import com.the412banner.bfe.storage.RootAccess
import com.the412banner.bfe.storage.RootBackend
import com.the412banner.bfe.ui.components.BRAND_NAME
import com.the412banner.bfe.ui.components.BrandWordmark
import com.the412banner.bfe.ui.screens.MenuItemDivider
import com.the412banner.bfe.ui.screens.OutlinedAlertDialog
import com.the412banner.bfe.ui.screens.categories.CountSize
import com.the412banner.bfe.ui.screens.categories.MediaCategory
import com.the412banner.bfe.ui.screens.describeLocation
import com.the412banner.bfe.ui.screens.outlinedMenuCard
import com.the412banner.bfe.update.UpdateManager
import com.the412banner.bfe.ui.theme.isAurora
import com.the412banner.bfe.util.AppSnackbar
import com.the412banner.bfe.util.FavoritesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.NumberFormat

/** A tile's identity: its icon and colour (fixed, like the drive badges — they say WHAT, not the theme). */
internal data class TileStyle(val icon: ImageVector, val color: Color)

internal object HomeTileStyles {
    val Main = TileStyle(Icons.Filled.Smartphone, Color(0xFF2563EB))
    val Sd = TileStyle(Icons.Filled.SdStorage, Color(0xFF16A34A))
    val System = TileStyle(Icons.Filled.Memory, Color(0xFF64748B))
    val Downloads = TileStyle(Icons.Filled.Download, Color(0xFF0D9488))
    val Images = TileStyle(Icons.Filled.Image, Color(0xFFD97706))
    val Audio = TileStyle(Icons.Filled.MusicNote, Color(0xFF9333EA))
    val Videos = TileStyle(Icons.Filled.VideoLibrary, Color(0xFFDC2626))
    val Documents = TileStyle(Icons.Filled.Description, Color(0xFF6366F1))
    val Apps = TileStyle(Icons.Filled.Android, Color(0xFF65A30D))
    val Recent = TileStyle(Icons.Filled.FiberNew, Color(0xFFDB2777))
    val Cloud = TileStyle(Icons.Filled.Cloud, Color(0xFF0284C7))
    val Remote = TileStyle(Icons.Filled.Dns, Color(0xFF0E7490))
    val Nearby = TileStyle(Icons.Filled.Devices, Color(0xFF7C3AED))
    val Network = TileStyle(Icons.Filled.Wifi, Color(0xFFEA580C))

    fun of(cat: MediaCategory): TileStyle = when (cat) {
        MediaCategory.IMAGES -> Images
        MediaCategory.AUDIO -> Audio
        MediaCategory.VIDEOS -> Videos
        MediaCategory.DOCUMENTS -> Documents
        MediaCategory.RECENT -> Recent
    }
}

/** One cell of the grid: what it shows and what a tap does. */
internal class HomeTile(
    val key: String,
    val label: String,
    val style: TileStyle,
    val stats: String?,
    val fraction: Float? = null,
    // Whether the tile shows a usage bar; true for main storage even before its numbers load, so the
    // tile's measured height doesn't change when they arrive.
    val hasBar: Boolean = fraction != null,
    val onClick: () -> Unit,
)

/**
 * BFE's first screen: a grid of rounded tiles (4 columns in portrait, more in landscape) for storage,
 * file categories, apps and the network features, each with a live stats line, then a Favorites row.
 * Numbers come from [HomeStatsStore], measured off the main thread and refreshed whenever Home is
 * shown or the app resumes; a tile shows "…" until its number is in.
 */
@Composable
fun HomeScreen(
    onOpenFolder: (FmLocationRequest) -> Unit,
    onOpenFiles: () -> Unit,
    onOpenCategory: (MediaCategory) -> Unit,
    onOpenApps: () -> Unit,
    onOpenCloud: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenServer: () -> Unit,
    onOpenNearby: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val nearby by NearbyManager.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val stats by HomeStatsStore.stats.collectAsState()

    // Re-measure whenever Home is (re)shown or BFE comes back to the foreground (ON_RESUME also fires
    // right away when the observer is added to an already-resumed screen).
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                HomeStatsStore.refresh(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val favorites = remember(resumeTick) { FavoritesStore.list(context).map(::File).filter { it.isDirectory } }

    // "System" browses "/" through root when BFE has (or is now granted) it, else read-only as a plain folder.
    fun openSystem() {
        scope.launch {
            val root = withContext(Dispatchers.IO) {
                if (RootAccess.available == false) null
                else if (RootAccess.ensure()) RootBackend.stat("/") else null
            }
            if (root != null && root.isDir) onOpenFolder(FmLocationRequest.alt(root, L("System")))
            else onOpenFolder(FmLocationRequest.folder(File("/"), File("/")))
        }
    }

    val counts = remember { NumberFormat.getIntegerInstance() }
    fun sizeAndCount(cs: CountSize?): String? = cs?.let {
        val n = counts.format(it.count)
        StringUtils.formatBytes(it.bytes) + "\n" + if (it.count == 1) L("%1\$s file", n) else L("%1\$s files", n)
    }
    // Capacity reads like Android's own Settings → Storage (decimal units: a 256 GB phone says 256 GB).
    fun capacity(used: Long, total: Long): String =
        "${Formatter.formatShortFileSize(context, used)} / ${Formatter.formatShortFileSize(context, total)}"

    val tiles = buildList {
        val main = stats.main
        add(HomeTile("main", L("Main storage"), HomeTileStyles.Main, main?.let { capacity(it.used, it.total) }, main?.fraction, hasBar = true) {
            onOpenFolder(FmLocationRequest.folder(main?.dir ?: File("/storage/emulated/0")))
        })
        stats.removable.forEach { v ->
            add(HomeTile("vol:${v.dir.path}", v.label, HomeTileStyles.Sd,
                if (v.total > 0) capacity(v.used, v.total) else if (!v.readable) L("Not readable") else null,
                v.fraction.takeIf { v.total > 0 }) {
                if (v.readable) onOpenFolder(FmLocationRequest.folder(v.dir, v.dir))
                else AppSnackbar.show(context, L("%1\$s is mounted but not readable right now", v.label))
            })
        }
        add(HomeTile("system", L("System"), HomeTileStyles.System, if (stats.root == true) L("Root access") else L("Read-only")) { openSystem() })
        add(HomeTile("downloads", L("Downloads"), HomeTileStyles.Downloads,
            stats.downloads?.let { (if (it.count == 1) L("%1\$s\n%2\$s item", StringUtils.formatBytes(it.bytes), counts.format(it.count)) else L("%1\$s\n%2\$s items", StringUtils.formatBytes(it.bytes), counts.format(it.count))) }) {
            onOpenFolder(FmLocationRequest.folder(HomeStatsStore.downloadsDir()))
        })
        listOf(MediaCategory.IMAGES, MediaCategory.AUDIO, MediaCategory.VIDEOS, MediaCategory.DOCUMENTS).forEach { cat ->
            add(HomeTile(cat.name, cat.title, HomeTileStyles.of(cat), mediaStats(stats, cat) { sizeAndCount(it) }) { onOpenCategory(cat) })
        }
        val apps = stats.apps
        add(HomeTile("apps", L("Apps"), HomeTileStyles.Apps, apps?.let {
            val n = (if (it.count == 1) L("%1\$s app", counts.format(it.count)) else L("%1\$s apps", counts.format(it.count)))
            if (it.bytes != null) "${StringUtils.formatBytes(it.bytes)}\n$n" else n
        }) { onOpenApps() })
        add(HomeTile(MediaCategory.RECENT.name, MediaCategory.RECENT.title, HomeTileStyles.Recent,
            mediaStats(stats, MediaCategory.RECENT) { sizeAndCount(it) }) { onOpenCategory(MediaCategory.RECENT) })
        add(HomeTile("cloud", L("Cloud"), HomeTileStyles.Cloud, L("Cloud storage")) { onOpenCloud() })
        add(HomeTile("remote", L("Remote"), HomeTileStyles.Remote, L("SFTP · SMB · WebDAV")) { onOpenRemote() })
        val around = nearby.devices.count { it.online }
        add(HomeTile("nearby", L("Nearby devices"), HomeTileStyles.Nearby, if (!nearby.enabled) L("Off") else if (around == 0) L("None found") else L("%1\$s found", around)) { onOpenNearby() })
        add(HomeTile("network", L("Access from network"), HomeTileStyles.Network, L("HTTP · FTP")) { onOpenServer() })
    }

    // Other apps' storage pinned to Home (tiles + the ＋ tile), shared by both looks.
    val appStorage = rememberHomeAppStorage(refreshKey = resumeTick, onOpen = onOpenFolder)

    // Aurora Glass lays the same tiles and favourites out on glass (HomeAurora.kt); Classic below.
    if (isAurora) {
        AuroraHome(
            tiles = tiles,
            appStorage = appStorage,
            favorites = favorites,
            stats = stats,
            onOpenFolder = onOpenFolder,
            onOpenFiles = onOpenFiles,
            onOpenServer = onOpenServer,
            onOpenSettings = onOpenSettings,
            onRefresh = { HomeStatsStore.refresh(context, force = true) },
        )
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        HomeTopBar(
            onOpenFiles = onOpenFiles,
            onAddAppStorage = appStorage.add,
            onOpenSettings = onOpenSettings,
            onRefresh = { HomeStatsStore.refresh(context, force = true) },
        )

        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            val grid = homeGrid(maxWidth, landscape, sidePadding = 12.dp)
            val heights = rememberHomeTileHeights(tiles.chunked(grid.tilesAcross), grid.tileWidth)
            PullRefreshBox(onRefresh = { HomeStatsStore.refresh(context, force = true) }, modifier = Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(grid.columns),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(tiles, key = { it.key }, span = { GridItemSpan(grid.tileSpan) }) { tile -> HomeTileCard(tile, heights[tile.key] ?: HOME_TILE_HEIGHT) }
    
                    // Other apps' storage pinned to Home, then a ＋ tile to add another.
                    item(key = "appstorage-header", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            L("App storage"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                        )
                    }
                    items(appStorage.pins, key = { "pin:" + it.key }, span = { GridItemSpan(grid.appSpan) }) { pin ->
                        AppStorageTileCard(pin, onClick = { appStorage.open(pin) }, onLongClick = { appStorage.remove(pin) })
                    }
                    item(key = "appstorage-add", span = { GridItemSpan(grid.appSpan) }) { AddAppStorageTile(onClick = appStorage.add) }
    
                    item(key = "favorites", span = { GridItemSpan(maxLineSpan) }) {
                        FavoritesRow(favorites, onOpen = { onOpenFolder(FmLocationRequest.folder(it)) })
                    }
                }
            }
        }
    }
}

private fun mediaStats(stats: HomeStats, cat: MediaCategory, fmt: (CountSize?) -> String?): String? =
    if (!stats.media.containsKey(cat)) null else stats.media[cat]?.let { fmt(it) } ?: L("Unavailable")

@Composable
private fun HomeTopBar(onOpenFiles: () -> Unit, onAddAppStorage: () -> Unit, onOpenSettings: () -> Unit, onRefresh: () -> Unit) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    val checkForUpdates = rememberUpdateCheck()

    TopAppBar(
        title = { BrandWordmark() },
        actions = {
            IconButton(onClick = onAddAppStorage) {
                Icon(Icons.Filled.Add, L("Add app storage"), tint = MaterialTheme.colorScheme.primary)
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, L("More")) }
                BfeDropdownMenu(expanded = menu, onDismissRequest = { menu = false }, modifier = Modifier.outlinedMenuCard()) {
                    DropdownMenuItem(
                        text = { Text(L("Open file manager")) },
                        leadingIcon = { Icon(Icons.Filled.FolderOpen, null, tint = MaterialTheme.colorScheme.primary) },
                        onClick = { menu = false; onOpenFiles() },
                    )
                    MenuItemDivider()
                    DropdownMenuItem(
                        text = { Text(L("Refresh")) },
                        leadingIcon = { Icon(Icons.Filled.Refresh, null, tint = MaterialTheme.colorScheme.primary) },
                        onClick = { menu = false; onRefresh() },
                    )
                    MenuItemDivider()
                    DropdownMenuItem(
                        text = { Text(L("Settings")) },
                        leadingIcon = { Icon(Icons.Filled.Settings, null, tint = MaterialTheme.colorScheme.primary) },
                        onClick = { menu = false; onOpenSettings() },
                    )
                    MenuItemDivider()
                    DropdownMenuItem(
                        text = { Text(L("Check for updates")) },
                        leadingIcon = { Icon(Icons.Filled.SystemUpdate, null, tint = MaterialTheme.colorScheme.primary) },
                        onClick = { menu = false; checkForUpdates() },
                    )
                    MenuItemDivider()
                    DropdownMenuItem(
                        text = { Text(L("About")) },
                        leadingIcon = { Icon(Icons.Filled.Info, null, tint = MaterialTheme.colorScheme.primary) },
                        onClick = { menu = false; showAbout = true },
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    )

    if (showAbout) HomeAboutDialog(onDismiss = { showAbout = false }, onOpenSettings = onOpenSettings)
}

/**
 * "Check for updates" from Home: returns the action; the outcome is reported as a message (an
 * available update opens the usual update dialog). Shared by both looks.
 */
@Composable
internal fun rememberUpdateCheck(): () -> Unit {
    val context = LocalContext.current
    var checkAsked by remember { mutableStateOf(false) }
    val check by UpdateManager.check.collectAsState()
    LaunchedEffect(check, checkAsked) {
        if (!checkAsked) return@LaunchedEffect
        when (check) {
            is UpdateManager.CheckState.UpToDate -> { checkAsked = false; AppSnackbar.show(context, L("%1\$s %2\$s is the latest version", BRAND_NAME, BuildConfig.VERSION_NAME)) }
            UpdateManager.CheckState.Failed -> { checkAsked = false; AppSnackbar.show(context, L("Couldn't reach GitHub. Check your connection.")) }
            is UpdateManager.CheckState.Available -> checkAsked = false
            else -> Unit
        }
    }
    return { checkAsked = true; UpdateManager.checkNow(context) }
}

/** Home's About box (both looks). */
@Composable
internal fun HomeAboutDialog(onDismiss: () -> Unit, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    OutlinedAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Info, null) },
        title = { Text("$BRAND_NAME ${BuildConfig.VERSION_NAME}") },
        text = {
            Text(
                L("A file manager and archive tool for Android. Free software under the GPL-3.0.\n\nVersion %1\$s (%2\$s). Licenses, release notes and update options are in Settings.", BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(L("Close")) } },
        dismissButton = {
            Row {
                TextButton(onClick = { UpdateManager.openUrl(context, UpdateManager.REPO_PAGE) }) { Text(L("Source code")) }
                TextButton(onClick = { onDismiss(); onOpenSettings() }) { Text(L("Settings")) }
            }
        },
    )
}

/** A rounded tile, laid out by [HomeTileBody]; the usage bar is a plain progress bar. */
@Composable
private fun HomeTileCard(tile: HomeTile, height: Dp) {
    HomeTileFrame(onClick = tile.onClick, onLongClick = null, wide = true, height = height) {
        HomeTileBody(tile, iconBackground = tile.style.color.copy(alpha = 0.16f), iconTint = tile.style.color) { f ->
            LinearProgressIndicator(
                progress = { f },
                color = tile.style.color,
                trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
            )
        }
    }
}

// A dashboard tile's metrics, shared by [HomeTileBody] (drawing) and [rememberHomeTileHeights]
// (measuring), so the measured height is exactly what the tile draws.
private val TileNameStyle = TextStyle(fontSize = 16.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
private val TileStatsStyle = TextStyle(fontSize = 11.sp, lineHeight = 13.sp, textAlign = TextAlign.Center)
private val TileGap = 6.dp
private val TileIconSize = 36.dp
private val TileBarHeight = 4.dp
private val TilePadding = 8.dp   // HomeTileFrame's padding for wide tiles, on every side

/**
 * A dashboard tile's content (Classic and Aurora), all centred: the name across the top, the icon in
 * a tinted circle under it, the stats along the bottom ("2.22 GB" over "5,342 files") and, for
 * storage, a usage bar under those. Any height beyond [rememberHomeTileHeights]' measure (a taller
 * tile in the same row) goes either side of the icon.
 */
@Composable
internal fun ColumnScope.HomeTileBody(
    tile: HomeTile,
    iconBackground: Color,
    iconTint: Color,
    usageBar: @Composable (Float) -> Unit,
) {
    Text(
        tile.label,
        style = LocalTextStyle.current.merge(TileNameStyle),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(TileGap))
    Spacer(Modifier.weight(1f))
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.align(Alignment.CenterHorizontally).size(TileIconSize).clip(CircleShape).background(iconBackground),
    ) {
        Icon(tile.style.icon, null, tint = iconTint, modifier = Modifier.size(20.dp))
    }
    Spacer(Modifier.weight(1f))
    Spacer(Modifier.height(TileGap))
    Text(
        tile.stats ?: "…",
        style = LocalTextStyle.current.merge(TileStatsStyle),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
    tile.fraction?.let { f ->
        Spacer(Modifier.height(TileGap))
        usageBar(f)
    }
}

/**
 * Each dashboard tile's height, measured rather than guessed, so the tiles fit their content on any
 * screen size, density and font size with no spare room: the padding, the name at the tile's real
 * width (one or two lines), the icon, two lines of stats (always, so a tile doesn't grow when its
 * stats load) and the usage bar if it has one. Tiles in a row share the row's tallest height; [rows]
 * lists them row by row, and [tileWidth] is one tile's width.
 */
@Composable
internal fun rememberHomeTileHeights(rows: List<List<HomeTile>>, tileWidth: Dp): Map<String, Dp> {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val nameStyle = LocalTextStyle.current.merge(TileNameStyle)
    val statsStyle = LocalTextStyle.current.merge(TileStatsStyle)
    val shape = rows.map { row -> row.map { Triple(it.key, it.label, it.hasBar) } }
    return remember(shape, tileWidth, density, nameStyle, statsStyle) {
        with(density) {
            // Measured a dp narrower than the tile's text area, and given a dp of slack in height, so
            // the grid's pixel rounding can never add a line or clip the bottom.
            val text = Constraints(maxWidth = (tileWidth - TilePadding * 2 - 1.dp).roundToPx().coerceAtLeast(1))
            fun linesHeight(s: String, style: TextStyle): Dp =
                measurer.measure(s, style, overflow = TextOverflow.Ellipsis, maxLines = 2, constraints = text).size.height.toDp()
            val stats = linesHeight("0\n0", statsStyle)
            buildMap {
                for (row in rows) {
                    val height = row.maxOfOrNull { tile ->
                        TilePadding * 2 + linesHeight(tile.label, nameStyle) + TileGap + TileIconSize + TileGap + stats +
                            (if (tile.hasBar) TileGap + TileBarHeight else 0.dp) + 1.dp
                    } ?: continue
                    row.forEach { put(it.key, height) }
                }
            }
        }
    }
}

/**
 * Home's grid. App-storage tiles take [appSpan] columns: as many per row as fit at ~76 dp (portrait) /
 * ~96 dp (landscape), an even count. Dashboard tiles take [tileSpan]: in portrait as many per row as
 * fit at ~98 dp (four on a typical phone), in landscape two app tiles' worth; [tileWidth] is one
 * dashboard tile's width. [columns] is the least common multiple, so both kinds of tile fill whole rows.
 */
internal class HomeGrid(val columns: Int, val tileSpan: Int, val appSpan: Int, val tileWidth: Dp) {
    val tilesAcross: Int get() = columns / tileSpan
}

internal fun homeGrid(maxWidth: Dp, landscape: Boolean, sidePadding: Dp): HomeGrid {
    val cells = if (landscape) (maxWidth / 96.dp).toInt().coerceIn(6, 12) else (maxWidth / 76.dp).toInt().coerceIn(4, 8)
    val appAcross = cells - cells % 2
    // n tiles of width w with the grid's 8 dp gaps fit when n·(w + 8) ≤ the width inside the padding + 8.
    val tilesAcross = if (landscape) appAcross / 2 else ((maxWidth - sidePadding * 2 + 8.dp) / 106.dp).toInt().coerceIn(3, 6)
    var columns = appAcross
    while (columns % tilesAcross != 0) columns += appAcross
    val tileSpan = columns / tilesAcross
    val cell = (maxWidth - sidePadding * 2 - 8.dp * (columns - 1)) / columns
    return HomeGrid(columns, tileSpan, columns / appAcross, tileWidth = cell * tileSpan + 8.dp * (tileSpan - 1))
}

/** Favourite folders (the file manager's ★ list) as a scrolling row; a hint when there are none. */
@Composable
private fun FavoritesRow(favorites: List<File>, onOpen: (File) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) {
            Icon(Icons.Filled.Star, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(L("Favorites"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onBackground)
        }
        if (favorites.isEmpty()) {
            Text(
                L("Add a folder with its ⋮ menu → Add to Favorites in the file manager to pin it here."),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
            return@Column
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(favorites, key = { it.absolutePath }) { dir ->
                val where = remember(dir.absolutePath) { describeLocation(dir).driveLabel }
                Card(
                    modifier = Modifier.widthIn(min = 120.dp, max = 220.dp).clip(RoundedCornerShape(12.dp)).clickable { onOpen(dir) },
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        FileTypeIcon(dir.name, isDir = true, size = 28.dp)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(dir.name.ifBlank { dir.path }, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(where, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}
