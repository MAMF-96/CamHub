package com.camhub.app.update

import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.withoutRedirects
import com.camhub.app.storage.PreferencesStorage
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val REPO = "MAMF-96/CamHub"
private const val KEY_AUTO = "update_auto"
private const val KEY_LATER = "update_later"
private const val HOUR = 3_600_000L

/** A release of the app on GitHub. [sha256] is empty when GitHub does not tell it. */
data class AppRelease(val version: String, val notes: String, val url: String, val size: Long, val sha256: String)

/** What the platform does with a release: null in tests. */
interface UpdateInstaller {
    /** Downloads [release], tells how far it is (0 to 1), then has the system ask the user. Throws [UpdateRefused] or a network error. */
    suspend fun install(release: AppRelease, progress: (Float) -> Unit)
}

private class GitHubBusy : Exception()

class UpdateRefused(val why: Why) : Exception(why.name) {
    /** [OTHER_KEY]: the installed app was signed with another key, only removing it helps. */
    enum class Why { CANCELLED, DAMAGED, OTHER_KEY, NO_SPACE, FAILED }
}

/** Looks for a newer version among the releases on GitHub and installs it when the user says so. */
class AppUpdater(
    private val scope: CoroutineScope, private val http: HttpClient, private val prefs: PreferencesStorage,
    private val current: String, private val installer: UpdateInstaller?,
) {
    sealed interface Step {
        data object Idle : Step
        data object Checking : Step
        data object UpToDate : Step
        /** [busy]: GitHub answers, but only so often an hour to everybody behind one internet address. [why]: in the words of whoever failed. */
        data class CheckFailed(val busy: Boolean, val why: String = "") : Step
        data class Downloading(val part: Float) : Step
        /** The system's own question is on screen. */
        data object Asking : Step
        data class Failed(val why: UpdateRefused.Why?) : Step
    }

    val supported get() = installer != null
    private val _step = MutableStateFlow<Step>(Step.Idle)
    val step = _step.asStateFlow()
    private val _release = MutableStateFlow<AppRelease?>(null)
    /** Newer than this app. */
    val release = _release.asStateFlow()
    private val _auto = MutableStateFlow(prefs.readBlob(KEY_AUTO) != "false")
    val auto = _auto.asStateFlow()
    private val _later = MutableStateFlow(prefs.readBlob(KEY_LATER))
    /** The version the user does not want to hear about now. */
    val later = _later.asStateFlow()
    private var job: Job? = null

    fun setAuto(on: Boolean) { _auto.value = on; prefs.writeBlob(KEY_AUTO, on.toString()) }
    fun later() { _release.value?.let { _later.value = it.version; prefs.writeBlob(KEY_LATER, it.version) } }

    /** Soon after the start, then twice a day; sooner again after a failure, such as on a camera's Wi-Fi without internet. */
    fun start() {
        if (installer == null) return
        scope.launch { auto.collectLatest { on ->
            delay(5_000)
            while (on) { val ok = look(quiet = true); delay(if (ok) 12 * HOUR else HOUR / 4) }
        } }
    }

    fun checkNow() { if (installer != null) scope.launch { look(quiet = false) } }

    /** [quiet]: says nothing when it fails. */
    private suspend fun look(quiet: Boolean): Boolean {
        val before = _step.value
        if (before == Step.Checking || before is Step.Downloading || before == Step.Asking || !_step.compareAndSet(before, Step.Checking)) return false
        var after: Step = before
        try {
            val r = runCatchingCancellable { latest() }.recoverCatching { e -> fromWebPage() ?: throw e }
            r.onSuccess { found ->
                _release.value = found?.takeIf { isNewer(it.version, current) }
                after = if (_release.value == null) Step.UpToDate else Step.Idle
            }.onFailure { if (!quiet) after = Step.CheckFailed(it is GitHubBusy, (it.message ?: it::class.simpleName.orEmpty()).take(160)) }
            return r.isSuccess
        } finally { _step.compareAndSet(Step.Checking, after) } // not over an update that began meanwhile
    }

    private suspend fun latest(): AppRelease? {
        val r = http.get("https://api.github.com/repos/$REPO/releases/latest") {
            // The client is made for cameras in the same house.
            timeout { requestTimeoutMillis = 30_000; connectTimeoutMillis = 15_000; socketTimeoutMillis = 30_000 }
            header("User-Agent", "CamHub"); header("Accept", "application/vnd.github+json")
        }
        if (r.status == HttpStatusCode.NotFound) return null // nothing released yet
        if (r.status == HttpStatusCode.Forbidden || r.status == HttpStatusCode.TooManyRequests) throw GitHubBusy()
        check(r.status == HttpStatusCode.OK) { "HTTP ${r.status.value}" }
        return parseRelease(r.bodyAsText())
    }

    /**
     * The page people see sends on to the newest release, and is not counted like the questions above: a mobile network has
     * many phones behind one address. Without what is new, or a checksum; Android only takes an app with the same signature.
     */
    private suspend fun fromWebPage(): AppRelease? = runCatchingCancellable {
        val r = http.withoutRedirects().get("https://github.com/$REPO/releases/latest") { timeout { requestTimeoutMillis = 30_000; connectTimeoutMillis = 15_000; socketTimeoutMillis = 30_000 } }
        val version = Regex("/$REPO/releases/tag/v([0-9.]+)$").find(r.headers["Location"].orEmpty())?.groupValues?.get(1)
        version?.let { AppRelease(it, "", "https://github.com/$REPO/releases/download/v$it/CamHub-$it-debug.apk", 0, "") }
    }.getOrNull()

    /** Again while the system asks: the question may have been swiped away. */
    fun update() {
        val wanted = _release.value ?: return
        val doer = installer ?: return
        if (_step.value is Step.Downloading) return
        val old = job
        _step.value = Step.Downloading(0f)
        job = scope.launch {
            old?.cancelAndJoin() // both write the same file
            runCatchingCancellable { doer.install(wanted) { _step.value = if (it < 1f) Step.Downloading(it) else Step.Asking } }
                .onSuccess { _step.value = Step.Idle }
                .onFailure { e ->
                    val why = (e as? UpdateRefused)?.why
                    _step.value = if (why == UpdateRefused.Why.CANCELLED) Step.Idle else Step.Failed(why)
                }
        }
    }
}

@Serializable
private class GitHubRelease(@SerialName("tag_name") val tag: String, val body: String? = null, val assets: List<Asset> = emptyList()) {
    @Serializable
    class Asset(val name: String, @SerialName("browser_download_url") val url: String, val size: Long = 0, val digest: String? = null)
}

private val json = Json { ignoreUnknownKeys = true }

/** Null when it has no APK of this very project. */
internal fun parseRelease(text: String): AppRelease? {
    val r = json.decodeFromString<GitHubRelease>(text)
    val apk = r.assets.firstOrNull { it.name.endsWith(".apk") && it.url.startsWith("https://github.com/$REPO/releases/download/") } ?: return null
    return AppRelease(r.tag.removePrefix("v"), r.body.orEmpty().trim(), apk.url, apk.size, apk.digest.orEmpty().substringAfter("sha256:", ""))
}

/** Compares number by number: 1.10.0 is newer than 1.9.2. */
internal fun isNewer(version: String, than: String): Boolean {
    fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val a = parts(version); val b = parts(than)
    for (i in 0 until maxOf(a.size, b.size)) { val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
    return false
}
