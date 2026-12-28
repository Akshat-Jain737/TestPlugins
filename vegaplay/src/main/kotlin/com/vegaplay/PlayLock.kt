package com.vegaplay

import android.util.Base64
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

const val TAG = "VegaPlay"

// The page publishes the stream URL only after the browser has solved a small
// proof-of-work, so the HTML alone is never enough. Everything here is what the
// site's own bundle does: find the nonce, derive a keystream from it, and XOR
// out a list of JSON patches whose values are the real URLs.
//
// This pepper is a constant compiled into that bundle, not derived from
// anything on the page, so it has to be hardcoded. A rotation shows up as
// "no master in patch payload" in the log rather than as a wrong URL.
private const val PEPPER =
    "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926"

// The older scheme's key is published on the page. Read it rather than
// hardcoding it, so a key rotation on that path does not break us -- only a
// change of scheme would.
private const val DEFAULT_SEAL_KEY = "pa4u-stream-seal-v1"
private const val SEAL_PREFIX = "pa!~"

// k.m has been 150000 on every page seen, which the JVM clears in well under a
// second. The ceiling and the timeout exist only so a rotated, absurd value
// cannot wedge loadLinks -- a legitimate puzzle never comes near either.
private const val MAX_NONCE_SEARCH = 4_000_000
private const val DEFAULT_NONCE_CEILING = 150_000
private const val NONCE_BUDGET_MS = 8_000L

private val sealKeyRegex = Regex("__PA_SEAL_KEY__\\s*=\\s*\"([^\"]+)\"")
private val legacySealRegex =
    Regex("\"(?:video_url|m3u8_url|hls)\"\\s*:\\s*\"(pa!~[^\"]+)\"")

// The unlocked payload is a machine-generated array of [path, value] pairs:
// [["p","streams",0,"m3u8_url"],"https://..."]. Walking the whole patch tree
// would buy nothing -- the only thing worth having is the master, and it is
// always the value sitting right after a path ending in one of these keys.
//
// An episode page patches the whole show, so the payload also carries a
// .../seasons/N/episodes/M/hls for every *other* episode. Those live under the
// "c" root; the requested item is under "p". Match "p" first so a sibling
// episode can never win, and keep the loose match only as a fallback for a
// payload shaped differently than any seen so far.
private val patchMasterPRegex =
    Regex("\\[\"p\"(?:,[^\\]]*)?,\"(?:m3u8_url|video_url|hls)\"]\\s*,\\s*\"(https?://[^\"]+)\"")
private val patchMasterRegex =
    Regex("\"(?:m3u8_url|video_url|hls)\"\\s*]\\s*,\\s*\"(https?://[^\"]+)\"")

// Mirror hosts for the stream CDN, published in the same payload as p/rv.
private val patchMirrorsRegex = Regex("\"rv\"\\s*]\\s*,\\s*\\[([^\\]]*)]")
private val mirrorUrlRegex = Regex("\"(https?://[^\"]+)\"")
private val qualityHeightRegex = Regex("(\\d{3,4})[pP]")

private const val HOST_STAT_TTL_MS = 10 * 60 * 1000L
private const val MIRROR_PROBE_TIMEOUT_MS = 3_000L

data class PlayStream(
    val master: String,
    val mirrors: List<String> = emptyList(),
    val bestQuality: Int? = null,
    val languages: List<String> = emptyList(),
    val rankedUrls: List<String>? = null,
)

private data class PlayMeta(
    val bestQuality: Int?,
    val languages: List<String>,
)

private data class HostStat(
    val working: Boolean,
    val latencyMs: Long,
    val checkedAt: Long,
)

// Resolving costs a proof-of-work plus a page fetch, so re-opening the same
// episode should not pay it twice. The URLs are signed and time-limited, hence
// the short TTL: a cached master that outlives its signature is worse than no
// cache at all.
private const val MASTER_TTL_MS = 4 * 60 * 1000L
private val masterCache = ConcurrentHashMap<String, Pair<Long, PlayStream>>()
private val inFlightUnlocks = ConcurrentHashMap<String, Deferred<PlayStream?>>()
private val probingMirrors = ConcurrentHashMap.newKeySet<String>()
private val hostLatencyCache = ConcurrentHashMap<String, HostStat>()
private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

private fun cacheMaster(
    pageUrl: String,
    stream: PlayStream,
    timestamp: Long = System.currentTimeMillis(),
) {
    val cutoff = System.currentTimeMillis() - MASTER_TTL_MS
    // A TTL alone never frees anything, it only makes an entry unreadable.
    masterCache.entries.removeAll { it.value.first < cutoff }
    masterCache[pageUrl] = timestamp to stream
}

private fun cachedMasterEntry(pageUrl: String): Pair<Long, PlayStream>? =
    masterCache[pageUrl]?.takeIf {
        System.currentTimeMillis() - it.first < MASTER_TTL_MS
    }

private fun cachedMaster(pageUrl: String): PlayStream? =
    cachedMasterEntry(pageUrl)?.second

private fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

private fun hexToBytes(hex: String): ByteArray? =
    if (hex.length % 2 != 0) null else try {
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    } catch (e: Exception) {
        null
    }

// Find the smallest n where sha256(salt + n) matches the published digest.
// Spread strided across worker coroutines on multi-core devices with reused
// digest and scratch byte buffers so the loop allocates zero objects.
private suspend fun solveNonce(salt: String, target: ByteArray, max: Int): Int? {
    val saltBytes = salt.toByteArray(Charsets.US_ASCII)
    val ceiling = minOf(max, MAX_NONCE_SEARCH)
    val workers = if (ceiling < 4096) 1 else Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    val found = AtomicInteger(-1)
    val done = AtomicBoolean(false)

    coroutineScope {
        (0 until workers).map { workerId ->
            async(Dispatchers.Default) {
                val digest = MessageDigest.getInstance("SHA-256")
                val numBuf = ByteArray(12)
                val candidate = ByteArray(32)
                var n = workerId
                var steps = 0
                while (n <= ceiling) {
                    if ((steps and 255) == 0 && done.get()) break
                    var pos = numBuf.size
                    var v = n
                    do {
                        pos--
                        numBuf[pos] = ('0'.code + (v % 10)).toByte()
                        v /= 10
                    } while (v > 0)

                    digest.update(saltBytes)
                    digest.update(numBuf, pos, numBuf.size - pos)
                    digest.digest(candidate, 0, 32)
                    // Cheap reject first: one byte rules out 255 of every 256 candidates.
                    if (candidate[0] == target[0] && candidate.contentEquals(target)) {
                        found.compareAndSet(-1, n)
                        done.set(true)
                        break
                    }
                    n += workers
                    steps++
                }
            }
        }.awaitAll()
    }

    return found.get().takeIf { it >= 0 }
}

// Keystream is sha256(keyMaterial || bigEndian(blockIndex)), 32 bytes at a
// time, XORed over the ciphertext.
private fun decryptPayload(salt: String, nonce: Int, sealed: String): String? = try {
    val keyMaterial = sha256("$salt:$nonce:$PEPPER".toByteArray(Charsets.UTF_8))
    val cipher = Base64.decode(sealed, Base64.DEFAULT)
    val plain = ByteArray(cipher.size)
    var offset = 0
    var block = 0
    while (offset < cipher.size) {
        val keystream = sha256(
            keyMaterial + byteArrayOf(
                (block ushr 24).toByte(),
                (block ushr 16).toByte(),
                (block ushr 8).toByte(),
                block.toByte()
            )
        )
        var j = 0
        while (j < 32 && offset + j < cipher.size) {
            plain[offset + j] = (cipher[offset + j].toInt() xor keystream[j].toInt()).toByte()
            j++
        }
        offset += 32
        block++
    }
    String(plain, Charsets.UTF_8)
} catch (e: Exception) {
    Log.d(TAG, "payload decrypt failed: ${e.message}")
    null
}

// The older scheme: URL-safe base64 then a repeating-key XOR, with the key
// published on the page.
private fun unseal(sealed: String, key: String): String? = try {
    val raw = Base64.decode(
        sealed.removePrefix(SEAL_PREFIX),
        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    )
    String(ByteArray(raw.size) { (raw[it].toInt() xor key[it % key.length].code).toByte() })
} catch (e: Exception) {
    null
}

// Gate on the prefix rather than running unseal unconditionally: a missing seal
// key must not be able to corrupt an already-plain URL.
private fun String.unsealIfSealed(key: String): String =
    if (startsWith(SEAL_PREFIX)) unseal(this, key).orEmpty() else this

private data class LockBox(
    val version: Int,
    val salt: String,
    val check: String,
    val max: Int,
    val sealed: String,
)

// k is nested inside __PA_PLAY__, which is far too large to hand to a JSON
// parser for the sake of five scalars. Pull them out directly instead.
private fun readLockBox(html: String): LockBox? {
    val marker = Regex("\"k\"\\s*:\\s*\\{").find(html) ?: return null
    val obj = balancedObject(html, marker.range.last) ?: return null
    fun num(field: String): Int? =
        Regex("\"$field\"\\s*:\\s*(\\d+)").find(obj)?.groupValues?.get(1)?.toIntOrNull()
    fun str(field: String): String? =
        Regex("\"$field\"\\s*:\\s*\"([^\"]*)\"").find(obj)?.groupValues?.get(1)
    return LockBox(
        version = num("v") ?: 0,
        salt = str("s") ?: return null,
        check = str("c") ?: return null,
        // A missing or zero ceiling would otherwise collapse the search to the
        // single candidate n=0; fall back to the value the site has always sent.
        max = num("m")?.takeIf { it > 0 } ?: DEFAULT_NONCE_CEILING,
        sealed = str("b") ?: return null,
    )
}

// The page assigns these as `window.X = {...};` inline, so take the balanced
// object rather than trying to regex a nested JSON blob out of it.
fun extractJsObject(html: String, name: String): String? {
    val marker = Regex("window\\.$name\\s*=\\s*\\{").find(html) ?: return null
    return balancedObject(html, marker.range.last)
}

private fun balancedObject(html: String, openBraceIndex: Int): String? {
    var depth = 0
    var inString = false
    var escaped = false
    var index = openBraceIndex
    while (index < html.length) {
        val c = html[index]
        when {
            escaped -> escaped = false
            inString && c == '\\' -> escaped = true
            c == '"' -> inString = !inString
            inString -> {}
            c == '{' -> depth++
            c == '}' -> {
                depth--
                if (depth == 0) return html.substring(openBraceIndex, index + 1)
            }
        }
        index++
    }
    return null
}

// Read qualities and audio languages directly from window.__PA_PLAY__ so
// loadLinks does not need to block on downloading master.m3u8 first.
private fun extractPlayMeta(payloadObject: String?, preParsedPlay: PaPlay? = null): PlayMeta {
    val play = preParsedPlay ?: payloadObject?.let { tryParseJson<PaPlay>(it) }
        ?: return PlayMeta(null, emptyList())
    val streamItems = play.streams.orEmpty()
    val rawQualities = play.item?.qualities.orEmpty() + streamItems.flatMap { it.qualities.orEmpty() }
    val bestQuality = rawQualities.mapNotNull { q ->
        q.height ?: (q.label ?: q.slug)?.let { qualityHeightRegex.find(it)?.groupValues?.get(1)?.toIntOrNull() }
    }.maxOrNull()

    val rawLanguages = play.item?.languages.orEmpty() + streamItems.flatMap { it.languages.orEmpty() }
    val languages = rawLanguages.mapNotNull { lang ->
        lang.name?.takeIf { it.isNotBlank() } ?: lang.code?.takeIf { it.isNotBlank() }?.uppercase()
    }.distinct()

    return PlayMeta(bestQuality, languages)
}

private suspend fun unlockMaster(
    html: String?,
    playObject: String? = null,
    sealKeyHint: String? = null,
    preParsedPlay: PaPlay? = null,
): PlayStream? {
    // Scope the scan to the payload object. "k" is a one-letter key and the
    // page is 180 KB of mostly unrelated script; matching it anywhere in there
    // is an accident waiting for the first other object that has one.
    val payloadObject = playObject ?: html?.let { extractJsObject(it, "__PA_PLAY__") } ?: html ?: return null
    val meta = extractPlayMeta(payloadObject, preParsedPlay)
    val box = readLockBox(payloadObject)
    val sealKey = sealKeyHint ?: html?.let { sealKeyRegex.find(it)?.groupValues?.get(1) } ?: DEFAULT_SEAL_KEY

    if (box != null && box.version == 2) {
        val target = hexToBytes(box.check)
        if (target == null || target.size != 32) {
            Log.d(TAG, "unlock: bad check digest")
        } else {
            val started = System.currentTimeMillis()
            // Solving is pure CPU and loadLinks runs on an IO dispatcher, so
            // push it off that thread rather than parking an IO worker on it.
            val nonce = withTimeoutOrNull(NONCE_BUDGET_MS) {
                withContext(Dispatchers.Default) { solveNonce(box.salt, target, box.max) }
            }

            if (nonce == null) {
                Log.d(TAG, "unlock: no nonce within m=${box.max}")
            } else {
                Log.d(TAG, "unlock: nonce=$nonce in ${System.currentTimeMillis() - started}ms")
                val payload = decryptPayload(box.salt, nonce, box.sealed)
                if (payload == null) {
                    Log.d(TAG, "unlock: payload did not decrypt")
                } else {
                    val master =
                        (patchMasterPRegex.find(payload) ?: patchMasterRegex.find(payload))
                            ?.groupValues?.get(1)
                            ?.unsealIfSealed(sealKey)
                            ?.takeIf { it.startsWith("http") }
                    if (master != null) {
                        val mirrors = patchMirrorsRegex.find(payload)?.groupValues?.get(1)
                            ?.let { list ->
                                mirrorUrlRegex.findAll(list).map { it.groupValues[1] }.toList()
                            }
                            .orEmpty()
                        return PlayStream(master, mirrors, meta.bestQuality, meta.languages)
                    }
                    Log.d(TAG, "unlock: no master in patch payload")
                }
            }
        }
    }

    // Either an older page or a rotated scheme: fall back to the inline seal.
    legacySealRegex.find(payloadObject)?.groupValues?.get(1)
        ?.let { unseal(it, sealKey) }
        ?.takeIf { it.startsWith("http") }
        ?.let {
            Log.d(TAG, "unlock: fell back to the v1 seal")
            return PlayStream(it, bestQuality = meta.bestQuality, languages = meta.languages)
        }

    Log.d(TAG, "unlock: nothing playable (k.v=${box?.version}, ${payloadObject.length}B)")
    return null
}

private fun getOrStartUnlock(
    pageUrl: String,
    block: suspend () -> PlayStream?,
): Deferred<PlayStream?> {
    inFlightUnlocks[pageUrl]?.let { return it }
    return synchronized(inFlightUnlocks) {
        inFlightUnlocks[pageUrl] ?: run {
            lateinit var job: Deferred<PlayStream?>
            job = bgScope.async(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    inFlightUnlocks.remove(pageUrl, job)
                }
            }
            inFlightUnlocks[pageUrl] = job
            job.start()
            job
        }
    }
}

private fun hostKey(url: String): String =
    try {
        URI(url).host.orEmpty().lowercase()
    } catch (e: Exception) {
        ""
    }

private fun recordHostStat(url: String, working: Boolean, latencyMs: Long) {
    val host = hostKey(url).ifBlank { return }
    val now = System.currentTimeMillis()
    hostLatencyCache.entries.removeAll { it.value.checkedAt < now - HOST_STAT_TTL_MS }
    hostLatencyCache[host] = HostStat(working, latencyMs, now)
}

fun extractSealKey(html: String): String? =
    sealKeyRegex.find(html)?.groupValues?.get(1)

// Returns [primary] + all mirror URLs in original declaration order.
fun PlayStream.candidateUrls(): List<String> = buildList {
    add(master)
    for (i in mirrors.indices) {
        onMirror(i)?.let { add(it) }
    }
}.distinct()

// Order candidates using background-ranked list when ready, otherwise sort
// immediately from recent session host latency stats (never waits on network).
fun PlayStream.orderedCandidates(): List<String> {
    rankedUrls?.takeIf { it.isNotEmpty() }?.let { return it }
    val raw = candidateUrls()
    val now = System.currentTimeMillis()
    return raw.withIndex().sortedWith(
        compareBy(
            { (_, url) ->
                val stat = hostLatencyCache[hostKey(url)]?.takeIf { now - it.checkedAt < HOST_STAT_TTL_MS }
                when {
                    stat == null -> 1
                    stat.working -> 0
                    else -> 2
                }
            },
            { (_, url) ->
                val stat = hostLatencyCache[hostKey(url)]?.takeIf { now - it.checkedAt < HOST_STAT_TTL_MS }
                if (stat != null && stat.working) stat.latencyMs else Long.MAX_VALUE
            },
            { (idx, _) -> idx }
        )
    ).map { it.value }
}

// Benchmarks primary + all mirrors in parallel on background dispatchers and
// updates both masterCache (fastest working mirror first, others kept as
// backups) and hostLatencyCache (so cold episodes benefit immediately).
private fun launchMirrorProbe(pageUrl: String, stream: PlayStream) {
    if (stream.rankedUrls != null) return
    val candidates = stream.candidateUrls()
    if (candidates.size <= 1 && stream.bestQuality != null && stream.languages.isNotEmpty()) return
    if (!probingMirrors.add(pageUrl)) return

    bgScope.launch {
        try {
            data class ProbeResult(
                val url: String,
                val index: Int,
                val playlist: String?,
                val latencyMs: Long,
            )

            val results = coroutineScope {
                candidates.mapIndexed { idx, candidate ->
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        val body = withTimeoutOrNull(MIRROR_PROBE_TIMEOUT_MS) {
                            try {
                                app.get(candidate, referer = pageUrl, timeout = 3L).text
                                    .takeIf { it.contains("#EXTM3U") }
                            } catch (e: Exception) {
                                null
                            }
                        }
                        val dt = System.currentTimeMillis() - t0
                        recordHostStat(candidate, body != null, dt)
                        ProbeResult(candidate, idx, body, dt)
                    }
                }.awaitAll()
            }

            val working = results.filter { it.playlist != null }.sortedBy { it.latencyMs }
            val failed = results.filter { it.playlist == null }.sortedBy { it.index }
            val ranked = (working + failed).map { it.url }

            val firstPlaylist = working.firstOrNull()?.playlist
            val entry = cachedMasterEntry(pageUrl) ?: (System.currentTimeMillis() to stream)
            val current = entry.second
            val resolvedBest = current.bestQuality ?: firstPlaylist?.let { bestVariantQuality(it) }
            val resolvedLangs = current.languages.ifEmpty {
                firstPlaylist?.let { audioLanguages(it) }.orEmpty()
            }
            cacheMaster(
                pageUrl,
                current.copy(
                    bestQuality = resolvedBest,
                    languages = resolvedLangs,
                    rankedUrls = ranked,
                ),
                timestamp = entry.first,
            )
            Log.d(
                TAG,
                "mirrors ranked for ${pageUrl.substringAfterLast('/')}: " +
                    working.joinToString { "${hostKey(it.url)}=${it.latencyMs}ms" }
            )
        } finally {
            probingMirrors.remove(pageUrl)
        }
    }
}

// Starts unlocking the stream + ranking mirrors in the background right when a
// title's detail page loads, using the HTML/payload already fetched by load().
fun warmPlayStream(
    pageUrl: String,
    playObject: String?,
    sealKeyHint: String? = null,
    preParsedPlay: PaPlay? = null,
) {
    if (playObject.isNullOrBlank()) return
    cachedMaster(pageUrl)?.let { existing ->
        launchMirrorProbe(pageUrl, existing)
        return
    }
    getOrStartUnlock(pageUrl) {
        cachedMaster(pageUrl)?.also {
            launchMirrorProbe(pageUrl, it)
            return@getOrStartUnlock it
        }
        unlockMaster(
            html = null,
            playObject = playObject,
            sealKeyHint = sealKeyHint,
            preParsedPlay = preParsedPlay,
        )?.also { stream ->
            cacheMaster(pageUrl, stream)
            launchMirrorProbe(pageUrl, stream)
        }
    }
}

// Returns the unlocked HLS master without blocking on playlist/mirror checks.
suspend fun resolvePlayStream(pageUrl: String): PlayStream? {
    cachedMaster(pageUrl)?.let { existing ->
        launchMirrorProbe(pageUrl, existing)
        return existing
    }
    inFlightUnlocks[pageUrl]?.let { pending ->
        return pending.await()
    }
    return getOrStartUnlock(pageUrl) {
        cachedMaster(pageUrl)?.also {
            launchMirrorProbe(pageUrl, it)
            return@getOrStartUnlock it
        }
        val html = try {
            app.get(pageUrl, timeout = 20L).text
        } catch (e: Exception) {
            Log.d(TAG, "page fetch failed for $pageUrl: ${e.javaClass.simpleName}")
            return@getOrStartUnlock null
        }
        unlockMaster(html)?.also { stream ->
            cacheMaster(pageUrl, stream)
            launchMirrorProbe(pageUrl, stream)
        }
    }.await()
}

// Swap the host for one the payload published, keeping the signed path. Used
// only when the primary host will not serve the master.
fun PlayStream.onMirror(index: Int): String? {
    val host = mirrors.getOrNull(index) ?: return null
    val path = master.substringAfter("://").substringAfter("/", "")
    if (path.isBlank()) return null
    return "${host.trimEnd('/')}/$path"
}

private val streamInfRegex = Regex("#EXT-X-STREAM-INF:([^\\r\\n]*)")
private val stableVariantIdRegex = Regex("STABLE-VARIANT-ID=\"?(\\d{3,4})[pP]")
private val resolutionRegex = Regex("RESOLUTION=(\\d+)x(\\d+)")
private val audioMediaRegex =
    Regex("#EXT-X-MEDIA:TYPE=AUDIO[^\\r\\n]*?NAME=\"([^\"]+)\"")

// These masters are letterboxed: the 1080p rendition is advertised as
// 1920x1016 and the 720p one as 1280x676, so the height is not the name the
// site (or the user) knows the rendition by. Trust STABLE-VARIANT-ID, which
// carries the real label, and fall back to the width.
private fun variantQuality(attributes: String): Int? {
    stableVariantIdRegex.find(attributes)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    val resolution = resolutionRegex.find(attributes) ?: return null
    val width = resolution.groupValues[1].toIntOrNull() ?: return null
    val height = resolution.groupValues[2].toIntOrNull()
    return when {
        width >= 3600 -> 2160
        width >= 2400 -> 1440
        width >= 1800 -> 1080
        width >= 1200 -> 720
        width >= 800 -> 480
        width >= 600 -> 360
        else -> height
    }
}

fun bestVariantQuality(masterPlaylist: String): Int? =
    streamInfRegex.findAll(masterPlaylist)
        .mapNotNull { variantQuality(it.groupValues[1]) }
        .maxOrNull()

// Audio is a separate rendition group, so these are the names the player's
// Track menu will show. Read them only to put the same list on the source row,
// collapsing the "Hindi (5.1)"/"Hindi" pairs into one entry per language.
fun audioLanguages(masterPlaylist: String): List<String> =
    audioMediaRegex.findAll(masterPlaylist)
        .map { it.groupValues[1].substringBefore(" (").trim() }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()

fun qualityOrUnknown(quality: Int?): Int = quality ?: Qualities.Unknown.value
