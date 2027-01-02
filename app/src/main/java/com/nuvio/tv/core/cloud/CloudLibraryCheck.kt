package com.nuvio.tv.core.cloud

/** What the service answered, list by list: shown when nothing came out of an account that should have videos. */
data class CloudLibraryCheck(
    /** The e-mail of the connected account, mostly hidden: enough to see that it is another one. */
    val account: String?,
    val lists: List<CloudLibraryCheckList>
) {
    /** Every list was read and none has anything: most likely the files are in another account. */
    val nothingKept: Boolean get() = lists.all { it.error == null && it.total == 0 }
}

data class CloudLibraryCheckList(
    val type: CloudLibraryItemType,
    val total: Int = 0,
    /** Finished and with a video inside. */
    val ready: Int = 0,
    val error: String? = null
)

/** A list the service did not give, with its HTTP code. */
internal class CloudListException(val code: Int, message: String?) : IllegalStateException(message ?: "HTTP $code")

/** `dar•••@example.com`. */
internal fun hiddenEmail(email: String): String? {
    val at = email.lastIndexOf('@')
    if (at < 1) return null
    return email.take(minOf(3, (at + 1) / 2)) + "•••" + email.substring(at)
}
