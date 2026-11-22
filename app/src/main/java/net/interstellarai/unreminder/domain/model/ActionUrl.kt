package net.interstellarai.unreminder.domain.model

import java.net.URI
import java.net.URISyntaxException

/**
 * The only link a variant may carry is the YouTube search the worker's prompt asks for. It is
 * checked again here, not only in the worker, because a stored row can predate the worker's
 * check, and the app opens the link in one tap.
 */
fun isYouTubeSearchUrl(url: String): Boolean {
    val uri = try {
        URI(url)
    } catch (e: URISyntaxException) {
        return false
    }
    return uri.scheme == "https" &&
        uri.rawAuthority == "www.youtube.com" &&
        uri.path == "/results" &&
        uri.rawQuery.orEmpty().split('&').any { param ->
            param.startsWith("search_query=") && param.length > "search_query=".length
        }
}
