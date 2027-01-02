package com.nuvio.tv.core.cloud

import com.nuvio.tv.core.debrid.DebridProviders
import com.nuvio.tv.core.util.normalizeForMatching
import com.nuvio.tv.data.remote.api.TorboxApi
import com.nuvio.tv.data.remote.dto.TorboxCloudFileDto
import com.nuvio.tv.data.remote.dto.TorboxCloudItemDto
import com.nuvio.tv.data.remote.dto.TorboxEnvelopeDto
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.Response

@Singleton
class TorboxCloudLibraryProviderApi @Inject constructor(
    private val api: TorboxApi
) : CloudLibraryProviderApi {
    override val provider = DebridProviders.Torbox

    /** One that fails does not hide the others, and they do not hide it when they have nothing. */
    override suspend fun listItems(apiKey: String): Result<List<CloudLibraryItem>> {
        val lists = readLists(apiKey).map { it.second }
        val items = lists.flatMap { it.getOrNull().orEmpty() }
        if (items.isNotEmpty()) return Result.success(items)
        // A list that the plan of the account does not include (403) has nothing, it did not fail.
        val failure = lists.mapNotNull { it.exceptionOrNull() }.firstOrNull { (it as? CloudListException)?.code != NOT_IN_PLAN }
        return when {
            failure != null -> Result.failure(failure)
            lists.any { it.isSuccess } -> Result.success(emptyList())
            else -> lists.first()
        }
    }

    override suspend fun check(apiKey: String): CloudLibraryCheck = coroutineScope {
        val account = async {
            try {
                api.getUser("Bearer $apiKey").body()?.string()?.let { body ->
                    Json.parseToJsonElement(body).jsonObject["data"]?.jsonObject?.get("email")?.jsonPrimitive?.contentOrNull
                }?.let(::hiddenEmail)
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                null
            }
        }
        val lists = readLists(apiKey).map { (type, answer) ->
            answer.fold(
                onSuccess = { items ->
                    CloudLibraryCheckList(type, total = items.size, ready = items.count { it.ready && it.playableFiles.isNotEmpty() })
                },
                onFailure = { error ->
                    CloudLibraryCheckList(type, error = (error as? CloudListException)?.message ?: error.javaClass.simpleName)
                }
            )
        }
        CloudLibraryCheck(account.await(), lists)
    }

    /** The three lists at the same time. */
    private suspend fun readLists(apiKey: String): List<Pair<CloudLibraryItemType, Result<List<CloudLibraryItem>>>> = coroutineScope {
        val authorization = "Bearer $apiKey"
        listOf(CloudLibraryItemType.Torrent, CloudLibraryItemType.WebDownload, CloudLibraryItemType.Usenet).map { type ->
            async {
                type to listOrError {
                    when (type) {
                        CloudLibraryItemType.WebDownload -> api.listCloudWebDownloads(authorization)
                        CloudLibraryItemType.Usenet -> api.listCloudUsenet(authorization)
                        else -> api.listCloudTorrents(authorization)
                    }.itemsOrThrow(type)
                }
            }
        }.awaitAll()
    }

    private suspend fun listOrError(read: suspend () -> List<CloudLibraryItem>): Result<List<CloudLibraryItem>> =
        try {
            Result.success(read())
        } catch (stop: CancellationException) {
            throw stop
        } catch (error: Exception) {
            Result.failure(error)
        }

    override suspend fun resolvePlayback(
        apiKey: String,
        item: CloudLibraryItem,
        file: CloudLibraryFile
    ): CloudLibraryPlaybackResult {
        if (!file.playable) return CloudLibraryPlaybackResult.NotPlayable

        return try {
            val authorization = "Bearer $apiKey"
            val response = when (item.type) {
                CloudLibraryItemType.Torrent -> api.requestCloudTorrentDownloadLink(
                    authorization = authorization,
                    token = apiKey,
                    torrentId = item.id,
                    fileId = file.id
                )
                CloudLibraryItemType.Usenet -> api.requestCloudUsenetDownloadLink(
                    authorization = authorization,
                    token = apiKey,
                    usenetId = item.id,
                    fileId = file.id
                )
                CloudLibraryItemType.WebDownload -> api.requestCloudWebDownloadLink(
                    authorization = authorization,
                    token = apiKey,
                    webId = item.id,
                    fileId = file.id
                )
                CloudLibraryItemType.File -> return CloudLibraryPlaybackResult.Failed()
            }
            if (!response.isSuccessful || response.body()?.success == false) {
                return CloudLibraryPlaybackResult.Failed(response.body()?.detail ?: response.body()?.error)
            }
            val url = response.body()?.data?.takeIf { it.isNotBlank() }
                ?: return CloudLibraryPlaybackResult.Failed()
            CloudLibraryPlaybackResult.Success(
                url = url,
                filename = file.name.takeIf { it.isNotBlank() },
                videoSizeBytes = file.sizeBytes
            )
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            CloudLibraryPlaybackResult.Failed(error.message)
        }
    }

    private fun Response<TorboxEnvelopeDto<List<TorboxCloudItemDto>>>.itemsOrThrow(
        type: CloudLibraryItemType
    ): List<CloudLibraryItem> {
        if (!isSuccessful || body()?.success == false) {
            throw CloudListException(code(), body()?.detail ?: body()?.error ?: errorBody()?.string()?.let(::detailOf))
        }
        return body()?.data.orEmpty().mapNotNull { dto ->
            dto.toCloudLibraryItem(
                providerId = provider.id,
                providerName = provider.displayName,
                type = type
            )
        }
    }
}

private const val NOT_IN_PLAN = 403

/** TorBox explains every refusal in `detail`, written for the user. */
private fun detailOf(body: String): String? = runCatching {
    val answer = Json.parseToJsonElement(body).jsonObject
    (answer["detail"]?.jsonPrimitive?.contentOrNull ?: answer["error"]?.jsonPrimitive?.contentOrNull)?.takeIf { it.isNotBlank() }
}.getOrNull()

fun TorboxCloudItemDto.toCloudLibraryItem(
    providerId: String,
    providerName: String,
    type: CloudLibraryItemType
): CloudLibraryItem? {
    val itemId = id.scalarString()
        ?: hash?.trim()?.takeIf { it.isNotBlank() }
        ?: return null
    val itemName = name?.trim()?.takeIf { it.isNotBlank() } ?: itemId
    val mappedFiles = files.orEmpty().mapNotNull { file ->
        file.toCloudLibraryFile(parentName = itemName)
    }
    val filesSize = mappedFiles
        .mapNotNull { it.sizeBytes }
        .takeIf { it.isNotEmpty() }
        ?.sum()
    return CloudLibraryItem(
        providerId = providerId,
        providerName = providerName,
        id = itemId,
        type = type,
        name = itemName,
        status = listOf(status, downloadState, state).firstNonBlank(),
        sizeBytes = size ?: totalSize ?: filesSize,
        progressFraction = listOfNotNull(progress, downloadProgress).firstOrNull()?.toProgressFraction(),
        files = mappedFiles,
        ready = downloadFinished != false && downloadPresent != false
    )
}

fun TorboxCloudFileDto.toCloudLibraryFile(parentName: String? = null): CloudLibraryFile? {
    val name = bestCloudFileName(parentName = parentName) ?: return null
    val fileId = id.scalarString()
    val mime = listOf(mimeType, mimeTypeAlt).firstNonBlank()
    return CloudLibraryFile(
        id = fileId,
        name = name,
        sizeBytes = size,
        mimeType = mime,
        playable = fileId != null && isPlayableCloudFile(name = name, mimeType = mime),
        folder = this.name?.replace('\\', '/')?.trim('/')?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() }
    )
}

private fun TorboxCloudFileDto.bestCloudFileName(parentName: String?): String? {
    val rawName = name?.trim()?.takeIf { it.isNotBlank() }
    val short = shortName?.trim()?.takeIf { it.isNotBlank() }
    val pathName = absolutePath
        ?.trim()
        ?.pathBasename()
        ?.takeIf { it.isNotBlank() }
    val parent = parentName?.trim()?.takeIf { it.isNotBlank() }
    val rawNameIsPath = rawName?.isPathLike() == true
    val rawNameBasename = rawName
        ?.takeIf { rawNameIsPath }
        ?.pathBasename()
        ?.takeIf { it.isNotBlank() }
    val candidates = listOf(
        short,
        rawNameBasename,
        rawName?.takeUnless { rawNameIsPath },
        pathName,
        rawName,
        absolutePath?.trim()?.takeIf { it.isNotBlank() }
    )
    return candidates.firstOrNull { candidate ->
        candidate?.isUsableCloudFileName(parentName = parent, pathName = pathName) == true
    } ?: candidates.firstNonBlank()
}

fun torboxRequestIdParameterName(type: CloudLibraryItemType): String =
    when (type) {
        CloudLibraryItemType.Torrent -> "torrent_id"
        CloudLibraryItemType.Usenet -> "usenet_id"
        CloudLibraryItemType.WebDownload -> "web_id"
        CloudLibraryItemType.File -> "file_id"
    }

private fun List<String?>.firstNonBlank(): String? =
    firstOrNull { !it.isNullOrBlank() }?.trim()

private fun String.sameDisplayName(other: String?): Boolean {
    val normalized = normalizeDisplayName()
    return normalized.isNotBlank() && normalized == other?.normalizeDisplayName()
}

private fun String.isUsableCloudFileName(parentName: String?, pathName: String?): Boolean {
    if (isBlank() || sameDisplayName(parentName)) return false
    val pathNameWithoutExtension = pathName?.substringBeforeLast('.', pathName)
    if (!contains('.') && sameDisplayName(pathNameWithoutExtension)) return false
    return true
}

private fun String.isPathLike(): Boolean =
    contains('/') || contains('\\')

private fun String.pathBasename(): String =
    substringAfterLast('/').substringAfterLast('\\')

private fun String.normalizeDisplayName(): String =
    trim()
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .substringBeforeLast('.', this)
        .normalizeForMatching()

private fun Any?.scalarString(): String? =
    when (this) {
        is String -> trim().takeIf { it.isNotBlank() }
        is Int -> toString()
        is Long -> toString()
        is Float -> toLong().takeIf { toDouble() == it.toDouble() }?.toString() ?: toString()
        is Double -> toLong().takeIf { this == it.toDouble() }?.toString() ?: toString()
        is Number -> toString()
        is Boolean -> toString()
        else -> null
    }

private fun Double.toProgressFraction(): Float {
    val normalized = if (this > 1.0) this / 100.0 else this
    return normalized.toFloat().coerceIn(0f, 1f)
}

private fun isPlayableCloudFile(name: String, mimeType: String?): Boolean {
    val normalizedMime = mimeType?.lowercase().orEmpty()
    if (normalizedMime.startsWith("video/")) return true
    val extension = name.substringAfterLast('.', missingDelimiterValue = "")
        .lowercase()
    return extension in playableVideoExtensions
}

private val playableVideoExtensions = setOf(
    "3g2",
    "3gp",
    "avi",
    "divx",
    "flv",
    "m2ts",
    "m4v",
    "mkv",
    "mov",
    "mp4",
    "mpeg",
    "mpg",
    "mts",
    "ogm",
    "ogv",
    "ts",
    "webm",
    "wmv"
)
