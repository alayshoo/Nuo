package com.alayshoo.nuo.server

/** This device was signed out of the server, or its copy was put away, while something was under way. */
internal class SignedOut : Exception()

/** What went wrong with the calendar, the notes or the server itself, in words for the user. */
internal fun describeProblem(e: Throwable): String = when (e) {
    is OtherServer -> "What answered isn't the server this device was paired with, so nothing was sent to it. Check that Tailscale is on. If you set the server up anew, or its tls_key.der was lost, pair this device with it again."
    is ServerTooOld -> "Your server has no post-quantum encryption yet. Update it to the latest version, then try again."
    is Unreachable -> "Couldn't reach the server. Check the address, and that Tailscale is on."
    is ServerError -> when (e.code) {
        "invalid_calendar" -> e.detail?.replaceFirstChar { it.uppercase() } ?: "The server didn't accept that."
        "calendar_read_only" -> "That calendar comes from a link, so it can't be changed here."
        "calendar_not_found" -> "That isn't on the server any more."
        "invalid_note" -> e.detail?.replaceFirstChar { it.uppercase() } ?: "The server didn't accept that."
        "invalid_parcel", "parcels_away" -> e.detail?.replaceFirstChar { it.uppercase() } ?: "The server couldn't look that up."
        "invalid_document" -> e.detail?.replaceFirstChar { it.uppercase() } ?: "The server didn't accept that."
        "document_not_found" -> "That doc isn't on the server any more."
        "note_not_found" -> "That note isn't on the server any more."
        "secure_only" -> "The server takes encrypted connections only. Update this app; behind a proxy of your own, set plain_http = true on the server."
        "locked" -> "The server is locked."
        // No error code: the server has no such route, so it's older than the app.
        // A computer asking a server from before computers had chats.
        "http_404", "phone_only" -> "Your server doesn't have this yet. Update it to the latest version, then try again."
        else -> "The server answered ${e.status} (${e.code}${e.detail?.let { ": $it" } ?: ""})."
    }
    else -> e.message ?: "Something went wrong."
}

/** How calls to the server at [address] are encrypted, in words for the settings; [key] is its key, if it's known. */
internal fun encryption(address: String, key: String?): String = when {
    address.startsWith("https://") -> "Your own https"
    key != null -> "Post-quantum, key ${key.take(16).chunked(4).joinToString(" ")}"
    else -> "Tailscale's only, until the server is updated"
}
