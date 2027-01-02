package com.nuvio.tv.core.cloudstorage

import com.nuvio.tv.core.cloud.CloudLibraryCheck
import com.nuvio.tv.core.cloud.CloudLibraryFile
import com.nuvio.tv.core.cloud.CloudLibraryItem
import com.nuvio.tv.core.cloud.CloudLibraryPlaybackResult
import com.nuvio.tv.core.cloud.CloudLibraryRepository
import com.nuvio.tv.core.debrid.DebridProvider
import com.nuvio.tv.core.debrid.DebridProviderCapability
import com.nuvio.tv.core.debrid.DebridProviders
import com.nuvio.tv.core.debrid.DebridServiceCredential
import com.nuvio.tv.core.debrid.supports
import com.nuvio.tv.core.util.tr
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerPlayMethod
import com.nuvio.tv.data.mediaserver.ServerPlaybackSession
import com.nuvio.tv.data.mediaserver.ServerPlaybackTarget
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import java.lang.ref.SoftReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One thing kept in TorBox, for the page that shows all of them. */
internal data class LibraryShelf(
    val item: CloudLibraryItem,
    /** In the order of their names, with 2 before 10. */
    val files: List<CloudLibraryFile>,
    /** Its name looks like the title being watched. */
    val similar: Boolean,
    /** The file of the episode being watched, when a name says so. */
    val wanted: CloudLibraryFile?
)

/**
 * What the user keeps in TorBox (or Premiumize) as a source of its own, next to the add-ons. The
 * add-ons search the torrents they know; this one reads the user's own list and looks for the
 * episode by the names of the files, as it is done with Google Drive.
 *
 * The link is asked for when the file is chosen, so none is saved.
 */
@Singleton
class DebridLibraryStreams internal constructor(
    private val library: CloudLibraryRepository,
    private val request: suspend (type: String, videoId: String, season: Int?, episode: Int?) -> CloudMatchRequest?,
    settings: Flow<DebridSettings>,
    scope: CoroutineScope,
    private val nowMs: () -> Long
) {
    @Inject
    constructor(library: CloudLibraryRepository, cloudStreams: CloudStreams, settings: DebridSettingsDataStore) : this(
        library = library,
        request = cloudStreams::request,
        settings = settings.settings,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        nowMs = System::currentTimeMillis
    )

    private class Kept(val items: List<CloudLibraryItem>, val readAtMs: Long)

    private class Chosen(val item: CloudLibraryItem, val file: CloudLibraryFile)

    @Volatile private var accounts: List<DebridServiceCredential> = emptyList()

    /** Let go when the memory is needed: it is read again. */
    @Volatile private var kept: SoftReference<Kept>? = null
    private val reading = Mutex()
    private val recent = object : LinkedHashMap<String, Chosen>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Chosen>): Boolean = size > RECENT_FILES
    }

    init {
        scope.launch {
            settings.map(::accountsOf).distinctUntilChanged().collect { now ->
                accounts = now
                // Another account, or another profile's: its list is another one.
                kept = null
            }
        }
    }

    val isConnected: Boolean get() = accounts.isNotEmpty()

    /** "Mi TorBox", for the button and for the group of sources. */
    fun label(): String = accounts.firstOrNull()?.provider?.let(::labelOf) ?: labelOf(DebridProviders.Torbox)

    internal fun sources(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        fresh: Boolean = false,
        settings: DebridSettings? = null
    ): List<ServerStreamSource> {
        if (ServerItemRef.isServerId(videoId)) return emptyList()
        return (settings?.let(::accountsOf) ?: accounts).map { account ->
            // First in the list: the user put it there to watch it.
            ServerStreamSource(name = labelOf(account.provider), preferred = true) {
                streams(account.provider, type, videoId, season, episode, fresh)
            }
        }
    }

    private suspend fun streams(
        provider: DebridProvider,
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        fresh: Boolean
    ): List<Stream> = coroutineScope {
        val asked = async { request(type, videoId, season, episode) }
        val items = items(fresh).filter { it.providerId == provider.id && it.ready && it.playableFiles.isNotEmpty() }
        if (items.isEmpty()) {
            asked.cancel()
            return@coroutineScope emptyList()
        }
        val wanted = asked.await() ?: return@coroutineScope emptyList()
        withContext(Dispatchers.Default) { find(items, wanted).map { it.toStream(provider, wanted) } }
    }

    /** Everything kept there, what looks like this title first and then the newest. */
    internal suspend fun browse(type: String, videoId: String, season: Int?, episode: Int?): List<LibraryShelf> = coroutineScope {
        val asked = async { withTimeoutOrNull(TITLE_WAIT_MS) { request(type, videoId, season, episode) } }
        val items = items(fresh = true).filter { it.ready && it.playableFiles.isNotEmpty() }
        if (items.isEmpty()) {
            asked.cancel()
            return@coroutineScope emptyList()
        }
        val wanted = asked.await()
        withContext(Dispatchers.Default) { shelves(items, wanted) }
    }

    /** Why the list came out empty: which account it is and what TorBox answered. */
    internal suspend fun check(): CloudLibraryCheck? = library.check()

    /** The source that plays [file] as what is being watched. */
    internal fun streamOf(item: CloudLibraryItem, file: CloudLibraryFile): Stream {
        remember(item, file)
        val name = labelOf(DebridProviders.byId(item.providerId) ?: DebridProviders.Torbox)
        return stream(item, file, name = file.name.substringAfterLast('/'), details = null, label = name, guessed = false)
    }

    fun isLibraryTarget(target: ServerPlaybackTarget?): Boolean =
        target?.item?.connectionId?.startsWith(CONNECTION_PREFIX) == true

    /** Asks for the link of the chosen file. It is a plain web link, played like an add-on's. */
    internal suspend fun prepare(target: ServerPlaybackTarget): ServerPlaybackSession {
        val key = target.item.itemId
        val chosen = synchronized(recent) { recent[key] }
            ?: items(fresh = false).firstNotNullOfOrNull { item ->
                item.playableFiles.firstOrNull { keyOf(item, it) == key }?.let { Chosen(item, it) }
            }
            ?: throw ServerException(ServerFailure.NOT_FOUND)
        return when (val result = library.resolvePlayback(chosen.item, chosen.file)) {
            is CloudLibraryPlaybackResult.Success -> ServerPlaybackSession(
                target = target,
                mediaSourceId = key,
                url = result.url,
                headers = emptyMap(),
                subtitles = emptyList(),
                playSessionId = null,
                playMethod = ServerPlayMethod.DIRECT_PLAY
            )
            CloudLibraryPlaybackResult.MissingCredentials -> throw ServerException(ServerFailure.AUTH_REQUIRED)
            CloudLibraryPlaybackResult.NotPlayable -> throw ServerException(ServerFailure.UNSUPPORTED)
            is CloudLibraryPlaybackResult.Failed -> throw ServerException(ServerFailure.FAILED)
        }
    }

    private suspend fun items(fresh: Boolean): List<CloudLibraryItem> {
        reading.withLock {
            val have = kept?.get()
            val age = have?.let { nowMs() - it.readAtMs }
            // Whoever waited for a reading that just ended uses it, also when a fresh one was asked for.
            if (have != null && age != null && age in 0 until (if (fresh) JUST_READ_MS else FRESH_MS)) return have.items
            val readFor = accounts
            val state = library.refresh()
            if (state.items.isEmpty() && state.providers.any { it.errorMessage != null }) {
                return have?.items ?: throw ServerException(ServerFailure.UNREACHABLE)
            }
            if (readFor === accounts) kept = SoftReference(Kept(state.items, nowMs()))
            return state.items
        }
    }

    private fun LibraryMatch.toStream(provider: DebridProvider, request: CloudMatchRequest): Stream {
        remember(item, file)
        val lines = cloudCardLines(match, request, emptyList())
        val details = if (guessed) {
            lines.details.dropLast(1) + if (request.isSeries && match.release.episode == null) {
                tr("Sin número de episodio: revisa que sea este", "No episode number: check that it is this one")
            } else {
                tr("Nombre parecido: revisa que sea este", "Similar name: check that it is this one")
            }
        } else {
            lines.details
        }
        return stream(
            item = item,
            file = file,
            name = lines.headline.ifBlank { file.name },
            details = details.joinToString("\n"),
            label = labelOf(provider),
            guessed = guessed
        )
    }

    private fun stream(
        item: CloudLibraryItem,
        file: CloudLibraryFile,
        name: String,
        details: String?,
        label: String,
        guessed: Boolean
    ) = Stream(
        name = name,
        title = null,
        description = details,
        url = null,
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = StreamBehaviorHints(
            notWebReady = null,
            // The next episode goes on with the same torrent.
            bingeGroup = "library:${item.stableKey}",
            countryWhitelist = null,
            proxyHeaders = null,
            videoSize = file.sizeBytes?.takeIf { it > 0 },
            filename = file.name.substringAfterLast('/')
        ),
        addonName = label,
        addonLogo = null,
        serverTarget = ServerPlaybackTarget(
            item = ServerItemRef("$CONNECTION_PREFIX${item.providerId}", keyOf(item, file)),
            mediaSourceId = null,
            guessed = guessed
        )
    )

    private fun remember(item: CloudLibraryItem, file: CloudLibraryFile) {
        synchronized(recent) { recent[keyOf(item, file)] = Chosen(item.copy(files = emptyList()), file) }
    }

    private fun accountsOf(settings: DebridSettings): List<DebridServiceCredential> =
        if (!settings.cloudLibraryEnabled) {
            emptyList()
        } else {
            DebridProviders.configuredServices(settings).filter { it.provider.supports(DebridProviderCapability.CloudLibrary) }
        }

    private fun labelOf(provider: DebridProvider): String {
        val name = if (provider.id == DebridProviders.TORBOX_ID) "TorBox" else provider.displayName
        return tr("Mi $name", "My $name")
    }

    internal class LibraryMatch(
        val item: CloudLibraryItem,
        val file: CloudLibraryFile,
        val match: CloudMatch,
        val guessed: Boolean
    )

    internal companion object {
        /** No ':' in it: [ServerItemRef.parse] splits at the first one. */
        const val CONNECTION_PREFIX = "library-"
        private const val FRESH_MS = 60_000L
        private const val JUST_READ_MS = 3_000L
        private const val TITLE_WAIT_MS = 5_000L
        private const val RECENT_FILES = 96
        private const val MAX_RESULTS = 24

        fun keyOf(item: CloudLibraryItem, file: CloudLibraryFile): String = "${item.stableKey}/${file.stableKey}"

        /** The files that are the movie or the episode; the ones with a similar name only when there are none. */
        fun find(items: List<CloudLibraryItem>, request: CloudMatchRequest): List<LibraryMatch> {
            val sources = HashMap<String, Chosen>()
            val files = items.flatMap { item ->
                val folder = folderOf(item)
                item.playableFiles.map { file ->
                    cloudFile(item, file, folder).also { sources[it.id] = Chosen(item, file) }
                }
            }
            val exact = CloudMatcher.match(files, request)
            return exact
                .ifEmpty { CloudMatcher.match(files, request, similarTitles = true) }
                .ifEmpty { wholeInOneVideo(items, files, request) }
                .take(MAX_RESULTS)
                .mapNotNull { match ->
                    sources[match.file.id]?.let { LibraryMatch(it.item, it.file, match, guessed = exact.isEmpty()) }
                }
        }

        /** `Hanamonogatari.mkv`, alone in its torrent: a short series or an OVA in one video, without any number. */
        private fun wholeInOneVideo(items: List<CloudLibraryItem>, files: List<CloudFile>, request: CloudMatchRequest): List<CloudMatch> {
            if (!request.isSeries) return emptyList()
            val alone = items.mapNotNullTo(HashSet()) { item -> item.playableFiles.singleOrNull()?.let { keyOf(item, it) } }
            val asOne = request.copy(
                isSeries = false,
                aliases = request.aliases.filter { it.seasonHint == null || it.seasonHint == request.season }
            )
            return CloudMatcher.match(files.filter { it.id in alone }, asOne)
                .filter { !it.release.isSpecial || request.season == 0 }
        }

        fun shelves(items: List<CloudLibraryItem>, request: CloudMatchRequest?): List<LibraryShelf> {
            val aliases = request?.aliases.orEmpty().mapNotNull { it.title.titleKey() }
            val found = request?.let { find(items, it) }.orEmpty().groupBy({ it.item.stableKey }, { it.file })
            return items.map { item ->
                val files = item.playableFiles.sortedBy { it.name.withPaddedNumbers() }
                val matches = found[item.stableKey]
                val name = CloudReleaseParser.parse(folderOf(item)).title.titleKey()
                LibraryShelf(
                    item = item,
                    files = files,
                    similar = matches != null || (name != null && aliases.any { it.sharesHalfWith(name) }),
                    wanted = matches?.firstOrNull()
                )
            }.sortedWith(
                compareByDescending<LibraryShelf> { it.wanted != null }
                    .thenByDescending { it.similar }
                    .thenByDescending { it.item.id.toLongOrNull() ?: 0L }
            )
        }

        private fun cloudFile(item: CloudLibraryItem, file: CloudLibraryFile, folder: String): CloudFile {
            val name = file.name.substringAfterLast('/')
            // TorBox repeats the torrent's name as the first folder of each file.
            val inner = file.folder?.split('/').orEmpty().filter { it.isNotBlank() && it != item.name }
            val parent = (listOf(folder) + inner).joinToString("/") { it.trim('/') }
            return CloudFile(
                id = keyOf(item, file),
                path = "$parent/$name",
                name = name,
                sizeBytes = file.sizeBytes ?: 0L,
                modifiedEpochSec = 0L,
                parentPath = parent,
                mimeType = file.mimeType
            )
        }

        private fun folderOf(item: CloudLibraryItem): String = CloudReleaseParser.wholeShowFolder(item.name)

        private val NUMBER = Regex("""\d+""")

        private fun String.withPaddedNumbers(): String = lowercase().replace(NUMBER) { it.value.padStart(8, '0') }

        private fun TitleKey.sharesHalfWith(other: TitleKey): Boolean {
            val words = tokens.filter { it.length > 2 }.ifEmpty { return compact == other.compact }
            return words.count { it in other.tokens } * 2 >= words.size
        }
    }
}
