package us.sdisk.originchats

import android.content.Context
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent

/**
 * Rotur's web login expects a `return_to` URL to redirect back to after auth.
 * On the web that's your page URL; on Android we register the `originchats://auth`
 * scheme (see AndroidManifest intent-filter) and Rotur will hand the token back
 * to that via a deep link into MainActivity.onNewIntent().
 */
object AuthHelper {
    private const val RETURN_SCHEME = "originchats://auth"

    fun launchLogin(context: Context, roturBase: String = "https://rotur.dev") {
        val authUrl = Uri.parse("$roturBase/auth")
            .buildUpon()
            .appendQueryParameter("return_to", RETURN_SCHEME)
            .build()

        CustomTabsIntent.Builder()
            .build()
            .launchUrl(context, authUrl)
    }

    /** Call from onNewIntent/onCreate with the incoming intent's data. Returns the token, if present. */
    fun extractToken(uri: Uri?): String? {
        if (uri == null || uri.scheme != "originchats" || uri.host != "auth") return null
        return uri.getQueryParameter("token")
    }
}
