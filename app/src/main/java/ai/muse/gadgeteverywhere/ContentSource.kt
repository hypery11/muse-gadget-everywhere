package ai.muse.gadgeteverywhere

import android.content.Context
import android.net.Uri

/** Which URIs another app may hand us to read. */
object ContentSource {
    /** Only content:// from another app: file:// and this app's own providers would expose its private files. */
    fun isSafe(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        val authority = uri.authority?.takeIf { it.isNotEmpty() && '@' !in it } ?: return false
        val owner = try { context.packageManager.resolveContentProvider(authority, 0)?.packageName } catch (_: Exception) { null }
        return owner != null && owner != context.packageName
    }
}
