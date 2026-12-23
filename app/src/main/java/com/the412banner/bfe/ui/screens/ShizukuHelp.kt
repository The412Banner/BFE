package com.the412banner.bfe.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.the412banner.bfe.i18n.L
import com.the412banner.bfe.storage.ShizukuAccess

/** Why Android/data or Android/obb can't be opened, and the one step that changes it. */
@Composable
internal fun ShizukuHelpDialog(status: ShizukuAccess.Status, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val missing = status == ShizukuAccess.Status.NOT_INSTALLED
    OutlinedAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L("Android keeps this folder closed")) },
        text = {
            Text(
                when (status) {
                    ShizukuAccess.Status.NOT_INSTALLED -> L("BFE can open it with root, or with the free app Shizuku, which works without root.")
                    ShizukuAccess.Status.NOT_RUNNING -> L("Shizuku is installed but not started. Start it, then open this folder again. Without root it has to be started again after every restart of the phone.")
                    else -> L("Shizuku doesn't let BFE in. Allow BFE in Shizuku under authorized apps, then open this folder again.")
                },
            )
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                runCatching {
                    context.startActivity(
                        if (missing) Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/"))
                        else context.packageManager.getLaunchIntentForPackage(ShizukuAccess.PACKAGE),
                    )
                }
            }) { Text(if (missing) L("Get Shizuku") else L("Open Shizuku")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L("Close")) } },
    )
}
