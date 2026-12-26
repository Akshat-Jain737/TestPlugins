package com.vegaplay

import android.util.Base64
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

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

data class PlayStream(
    val master: String,
    val mirrors: List<String> = emptyList(),
)

// Resolving costs a proof-of-work plus a page fetch, so re-opening the same
// episode should not pay it twice. The URLs are signed and time-limited, hence
// the short TTL: a cached master that outlives its signature is worse than no
// cache at all.
private const val MASTER_TTL_MS = 4 * 60 * 1000L
private val masterCache = ConcurrentHashMap<String, Pair<Long, PlayStream>>()

private fun cacheMaster(pageUrl: String, stream: PlayStream) {
    val now = System.currentTimeMillis()
    // A TTL alone never frees anything, it only makes an entry unreadable.
    masterCache.entries.removeAll { it.value.first < now - MASTER_TTL_MS }
    masterCache[pageUrl] = now to stream
}

private fun cachedMaster(pageUrl: String): PlayStream? =
    masterCache[pageUrl]?.takeIf {
        System.currentTimeMillis() - it.first < MASTER_TTL_MS
    }?.second

private fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

private fun hexToBytes(hex: String): ByteArray? =
    if (hex.length % 2 != 0) null else try {
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    } catch (e: Exception) {
        null
    }

// Find the smallest n where sha256(salt + n) matches the published digest. The
// page farms this out to web workers; one JVM thread is comfortably enough.
// One MessageDigest is reused across the whole search -- allocating 150k of
// them, and 150k concatenated strings, is most of the cost otherwise.
private fun solveNonce(salt: String, target: ByteArray, max: Int): Int? {
    val digest = MessageDigest.getInstance("SHA-256")
    val saltBytes = salt.toByteArray(Charsets.US_ASCII)
    val ceiling = minOf(max, MAX_NONCE_SEARCH)
    for (n in 0..ceiling) {
        digest.update(saltBytes)
        digest.update(n.toString().toByteArray(Charsets.US_ASCII))
        val candidate = digest.digest()
        // Cheap reject first: one byte rules out 255 of every 256 candidates.
        if (candidate[0] == target[0] && candidate.contentEquals(target)) return n
    }
    return null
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

private suspend fun unlockMaster(html: String): PlayStream? {
    // Scope the scan to the payload object. "k" is a one-letter key and the
    // page is 180 KB of mostly unrelated script; matching it anywhere in there
    // is an accident waiting for the first other object that has one.
    val payloadObject = extractJsObject(html, "__PA_PLAY__") ?: html
    val box = readLockBox(payloadObject)
    val sealKey = sealKeyRegex.find(html)?.groupValues?.get(1) ?: DEFAULT_SEAL_KEY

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
                        return PlayStream(master, mirrors)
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
            return PlayStream(it)
        }

    Log.d(TAG, "unlock: nothing playable (k.v=${box?.version}, ${html.length}B)")
    return null
}

// Fetches a watch/episode page and returns the HLS master behind it.
suspend fun resolvePlayStream(pageUrl: String): PlayStream? {
    cachedMaster(pageUrl)?.let { return it }
    val html = try {
        app.get(pageUrl, timeout = 20L).text
    } catch (e: Exception) {
        Log.d(TAG, "page fetch failed for $pageUrl: ${e.javaClass.simpleName}")
        return null
    }
    return unlockMaster(html)?.also { cacheMaster(pageUrl, it) }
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
