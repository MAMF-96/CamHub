package com.camhub.app.update

import com.camhub.app.storage.PreferencesStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class Prefs : PreferencesStorage {
    val blobs = mutableMapOf<String, String>()
    override val languageCode = MutableStateFlow("en")
    override val isDarkTheme = MutableStateFlow(true)
    override fun setLanguageCode(code: String) {}
    override fun setDarkTheme(dark: Boolean) {}
    override fun readBlob(key: String) = blobs[key]
    override fun writeBlob(key: String, value: String) { blobs[key] = value }
}

private fun release(version: String, url: String = "https://github.com/MAMF-96/CamHub/releases/download/v$version/CamHub-$version-debug.apk") =
    """{"tag_name":"v$version","body":"New things\n","draft":false,"assets":[{"name":"notes.txt","browser_download_url":"https://x/y","size":1},{"name":"CamHub-$version-debug.apk","browser_download_url":"$url","size":42,"digest":"sha256:abc"}]}"""

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdaterTest {
    private val prefs = Prefs()
    private var answer = HttpStatusCode.OK to release("1.10.0")
    private var asked = 0
    private var outcome: Throwable? = null
    private fun TestScope.updater() = AppUpdater(
        backgroundScope, HttpClient(MockEngine { asked++; respond(answer.second, answer.first) }) { expectSuccess = false }, prefs, "1.9.2",
        object : UpdateInstaller { override suspend fun install(release: AppRelease, progress: (Float) -> Unit) { progress(0.5f); progress(1f); outcome?.let { throw it } } },
    )

    @Test fun comparesNumbersNotLetters() {
        assertTrue(isNewer("1.10.0", "1.9.2")); assertTrue(isNewer("2.0", "1.9.9"))
        assertFalse(isNewer("1.9.2", "1.9.2")); assertFalse(isNewer("1.9", "1.9.0")); assertFalse(isNewer("1.8.9", "1.9.0"))
    }

    @Test fun readsTheRelease() {
        assertEquals(AppRelease("1.10.0", "New things", "https://github.com/MAMF-96/CamHub/releases/download/v1.10.0/CamHub-1.10.0-debug.apk", 42, "abc"), parseRelease(release("1.10.0")))
        assertNull(parseRelease(release("1.10.0", url = "https://example.com/evil.apk")))
        assertNull(parseRelease("""{"tag_name":"v2.0.0"}"""))
    }

    @Test fun findsItByItself() = runTest {
        val u = updater(); u.start()
        assertEquals("1.10.0", u.release.first { it != null }?.version)
        assertEquals(AppUpdater.Step.Idle, u.step.first { it != AppUpdater.Step.Checking })
        u.later()
        assertEquals("1.10.0", updater().later.value)
    }

    @Test fun staysQuietWhenSwitchedOff() = runTest {
        val u = updater(); u.setAuto(false); u.start()
        advanceTimeBy(100 * 3_600_000L)
        assertEquals(0, asked)
        assertFalse(updater().auto.value)
    }

    @Test fun nothingReleasedOrNothingNewer() = runTest {
        for (a in listOf(HttpStatusCode.NotFound to "{}", HttpStatusCode.OK to release("1.9.2"))) {
            answer = a
            val u = updater(); u.checkNow()
            u.step.first { it == AppUpdater.Step.UpToDate }
            assertNull(u.release.value)
        }
    }

    @Test fun saysWhenItCannotAsk() = runTest {
        answer = HttpStatusCode.Forbidden to "{}"
        val u = updater(); u.checkNow()
        u.step.first { (it as? AppUpdater.Step.CheckFailed)?.busy == true }
    }

    @Test fun asksTheWebPageWhenGitHubIsBusy() = runTest {
        val http = HttpClient(MockEngine { r ->
            if (r.url.host == "api.github.com") respond("{}", HttpStatusCode.Forbidden)
            else respond("", HttpStatusCode.Found, headersOf("Location", "https://github.com/MAMF-96/CamHub/releases/tag/v1.12.0"))
        }) { expectSuccess = false }
        val u = AppUpdater(backgroundScope, http, prefs, "1.9.2", object : UpdateInstaller { override suspend fun install(release: AppRelease, progress: (Float) -> Unit) {} })
        u.checkNow()
        assertEquals("https://github.com/MAMF-96/CamHub/releases/download/v1.12.0/CamHub-1.12.0-debug.apk", u.release.first { it != null }?.url)
    }

    @Test fun refusalsAreTold() = runTest {
        val u = updater(); u.checkNow(); u.release.first { it != null }; u.step.first { it == AppUpdater.Step.Idle }
        outcome = UpdateRefused(UpdateRefused.Why.OTHER_KEY)
        u.update()
        assertEquals(UpdateRefused.Why.OTHER_KEY, assertIs<AppUpdater.Step.Failed>(u.step.first { it is AppUpdater.Step.Failed }).why)
        outcome = UpdateRefused(UpdateRefused.Why.CANCELLED)
        u.update()
        u.step.first { it == AppUpdater.Step.Idle }
    }
}
