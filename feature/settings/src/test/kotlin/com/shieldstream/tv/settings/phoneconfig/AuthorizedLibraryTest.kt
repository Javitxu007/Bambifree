package com.shieldstream.tv.settings.phoneconfig

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.shieldstream.tv.domain.TorrentPlaybackRepository
import com.shieldstream.tv.strings.Texts
import io.mockk.mockk
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AuthorizedLibraryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @org.junit.Before fun clearLibrary() {
        context.getSharedPreferences("bichu_authorized_library", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun sourcesPersistAndGroupWithoutRevealingLinks() {
        val store = AuthorizedLibrary(context)
        val a = store.apply(LibraryChange("My Movie","HD","https://example.org/a.mp4",authorized = true)).single()
        val b = AuthorizedLibrary(context).apply(LibraryChange("my movie","P2P","magnet:?xt=urn:btih:"+"a".repeat(40),authorized = true))
        assertEquals(2,b.size)
        assertTrue(b.all { it.title == "My Movie" })
        assertEquals("https://example.org/a.mp4",store.entries().first().playbackSource().directUrl)
        assertEquals(1,store.apply(LibraryChange(removeId=a.id)).size)
    }

    @Test fun invalidCatalogReferencesAndFileIndexesAreRejected() {
        val store = AuthorizedLibrary(context)
        val change = LibraryChange("Own movie","HD","https://example.org/a.mp4",authorized=true)
        assertTrue(runCatching { store.apply(change.copy(catalogRef="not-an-id")) }.isFailure)
        assertTrue(runCatching { store.apply(change.copy(catalogRef="tt1234567",fileIdx=1)) }.isFailure)
        assertTrue(runCatching { store.apply(change.copy(catalogRef="tt1234567",authorized=false)) }.isFailure)
        assertTrue(store.entries().isEmpty())
    }

    @Test fun consentAndPairingRequired() {
        val server = PhoneConfigServer(context, mockk<PhoneConfigController>(), Json { ignoreUnknownKeys = true }, mockk<Texts>(relaxed = true), mockk<TorrentPlaybackRepository>(relaxed = true))
        val connection = server.start("127.0.0.1")
        val url = connection.displayUrl+"/api/library"
        val token = connection.url.substringAfter('#')
        val client = OkHttpClient()
        val body = """{"title":"Test","label":"HD","link":"https://example.org/video.mp4?secret=private","authorized":true}""".toRequestBody("application/json".toMediaType())
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(401,it.code) }
            client.newCall(Request.Builder().url(url).post(body).build()).execute().use { assertEquals(401,it.code) }
            val bad = """{"title":"Test","label":"HD","link":"https://example.org/video.mp4"}""".toRequestBody("application/json".toMediaType())
            client.newCall(Request.Builder().url(url).header("Authorization","Bearer "+token).post(bad).build()).execute().use { assertEquals(400,it.code) }
            client.newCall(Request.Builder().url(url).header("Authorization","Bearer "+token).post(body).build()).execute().use {
                val text = it.body!!.string()
                assertEquals(text,200,it.code)
                assertTrue(text.contains("Test"))
                assertFalse(text.contains("secret"))
            }
            assertEquals("Test", AuthorizedLibrary(context).entries().single().title)
        } finally { server.stop() }
    }
}
