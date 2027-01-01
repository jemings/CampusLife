package campuslife.android.github

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/**
 * What GitHub sends the browser back with, for the attempt of that [state]. Anybody can send the app such an address, so this is
 * read here alone, and says nothing of whose it is: the attempt does.
 */
sealed interface ComingBack {
    val state: String

    class Approved(override val state: String, val code: String) : ComingBack {
        override fun toString(): String = "Approved"
    }

    /** [error] is GitHub's word for why not, as `access_denied`. */
    class Refused(override val state: String, val error: String) : ComingBack

    companion object {
        /** Where the GitHub App sends the browser back to, as it is registered. */
        const val ADDRESS = "campuslife://github"

        /**
         * Null for everything that is no answer to an approval the app asked for: another address, one that says a thing twice,
         * one with no state, and what comes after an installation, whose code was not asked for with our PKCE challenge.
         */
        fun of(text: String): ComingBack? {
            if (text.length > LONGEST) return null
            val uri = try {
                URI(text)
            } catch (_: URISyntaxException) {
                return null
            }
            if (uri.scheme != "campuslife" || uri.rawAuthority != "github" || uri.rawPath !in setOf("", "/") || uri.rawFragment != null) return null
            val given = (uri.rawQuery ?: return null).split("&").map { it.substringBefore("=") to it.substringAfter("=", "") }
            val said = given.toMap()
            if (said.size != given.size || AFTER_INSTALLING.any(said::containsKey)) return null
            val state = said["state"]?.takeIf(PLAIN::matches) ?: return null
            val code = said["code"]
            val error = said["error"]
            return when {
                code != null && error == null && PLAIN.matches(code) -> Approved(state, code)
                error != null && code == null -> Refused(state, decoded(error) ?: return null)
                else -> null
            }
        }

        private fun decoded(text: String): String? = try {
            URLDecoder.decode(text, "UTF-8")
        } catch (_: IllegalArgumentException) {
            null
        }

        private const val LONGEST = 4096
        private val PLAIN = Regex("[A-Za-z0-9._~-]{1,256}")
        private val AFTER_INSTALLING = setOf("installation_id", "setup_action")
    }
}
