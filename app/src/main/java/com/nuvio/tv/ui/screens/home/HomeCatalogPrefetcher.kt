package com.nuvio.tv.ui.screens.home

import android.util.Log
import com.nuvio.tv.core.device.DeviceMemoryTier
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.catalogRowLegacyKey
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.model.skipStep
import com.nuvio.tv.domain.model.supportsExtra
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.CatalogRepository
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How many rows Home asks for before anything is scrolled; also what is asked ahead of it. */
internal fun eagerHomeCatalogCount(): Int = if (DeviceMemoryTier.isLowRam) 2 else 4

/** The rows Home will ask for first: its own top ones and the ones that feed the big picture. */
internal fun firstHomeCatalogs(
    addons: List<Addon>,
    disabledKeys: Set<String>,
    heroKeys: Set<String>,
    count: Int
): List<Pair<Addon, CatalogDescriptor>> {
    fun key(addon: Addon, catalog: CatalogDescriptor) = catalogRowLegacyKey(addon.id, catalog.apiType, catalog.id)
    fun isDisabled(addon: Addon, catalog: CatalogDescriptor) =
        "${addon.baseUrl}_${catalog.apiType.trim().lowercase()}_${catalog.id}_${catalog.name}" in disabledKeys ||
            key(addon, catalog) in disabledKeys

    val all = addons.flatMap { addon -> addon.catalogs.map { addon to it } }
    val home = all.filter { (addon, catalog) -> catalog.shouldShowOnHome() && !isDisabled(addon, catalog) }
    val hero = all.filter { (addon, catalog) -> key(addon, catalog) in heroKeys && !catalog.isSearchOnlyCatalog() }
    return (home.take(count) + hero).distinctBy { (addon, catalog) -> addon.baseUrl to key(addon, catalog) }
}

/**
 * Asks for Home's first rows the moment the app opens, while the profile and the screen are still being
 * prepared. [CatalogRepository] joins equal requests and keeps the answer for a few minutes, so Home finds
 * them on their way or already here. Idea from hackerslash/NuvioTV-Lite (GPL-3.0).
 */
@Singleton
class HomeCatalogPrefetcher @Inject constructor(
    private val profileManager: ProfileManager,
    private val addonRepository: AddonRepository,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val catalogRepository: CatalogRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    /** Once per run of the app: later visits to Home have their rows already. */
    fun startIfNeeded() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            try {
                prefetch()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "First rows were not asked ahead: ${error.javaClass.simpleName}")
            }
        }
    }

    internal suspend fun prefetch() {
        val catalogs = withTimeoutOrNull(WAIT_MS) {
            profileManager.activeProfileReady.first { it }
            val addons = addonRepository.getInstalledAddons()
                .first { installed -> installed.enabledAddons().any { it.catalogs.isNotEmpty() } }
                .enabledAddons()
            firstHomeCatalogs(
                addons = addons,
                disabledKeys = layoutPreferenceDataStore.disabledHomeCatalogKeys.first().toSet(),
                heroKeys = layoutPreferenceDataStore.heroCatalogSelections.first().toSet(),
                count = eagerHomeCatalogCount()
            )
        } ?: return
        catalogs.forEach { (addon, catalog) ->
            scope.launch {
                catalogRepository.getCatalog(
                    addonBaseUrl = addon.baseUrl,
                    addonId = addon.id,
                    addonName = addon.displayName,
                    catalogId = catalog.id,
                    catalogName = catalog.name,
                    type = catalog.apiType,
                    skip = 0,
                    skipStep = catalog.skipStep(),
                    supportsSkip = catalog.supportsExtra("skip")
                ).collect()
            }
        }
    }

    private companion object {
        const val TAG = "HomeCatalogPrefetcher"
        // Past this Home is asking for them itself.
        const val WAIT_MS = 6_000L
    }
}
