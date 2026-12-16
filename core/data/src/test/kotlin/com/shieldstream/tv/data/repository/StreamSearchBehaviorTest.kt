package com.shieldstream.tv.data.repository

import com.shieldstream.tv.data.security.TokenStore
import com.shieldstream.tv.domain.ApiService
import com.shieldstream.tv.domain.DebridService
import com.shieldstream.tv.domain.ProfileRepository
import com.shieldstream.tv.domain.SettingsRepository
import com.shieldstream.tv.domain.SourceProvider
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.Episode
import com.shieldstream.tv.model.MediaType
import com.shieldstream.tv.model.Profile
import com.shieldstream.tv.model.StreamSource
import com.shieldstream.tv.network.api.TmdbApi
import com.shieldstream.tv.network.api.TorrentioApi
import com.shieldstream.tv.network.dto.TorrentioStreamDto
import com.shieldstream.tv.network.dto.TorrentioStreamResponse
import com.shieldstream.tv.strings.Texts
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Comportamiento de los buscadores de fuentes visto desde fuera ([CatalogRepositoryImpl.getStreams]): fija lo que
 * hace hoy cada uno para poder reorganizar el código sin cambiarlo.
 */
@RunWith(RobolectricTestRunner::class)
class StreamSearchBehaviorTest {
    private val torrentio = mockk<TorrentioApi>()
    private val providers = MutableStateFlow(setOf<SourceProvider>())
    private val debrid = MutableStateFlow(DebridService.REAL_DEBRID)
    private val settings = mockk<SettingsRepository> {
        every { sourceProviders } returns providers
        every { debridService } returns debrid
        every { spanishFirst } returns MutableStateFlow(false)
    }
    private val secrets = mutableMapOf<String, String>()
    private val store = mockk<TokenStore> {
        every { getSecret(any()) } answers { secrets[firstArg<String>()] }
    }
    private val profiles = mockk<ProfileRepository> {
        every { active } returns MutableStateFlow(Profile(id = "test", name = "Test", avatar = 0))
    }
    private val texts = mockk<Texts> {
        every { get(any(), *anyVararg()) } answers { "text-${firstArg<Int>()}" }
    }
    private val repository = CatalogRepositoryImpl(
        tmdb = mockk<TmdbApi>(),
        torrentio = torrentio,
        extras = mockk<HomeExtrasSource>(),
        store = store,
        settings = settings,
        profiles = profiles,
        texts = texts,
    )

    private suspend fun search(item: CatalogItem, episode: Episode? = null): List<StreamSource> =
        repository.getStreams(item, episode).toList().last().sources

    @Test
    fun `pirate bay is not queried in direct addon mode`() = runTest {
        providers.value = setOf(SourceProvider.THEPIRATEBAY)
        assertTrue(search(show, episode).isEmpty())
        coVerify(exactly = 0) { torrentio.raw(any()) }
    }

    @Test
    fun `knaben is not queried in direct addon mode`() = runTest {
        providers.value = setOf(SourceProvider.KNABEN)
        assertTrue(search(movie).isEmpty())
        coVerify(exactly = 0) { torrentio.postJson("https://api.knaben.org/v1", any()) }
    }

    @Test
    fun `torrentio is queried but only direct results are accepted`() = runTest {
        providers.value = setOf(SourceProvider.TORRENTIO)
        coEvery { torrentio.streamsAt("https://torrentio.strem.fun/stream/movie/tt1234567.json") } returns TorrentioStreamResponse(emptyList())
        assertTrue(search(movie).isEmpty())
        coVerify(exactly = 1) { torrentio.streamsAt("https://torrentio.strem.fun/stream/movie/tt1234567.json") }
        coVerify(exactly = 0) { torrentio.streamsWithConfig(any(), any(), any()) }
    }

    @Test
    fun `torrentio direct search does not request premiumize resolution`() = runTest {
        providers.value = setOf(SourceProvider.TORRENTIO)
        debrid.value = DebridService.PREMIUMIZE
        secrets[TokenStore.keyNameFor(ApiService.PREMIUMIZE)] = "pm-key"
        coEvery { torrentio.streamsAt("https://torrentio.strem.fun/stream/movie/tt1234567.json") } returns TorrentioStreamResponse(emptyList())
        assertTrue(search(movie).isEmpty())
        coVerify(exactly = 1) { torrentio.streamsAt("https://torrentio.strem.fun/stream/movie/tt1234567.json") }
        coVerify(exactly = 0) { torrentio.streamsWithConfig(any(), any(), any()) }
    }

    @Test
    fun `comet is excluded because it requires a debrid service`() = runTest {
        providers.value = setOf(SourceProvider.COMET)
        debrid.value = DebridService.TORBOX
        secrets[TokenStore.keyNameFor(ApiService.TORBOX)] = "tb-key"

        assertTrue(search(movie).isEmpty())
    }

    private fun hash(c: Char) = c.toString().repeat(40)

    private fun String.json() = toResponseBody("application/json".toMediaType())

    private val movie = CatalogItem(
        id = "not-numeric",
        imdbId = "tt1234567",
        type = MediaType.MOVIE,
        title = "Example Movie",
        overview = "",
        posterUrl = null,
        backdropUrl = null,
        year = 2024,
        rating = null,
    )

    private val show = movie.copy(id = "not-numeric-tv", imdbId = "tt7654321", type = MediaType.TV, title = "Example Show", year = 2023)

    private val episode = Episode(
        season = 1,
        number = 2,
        title = "Episode 2",
        overview = "",
        stillUrl = null,
        runtimeMinutes = 45,
        airDate = "2023-01-08",
    )
}
