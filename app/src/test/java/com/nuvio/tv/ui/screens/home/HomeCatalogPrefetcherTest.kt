package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.catalogRowLegacyKey
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeCatalogPrefetcherTest {

    private fun addon(id: String, vararg catalogs: String) = Addon(
        id = id,
        name = id,
        version = "1",
        description = null,
        logo = null,
        baseUrl = "https://$id.example",
        catalogs = catalogs.map { CatalogDescriptor(type = ContentType.SERIES, id = it, name = it) },
        types = listOf(ContentType.SERIES),
        resources = emptyList()
    )

    private fun ids(result: List<Pair<Addon, CatalogDescriptor>>) = result.map { "${it.first.id}/${it.second.id}" }

    private val addons = listOf(addon("one", "a", "b"), addon("two", "c", "d"))

    @Test
    fun `asks for the first rows in the order of the add-ons`() {
        assertEquals(listOf("one/a", "one/b"), ids(firstHomeCatalogs(addons, emptySet(), emptySet(), 2)))
        assertEquals(listOf("one/a", "one/b", "two/c", "two/d"), ids(firstHomeCatalogs(addons, emptySet(), emptySet(), 4)))
    }

    @Test
    fun `a hidden row is not asked for, whichever way it was saved`() {
        val disabled = setOf("https://one.example_series_a_a", catalogRowLegacyKey("one", "series", "b"))
        assertEquals(listOf("two/c", "two/d"), ids(firstHomeCatalogs(addons, disabled, emptySet(), 2)))
    }

    @Test
    fun `the rows behind the big picture come too, once each`() {
        val hero = setOf(catalogRowLegacyKey("two", "series", "d"), catalogRowLegacyKey("one", "series", "a"))
        assertEquals(listOf("one/a", "one/b", "two/d"), ids(firstHomeCatalogs(addons, emptySet(), hero, 2)))
    }

    @Test
    fun `without add-ons there is nothing to ask`() {
        assertEquals(emptyList<String>(), ids(firstHomeCatalogs(emptyList(), emptySet(), emptySet(), 4)))
    }
}
