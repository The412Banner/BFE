package com.the412banner.bfe

import com.the412banner.bfe.storage.RootAccess
import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import com.the412banner.bfe.appicon.AppIcons
import com.the412banner.bfe.cloud.RemoteThumbs
import com.the412banner.bfe.i18n.Lang
import com.the412banner.bfe.nearby.NearbyManager
import com.the412banner.bfe.security.CredentialMigration
import com.the412banner.bfe.unpack.AppFront
import com.the412banner.bfe.util.ScreenRotation

/**
 * App-wide setup: Coil's shared image loader also decodes video frames (VideoFrameDecoder, via
 * Android's MediaMetadataRetriever), so file lists show real video thumbnails, and every thumbnail
 * fades in instead of popping. Images in remote folders get previews through [RemoteThumbs]. It also lets [AppIcons] finish an app-icon switch once BFE is in the
 * background, moves any secret an older BFE kept in plain text into the credential vault, and
 * applies the Screen rotation setting to every screen.
 */
class BfeApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        Lang.init(this)
        RootAccess.init(this)
        AppIcons.install(this)
        CredentialMigration.start(this)
        ScreenRotation.install(this)
        RemoteThumbs.install(this)
        NearbyManager.install(this)
        AppFront.install(this)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        Lang.init(this)
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
                add(RemoteThumbs.Keyer())
                add(RemoteThumbs.Factory())
            }
            .crossfade(true)
            .build()
}
