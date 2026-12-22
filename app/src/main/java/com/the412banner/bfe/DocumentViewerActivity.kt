package com.the412banner.bfe

import com.the412banner.bfe.i18n.L
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.the412banner.bfe.docs.DocFormats
import com.the412banner.bfe.docs.DocKind
import com.the412banner.bfe.ui.components.BfePage
import com.the412banner.bfe.ui.docs.DocumentViewerScreen
import com.the412banner.bfe.ui.theme.BfeTheme
import com.the412banner.bfe.util.AppSnackbar

/**
 * BFE's built-in document viewer: PDF (PdfRenderer pages with zoom), OpenDocument and Office Open XML
 * text / spreadsheets / presentations, RTF, Markdown, EPUB (converted to HTML on the device, offline,
 * and shown in a WebView with BFE's reading style), CSV / TSV tables, and plain text / logs / code
 * (a lazy text view that copes with very large files). Older binary .doc / .xls / .ppt are recognised
 * and explained, not rendered. Opened from BFE's Open with sheet (View document) and offered to other
 * apps as "BFE Documents".
 */
class DocumentViewerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        val path = intent.getStringExtra(EXTRA_PATH)
        if (uri == null && path == null) { finish(); return }
        val name = intent.getStringExtra(EXTRA_NAME)
        val mime = intent.type
        // "Open in BFE as → Text editor": show any file as text, whatever its kind.
        val asText = intent.getBooleanExtra(EXTRA_FORCE_TEXT, false)
        setContent {
            BfeTheme {
                BfePage {
                    DocumentViewerScreen(uri = uri, explicitPath = path, nameHint = name, mime = mime, startAsText = asText, onClose = { finish() })
                }
            }
        }
    }

    internal companion object {
        const val EXTRA_PATH = "com.the412banner.bfe.extra.DOC_PATH"
        const val EXTRA_NAME = "com.the412banner.bfe.extra.DOC_NAME"
        const val EXTRA_FORCE_TEXT = "com.the412banner.bfe.extra.DOC_FORCE_TEXT"
    }
}

/** Opening BFE's document viewer from anywhere in the app. */
object DocumentViewer {
    /**
     * True when BFE's viewer opens [name] (by extension, else [mime]): PDF, OpenDocument, Office Open
     * XML, RTF, Markdown, EPUB, CSV / TSV, plain text / logs / configs / code — and the older binary
     * Office formats, for which the viewer explains why they can't be shown and offers other apps.
     */
    fun isDocumentName(name: String, mime: String? = null): Boolean = DocFormats.isViewable(name, mime)

    /** True for the plain-text kinds ("View text" rather than "View document"). */
    fun isTextName(name: String, mime: String? = null): Boolean = DocFormats.kindOf(name, mime) == DocKind.TEXT

    /** True for binary .doc / .xls / .ppt: the viewer only explains them, so a caller may prefer the sheet. */
    fun isLegacyOfficeName(name: String, mime: String? = null): Boolean = DocFormats.kindOf(name, mime) == DocKind.LEGACY_OFFICE

    /**
     * The viewer for [path] (a real, readable file — preferred: no copy, and Markdown's relative
     * pictures load) or [uri] (a content:// Uri, read-granted to the viewer). [name] is what the file
     * is called (its kind comes from it), [mime] a hint when the name has no extension. [forceText]
     * opens it in the text view whatever its kind (Open in BFE as → Text editor).
     */
    fun intent(context: Context, path: String?, uri: Uri?, name: String, mime: String? = null, forceText: Boolean = false): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            component = component(context)
            putExtra(DocumentViewerActivity.EXTRA_NAME, name)
            if (forceText) putExtra(DocumentViewerActivity.EXTRA_FORCE_TEXT, true)
            path?.let { putExtra(DocumentViewerActivity.EXTRA_PATH, it) }
            when {
                uri != null -> { setDataAndType(uri, mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                mime != null -> type = mime
            }
        }

    fun open(context: Context, path: String?, uri: Uri?, name: String, mime: String? = null, forceText: Boolean = false) {
        runCatching { context.startActivity(intent(context, path, uri, name, mime, forceText)) }
            .onFailure { AppSnackbar.show(context, L("Couldn't open %1\$s", name)) }
    }

    fun component(context: Context): ComponentName = ComponentName(context, DocumentViewerActivity::class.java)

    fun label(context: Context): String = context.getString(R.string.documents_label)
}
