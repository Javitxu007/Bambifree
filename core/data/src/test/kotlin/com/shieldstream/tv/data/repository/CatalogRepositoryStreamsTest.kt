package com.shieldstream.tv.data.repository

import com.shieldstream.tv.data.security.TokenStore
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.shieldstream.tv.data.library.AuthorizedLibrary
import com.shieldstream.tv.data.library.LibraryChange
import org.junit.Before
import com.shieldstream.tv.domain.ApiService
import com.shieldstream.tv.domain.DebridService
import com.shieldstream.tv.domain.ProfileRepository
import com.shieldstream.tv.domain.SettingsRepository
import com.shieldstream.tv.domain.SourceProvider
import com.shieldstream.tv.model.CatalogItem
import com.shieldstream.tv.model.MediaType
import com.shieldstream.tv.model.Profile
import com.shieldstream.tv.network.api.TmdbApi
import com.shieldstream.tv.network.api.TorrentioApi
import com.shieldstream.tv.strings.Texts
import io.mockk.coVerify
import io.mockk.coEvery
import com.shieldstream.tv.model.AuthorizedTorrentSources
import com.shieldstream.tv.network.dto.TorrentioStreamDto
import com.shieldstream.tv.network.dto.TorrentioStreamResponse
import org.junit.Assert.assertEquals
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.shieldstream.tv.model.Episode
import org.junit.Assert.assertFalse
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CatalogRepositoryStreamsTest {
    private val torrentio = mockk<TorrentioApi>()
    private val tmdb = mockk<TmdbApi>()
    private val settings = mockk<SettingsRepository> {
        every { sourceProviders } returns MutableStateFlow(setOf(SourceProvider.KNABEN))
        every { debridService } returns MutableStateFlow(DebridService.ALLDEBRID)
        every { spanishFirst } returns MutableStateFlow(false)
        every { disabledAddonIds } returns MutableStateFlow(emptySet())
        every { openMoviesEnabled } returns MutableStateFlow(true)
    }
    private val store = mockk<TokenStore> {
        every { getSecret(any()) } returns null
    }
    private val profiles = mockk<ProfileRepository> {
        every { active } returns MutableStateFlow(Profile(id = "test", name = "Test", avatar = 0))
    }
    private val texts = mockk<Texts> {
        every { get(any(), *anyVararg()) } answers { "text-${firstArg<Int>()}" }
    }
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val library = AuthorizedLibrary(context)

    @Before fun clearLibrary() {
        context.getSharedPreferences("bichu_authorized_library", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private val repository = CatalogRepositoryImpl(
        tmdb = tmdb,
        torrentio = torrentio,
        extras = mockk<HomeExtrasSource>(),
        store = store,
        settings = settings,
        profiles = profiles,
        texts = texts,
        authorizedLibrary = library,
    )

    @Test
    fun `disabled legacy torrent indexer is not queried in direct addon mode`() = runTest {
        val states = repository.getStreams(item).toList()
        val result = states.last()

        assertTrue(result.sources.isEmpty())
        assertTrue(result.pending.isEmpty())
        assertTrue(result.unavailable.values.any { it.contains("No hay addons") })
        coVerify(exactly = 0) { torrentio.streamsWithConfig(any(), any(), any()) }
        coVerify(exactly = 0) { torrentio.postJson("https://api.knaben.org/v1", any()) }
    }

    @Test
    fun `configured addon maps exact file index and direct sources into the normal catalog`() = runTest {
        val hash = "a".repeat(40)
        // Old provider preference deliberately excludes the addon. Installation is the opt-in.
        every { settings.sourceProviders } returns MutableStateFlow(emptySet())
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        coEvery { torrentio.raw("https://example.org/stream/movie/tt1234567.json") } returns streamBody(
            listOf(
                TorrentioStreamDto(name="Castellano",title="Example Movie 1080p",infoHash=hash,fileIdx=2,sources=listOf("tracker:https://example.org/announce")),
                TorrentioStreamDto(name="Castellano",title="Example Movie 720p",infoHash=hash,fileIdx=3),
                TorrentioStreamDto(name="Castellano",title="Example Movie",url="https://example.org/own.mp4"),
                TorrentioStreamDto(name="Castellano",url="https://example.org/resolve/blocked"),
            )
        )
        val result = repository.getStreams(item).toList().last().sources
        assertEquals(3,result.size)
        val torrent = result.first { it.fileIdx == 2 }
        assertTrue(AuthorizedTorrentSources.isRamSource(torrent))
        assertTrue(torrent.authorizedAddon)
        assertTrue(torrent.magnet.contains("tr="))
        assertTrue(torrent.advertisesSpanishAudio)
        assertTrue(result.any { it.fileIdx == 3 && AuthorizedTorrentSources.isRamSource(it) })
        assertTrue(result.any { it.directUrl == "https://example.org/own.mp4" })
        assertFalse(result.any { it.resolveUrl != null })
    }

    @Test
    fun `one failed addon does not hide another configured addon`() = runTest {
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns
            "https://first.example.org/manifest.json https://second.example.org/manifest.json"
        coEvery { torrentio.raw("https://first.example.org/stream/movie/tt1234567.json") } throws java.io.IOException("test")
        coEvery { torrentio.raw("https://second.example.org/stream/movie/tt1234567.json") } returns streamBody(
            listOf(TorrentioStreamDto(title="Example Movie",url="https://second.example.org/video.mp4"))
        )
        val result = repository.getStreams(item).toList().last()
        assertTrue(result.sources.any { it.provider == "second.example.org" })
        assertTrue(result.unavailable.containsKey("first.example.org"))
    }

    @Test
    fun `known open movie appears without installing an addon`() = runTest {
        val sources = repository.getStreams(item.copy(imdbId = "tt2285752")).toList().last().sources
        assertEquals(2, sources.size)
        assertTrue(sources.any { AuthorizedTorrentSources.isRamSource(it) })
        assertTrue(sources.any { it.directUrl?.startsWith("https://download.blender.org/") == true })
    }

    @Test
    fun `preconfigured finder accepts verified hash and matching licensed releases only`() = runTest {
        val imdb = "tt2285752"
        org.junit.Assume.assumeTrue(com.shieldstream.tv.data.repository.streams.VerifiedOpenHashes.byImdb.containsKey(imdb))
        val hash = checkNotNull(com.shieldstream.tv.data.repository.streams.VerifiedOpenHashes.byImdb[imdb])
        every { settings.sourceProviders } returns MutableStateFlow(setOf(SourceProvider.TORRENTIO))
        coEvery { torrentio.streamsAt("https://torrentio.strem.fun/stream/movie/$imdb.json") } returns TorrentioStreamResponse(
            listOf(
                TorrentioStreamDto(title="Tears of Steel",infoHash=hash,fileIdx=0),
                TorrentioStreamDto(title="Unverified",infoHash="f".repeat(40),fileIdx=0),
                TorrentioStreamDto(title="Tears.of.Steel.2012.1080p",infoHash="c".repeat(40),fileIdx=2),
                TorrentioStreamDto(title="Tears of Steel 2024 1080p",infoHash="d".repeat(40),fileIdx=0),
            )
        )
        val sources = repository.getStreams(item.copy(imdbId = imdb, title = "Tears of Steel")).toList().last().sources
        val found = sources.filter { it.provider == "Torrentio" }
        assertEquals(2, found.size)
        assertTrue(found.any { it.infoHash == hash })
        assertTrue(found.any { it.infoHash == "c".repeat(40) && it.fileIdx == 2 })
        assertTrue(found.all { AuthorizedTorrentSources.isRamSource(it) })
    }

    @Test
    fun `switching an addon off stops its requests`() = runTest {
        val manifest = "https://example.org/manifest.json"
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns manifest
        every { settings.disabledAddonIds } returns MutableStateFlow(setOf(com.shieldstream.tv.domain.StremioAddons.parse(manifest).single().id))
        assertTrue(repository.getStreams(item).toList().last().sources.isEmpty())
        coVerify(exactly = 0) { torrentio.raw(any()) }
    }

    @Test
    fun `series endpoint uses season and episode and tolerates mixed response entries`() = runTest {
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        coEvery { torrentio.raw("https://example.org/stream/series/tt1234567:2:4.json") } returns
            """{"streams":[{"name":null,"title":null,"url":"https://example.org/own-episode.mp4"},{"infoHash":42,"fileIdx":"invalid"},{"name":"Original","infoHash":"${"b".repeat(40)}","fileIdx":4}]}""".toResponseBody()
        val episode = Episode(2, 4, "Episode", "", null, null)
        val result = repository.getStreams(item.copy(type = MediaType.TV), episode).toList().last()
        assertEquals(2, result.sources.size)
        assertTrue(result.sources.any { it.directUrl == "https://example.org/own-episode.mp4" })
        assertTrue(result.sources.any { it.fileIdx == 4 && AuthorizedTorrentSources.isRamSource(it) })
    }

    @Test
    fun `knaben tracker reaches matching public magnet from another provider`() = runTest {
        val imdb = "tt2285752"
        val hash = "a".repeat(40)
        every { settings.sourceProviders } returns MutableStateFlow(setOf(SourceProvider.KNABEN, SourceProvider.TORRENTIO))
        val magnet = "magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Ftracker.example%2Fannounce"
        coEvery { torrentio.postJson("https://api.knaben.org/v1", any()) } returns
            """{"hits":[{"title":"Tears of Steel 2012 720p","hash":"$hash","magnetUrl":"$magnet","bytes":123456789,"seeders":3}]}""".toResponseBody()
        coEvery { torrentio.streamsAt("https://torrentio.strem.fun/stream/movie/$imdb.json") } returns
            TorrentioStreamResponse(listOf(TorrentioStreamDto(title="Tears of Steel 2012 720p",infoHash=hash,fileIdx=2)))
        val sources = repository.getStreams(item.copy(imdbId = imdb, title = "Tears of Steel")).toList().last().sources
        val found = sources.filter { it.infoHash == hash }
        assertEquals(2, found.size)
        assertTrue(found.all { it.magnet.contains("tracker.example") })
        assertEquals(3, found.single { it.provider == "Knaben" }.seeders)
        assertEquals(2, found.single { it.provider == "Torrentio" }.fileIdx)
    }

    @Test
    fun `open catalog shares only same hash public tracker hints and preserves provider and file index`() {
        val hash = "a".repeat(40)
        val other = "b".repeat(40)
        fun magnet(h: String, tracker: String? = null) =
            "magnet:?xt=urn:btih:$h" + (tracker?.let { "&tr=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
        fun source(id: String, h: String, tracker: String?, index: Int) =
            AuthorizedTorrentSources.makeLink(magnet(h, tracker)).copy(
                id = id, infoHash = h, fileIdx = index, provider = id, authorizedAddon = true)
        val a = source("open:a", hash, "https://a.example/announce", 1)
        val b = source("open:b", hash, "udp://b.example:1234/announce", 2)
        val c = source("open:c", other, "https://c.example/announce", 1)
        val privateAddon = source("configured", hash, "https://private.example/announce", 0)
        val result = com.shieldstream.tv.data.repository.streams.mergeOpenSwarmHints(listOf(a,b,c,privateAddon))
        assertEquals(listOf(a.id,b.id,c.id,privateAddon.id), result.map { it.id })
        assertEquals(listOf(1,2,1,0), result.map { it.fileIdx })
        assertTrue(result[0].magnet.contains("b.example"))
        assertTrue(result[1].magnet.contains("a.example"))
        assertFalse(result[0].magnet.contains("c.example"))
        assertFalse(result[0].magnet.contains("private.example"))
        assertEquals(c, result[2])
        assertEquals(privateAddon, result[3])
        assertTrue(com.shieldstream.tv.data.repository.streams.openTrackerHints(a.magnet, other).isEmpty())
    }

    @Test
    fun `TMDB-only installed addon plays a movie without an IMDb id`() = runTest {
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        coEvery { torrentio.raw("https://example.org/manifest.json") } returns
            """{"resources":["stream"],"types":["movie"],"idPrefixes":["tmdb:"]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/stream/movie/tmdb:123.json") } returns
            streamBody(listOf(TorrentioStreamDto(title="Own film",infoHash="a".repeat(40),fileIdx=0)))
        val result = repository.getStreams(item.copy(id="123",imdbId=null)).toList().last()
        assertTrue(result.sources.single().let(AuthorizedTorrentSources::isRamSource))
        coVerify(exactly=0) { torrentio.streamsAt(any()) }
    }

    @Test
    fun `TMDB-only series uses advertised namespace without attempting IMDb`() = runTest {
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        // The protocol requires an explicit streams array. Default Kotlin serialization
        // omits the empty list, yielding {} rather than the intended valid response.
        coEvery { torrentio.raw("https://example.org/stream/series/tt1234567:2:4.json") } returns
            """{"streams":[]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/manifest.json") } returns
            """{"resources":[{"name":"stream","types":["series"],"idPrefixes":["tmdb:"]}]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/stream/series/tmdb:123:2:4.json") } returns
            streamBody(listOf(TorrentioStreamDto(title="Own episode",infoHash="b".repeat(40),fileIdx=4)))
        val result = repository.getStreams(item.copy(id="123",type=MediaType.TV), Episode(2,4,"Episode","",null,null)).toList().last()
        assertEquals("Unexpected addon status: ${result.unavailable}", 1, result.sources.size)
        assertEquals(4,result.sources.single().fileIdx)
        assertTrue(AuthorizedTorrentSources.isRamSource(result.sources.single()))
        coVerify(exactly=1) { torrentio.raw("https://example.org/stream/series/tmdb:123:2:4.json") }
        coVerify(exactly=0) { torrentio.raw("https://example.org/stream/series/tt1234567:2:4.json") }
    }

    @Test
    fun `TMDB lookup is not attempted for an addon without matching stream declaration`() = runTest {
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        coEvery { torrentio.raw("https://example.org/manifest.json") } returns
            """{"resources":[{"name":"stream","types":["series"],"idPrefixes":["tmdb:"]}]}""".toResponseBody()
        val result = repository.getStreams(item.copy(id="123",imdbId=null)).toList().last()
        assertTrue(result.sources.isEmpty())
        coVerify(exactly=0) { torrentio.raw("https://example.org/stream/movie/tmdb:123.json") }
        coVerify(exactly=0) { torrentio.streamsAt(any()) }
    }

    @Test
    fun `feature length author authorized film appears in normal catalog without indexers`() = runTest {
        val result = repository.getStreams(item.copy(imdbId="tt1172203",title="Sita Sings the Blues")).toList().last()
        assertEquals(3,result.sources.size)
        assertTrue(result.sources.all { it.authorizedAddon && it.directUrl?.contains("archive.org/download/Sita_Sings_the_Blues/") == true })
        coVerify(exactly=0) { torrentio.streamsAt(any()) }
        coVerify(exactly=0) { torrentio.postJson(any(),any()) }
    }

    @Test
    fun `linked library movie appears on catalog without addons`() = runTest {
        library.apply(LibraryChange("Own film", "1080p Castellano", "https://example.org/own.mp4",
            authorized = true, catalogRef = "tt1234567"))
        val source = repository.getStreams(item).toList().last().sources.single()
        assertEquals("Mi biblioteca", source.provider)
        assertEquals("https://example.org/own.mp4", source.directUrl)
        assertTrue(source.advertisesSpanishAudio)
        assertTrue(repository.getStreams(item.copy(imdbId="tt9999999")).toList().last().sources.isEmpty())
        coVerify(exactly=0) { torrentio.raw(any()) }
    }

    @Test
    fun `linked library episode selects exact file and never leaks into other episodes`() = runTest {
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)
        library.apply(LibraryChange("Own series", "Castellano", magnet,
            authorized=true, catalogRef="tmdb:123:2:4", fileIdx=3))
        library.apply(LibraryChange("Own series", "Other episode", magnet,
            authorized=true, catalogRef="tmdb:123:2:5", fileIdx=4))
        library.apply(LibraryChange("Unlinked video", "HTTP", "https://example.org/unlinked.mp4", authorized=true))
        val show = item.copy(id="123", type=MediaType.TV)
        val ep = Episode(2,4,"Episode","",null,null)
        val source = repository.getStreams(show,ep).toList().last().sources.single()
        assertEquals(3, source.fileIdx)
        assertEquals("a".repeat(40), source.infoHash)
        assertTrue(AuthorizedTorrentSources.isRamSource(source))
        assertEquals(4, repository.getStreams(show,ep.copy(number=5)).toList().last().sources.single().fileIdx)
        assertTrue(repository.getStreams(show,ep.copy(number=6)).toList().last().sources.isEmpty())
        assertTrue(repository.getStreams(item.copy(id="123")).toList().last().sources.isEmpty())
    }

    @Test
    fun `active open catalog finders explain scope on other titles without making indexer requests`() = runTest {
        every { settings.sourceProviders } returns MutableStateFlow(setOf(SourceProvider.TORRENTIO, SourceProvider.PEERFLIX, SourceProvider.THEPIRATEBAY))
        val result = repository.getStreams(item.copy(type=MediaType.TV), Episode(1,2,"Episode","",null,null)).toList().last()
        assertTrue(result.sources.isEmpty())
        assertTrue(listOf("Torrentio","Peerflix","The Pirate Bay").all { result.unavailable[it]?.contains("obras abiertas") == true })
        coVerify(exactly=0) { torrentio.streamsAt(any()) }
        coVerify(exactly=0) { torrentio.raw(any()) }
    }

    @Test
    fun `configured addon inherits manifest stream types and prefixes when declared globally`() = runTest {
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        coEvery { torrentio.raw("https://example.org/stream/series/tt1234567:1:2.json") } returns """{"streams":[]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/manifest.json") } returns
            """{"types":["series"],"idPrefixes":["tmdb:"],"resources":[{"name":"stream"}]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/stream/series/tmdb:123:1:2.json") } returns streamBody(
            listOf(TorrentioStreamDto(title="Own episode",url="https://example.org/own.mp4")))
        val result = repository.getStreams(item.copy(id="123",type=MediaType.TV), Episode(1,2,"Episode","",null,null)).toList().last()
        assertEquals("https://example.org/own.mp4",result.sources.single().directUrl)
    }

    @Test
    fun `addon advertising both namespaces falls back to TMDB when IMDb returns no streams`() = runTest {
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        coEvery { torrentio.raw("https://example.org/manifest.json") } returns
            """{"types":["series"],"idPrefixes":["tt","tmdb:"],"resources":["stream"]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/stream/series/tt1234567:1:3.json") } returns """{"streams":[]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/stream/series/tmdb:123:1:3.json") } returns
            streamBody(listOf(TorrentioStreamDto(title="Own episode",url="https://example.org/own-episode.mp4")))
        val result = repository.getStreams(item.copy(id="123",type=MediaType.TV), Episode(1,3,"Episode","",null,null)).toList().last()
        assertEquals("https://example.org/own-episode.mp4",result.sources.single().directUrl)
        coVerify(exactly=1) { torrentio.raw("https://example.org/stream/series/tt1234567:1:3.json") }
        coVerify(exactly=1) { torrentio.raw("https://example.org/stream/series/tmdb:123:1:3.json") }
    }

    @Test
    fun `open series supplies six distinct full episodes without addons or manual configuration`() = runTest {
        every { settings.sourceProviders } returns MutableStateFlow(emptySet())
        val show = item.copy(imdbId = "tt1748166", title = "Pioneer One", type = MediaType.TV)
        val urls = (1..6).map { number ->
            val result = repository.getStreams(show, Episode(1,number,"Episode","",null,null)).toList().last()
            val source = result.sources.single { it.directUrl != null }
            assertEquals(1, source.season)
            assertEquals(number, source.episode)
            assertTrue(source.authorizedAddon)
            assertTrue(source.directUrl!!.contains("S01E0$number"))
            assertFalse(source.directUrl!!.contains("Sample", ignoreCase = true))
            if (number == 1) assertTrue(result.sources.any { AuthorizedTorrentSources.isRamSource(it) })
            source.directUrl
        }
        assertEquals(6, urls.toSet().size)
        assertTrue(repository.getStreams(show,Episode(2,1,"Episode","",null,null)).toList().last().sources.isEmpty())
        assertTrue(repository.getStreams(show,Episode(1,7,"Episode","",null,null)).toList().last().sources.isEmpty())
        assertTrue(repository.getStreams(show.copy(type=MediaType.MOVIE)).toList().last().sources.isEmpty())
        every { settings.openMoviesEnabled } returns MutableStateFlow(false)
        assertTrue(repository.getStreams(show,Episode(1,1,"Episode","",null,null)).toList().last().sources.isEmpty())
        coVerify(exactly=0) { torrentio.raw(any()) }
        coVerify(exactly=0) { torrentio.streamsAt(any()) }
    }

    @Test
    fun `integrated provider requests the exact documented series pilot and rejects unknown hashes`() = runTest {
        every { settings.sourceProviders } returns MutableStateFlow(setOf(SourceProvider.TORRENTIO))
        val show = item.copy(imdbId = "tt1748166", title = "Pioneer One", type = MediaType.TV)
        val expected = com.shieldstream.tv.data.repository.streams.OpenEpisodeSources.PILOT_HASH
        val endpoint = "https://torrentio.strem.fun/stream/series/tt1748166:1:1.json"
        coEvery { torrentio.streamsAt(endpoint) } returns TorrentioStreamResponse(listOf(
            TorrentioStreamDto(title="Pioneer One S01E01 720p",infoHash=expected,fileIdx=3),
            TorrentioStreamDto(title="Pioneer One S01E01 720p",infoHash="b".repeat(40),fileIdx=1),
        ))
        val result = repository.getStreams(show,Episode(1,1,"Episode","",null,null)).toList().last()
        val source = result.sources.single { it.provider == "Torrentio" }
        assertEquals(expected, source.infoHash)
        assertTrue(source.fileIdx == null)
        assertEquals(1, source.season)
        assertEquals(1, source.episode)
        assertTrue(AuthorizedTorrentSources.isRamSource(source))
        val second = repository.getStreams(show,Episode(1,2,"Episode","",null,null)).toList().last()
        assertTrue(second.sources.none { it.provider == "Torrentio" })
        coVerify(exactly=1) { torrentio.streamsAt(endpoint) }
        coVerify(exactly=0) { torrentio.streamsAt("https://torrentio.strem.fun/stream/series/tt1748166:1:2.json") }
    }

    @Test
    fun `slow IMDb metadata does not prevent an authorized TMDB stream from being returned`() = runTest {
        every { store.tmdbKey } returns "test"
        coEvery { tmdb.movieExternalIds(123, "test") } coAnswers {
            kotlinx.coroutines.awaitCancellation()
        }
        every { store.getSecret(TokenStore.keyNameFor(ApiService.AIOSTREAMS)) } returns "https://example.org/manifest.json"
        coEvery { torrentio.raw("https://example.org/manifest.json") } returns
            """{"resources":["stream"],"types":["movie"],"idPrefixes":["tmdb:"]}""".toResponseBody()
        coEvery { torrentio.raw("https://example.org/stream/movie/tmdb:123.json") } returns
            streamBody(listOf(TorrentioStreamDto(title="Own film",url="https://example.org/own.mp4")))
        val result = repository.getStreams(item.copy(id="123",imdbId=null)).toList().last()
        assertEquals("https://example.org/own.mp4",result.sources.single().directUrl)
        coVerify(exactly=1) { tmdb.movieExternalIds(123, "test") }
        coVerify(exactly=1) { torrentio.raw("https://example.org/stream/movie/tmdb:123.json") }
        coVerify(exactly=0) { torrentio.streamsAt(any()) }
    }

    private fun streamBody(streams: List<TorrentioStreamDto>) =
        Json.encodeToString(TorrentioStreamResponse(streams)).toResponseBody()

    private val item = CatalogItem(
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
}
