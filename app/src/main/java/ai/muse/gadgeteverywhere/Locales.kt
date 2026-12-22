package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** Text that leaves the device, such as a report, is English whatever language the screen shows. */
object Locales {
    /** [context] with English resources. Made for each use; nothing keeps it. */
    // English is values/, in every APK and split: there is no language to download.
    @SuppressLint("AppBundleLocaleChanges")
    fun english(context: Context): Context =
        context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.US) })
}
