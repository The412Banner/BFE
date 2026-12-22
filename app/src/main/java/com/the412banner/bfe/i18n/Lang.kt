package com.the412banner.bfe.i18n

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.View
import androidx.preference.PreferenceManager
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/**
 * BFE's language: the one picked in Settings, or the phone's. The same method as Bannerlator's Lab.
 *
 * Text stays English in the code, wrapped in [L]. Each English text has a resource named after it
 * ("t_" + its CRC-32 in hex, see [keyOf]) in res/values/strings_text.xml, written by tools/i18n/strings.py from
 * the [L] calls; each language has its own res/values-xx/strings_text.xml. A text without a translation shows
 * in English.
 */
object Lang {
    private const val PREF = "language"

    /** Every language BFE has (tag, its own name); "" = the phone's language. */
    val LANGUAGES: List<Pair<String, String>> = listOf(
        "" to "",
        "en" to "English",
        "de" to "Deutsch",
        "es" to "Español",
        "fr" to "Français",
        "pt" to "Português (Brasil)",
        "ru" to "Русский",
        "zh-CN" to "简体中文",
    )

    @Volatile private var res: Resources? = null
    @Volatile private var pkg: String = ""
    @Volatile private var locale: Locale = Locale.getDefault()
    private val ids = ConcurrentHashMap<String, Int>()

    fun tag(context: Context): String = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF, "") ?: ""

    /** Reads the picked language: at app start, and when the phone's language changes. */
    fun init(context: Context) {
        val app = context.applicationContext ?: context
        pkg = app.packageName
        val t = tag(app)
        if (t.isEmpty()) {
            locale = app.resources.configuration.locales[0] ?: Locale.getDefault()
            res = app.resources
        } else {
            locale = Locale.forLanguageTag(t)
            val conf = Configuration(app.resources.configuration)
            conf.setLocale(locale)
            res = app.createConfigurationContext(conf).resources
        }
        ids.clear()
    }

    /** Picks a language ("" = the phone's) and starts BFE again in it, so lists made once at start change too. */
    fun set(activity: Activity, tag: String) {
        PreferenceManager.getDefaultSharedPreferences(activity).edit().putString(PREF, tag).commit()
        val start = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (start == null) {
            init(activity)
            activity.recreate()
            return
        }
        activity.startActivity(start)
        activity.finishAffinity()
        Handler(Looper.getMainLooper()).postDelayed({ Runtime.getRuntime().exit(0) }, 150)
    }

    /** Right-to-left languages lay the screens out from the right. */
    val isRtl: Boolean get() = TextUtils.getLayoutDirectionFromLocale(locale) == View.LAYOUT_DIRECTION_RTL

    /** The resource name of an English text. tools/i18n/strings.py makes the same names (zlib.crc32). */
    fun keyOf(english: String): String {
        val c = CRC32()
        c.update(english.toByteArray(Charsets.UTF_8))
        return "t_" + java.lang.Long.toHexString(c.value).padStart(8, '0')
    }

    @SuppressLint("DiscouragedApi")
    internal fun lookup(english: String, args: Array<out Any?>): String {
        val r = res
        val id = if (r == null) 0 else ids.getOrPut(english) { r.getIdentifier(keyOf(english), "string", pkg) }
        val text = if (r == null || id == 0) english else runCatching { r.getString(id) }.getOrDefault(english)
        if (args.isEmpty()) return text
        return runCatching { String.format(locale, text, *args) }
            .recoverCatching { String.format(Locale.US, english, *args) }
            .getOrDefault(english)
    }
}

/**
 * [english] in BFE's language, with %1$s, %2$s … where [args] go ("Removed %1$s", name); with arguments, a
 * plain percent sign is written %%. The English must be one literal: tools/i18n/strings.py collects it.
 */
fun L(english: String, vararg args: Any?): String = Lang.lookup(english, args)
