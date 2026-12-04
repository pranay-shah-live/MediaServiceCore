package com.liskovsoft.youtubeapi.app.potokennp2

import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenResult
import com.liskovsoft.sharedutils.helpers.DeviceHelpers
import com.liskovsoft.sharedutils.mylogger.Log
import com.liskovsoft.youtubeapi.app.AppService
import com.liskovsoft.youtubeapi.app.PlaybackIdentity
import com.liskovsoft.youtubeapi.app.potokennp2.generators.PoTokenWebView
import com.liskovsoft.youtubeapi.app.potokennp2.core.BadWebViewException
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenException
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenGenerator
import com.liskovsoft.youtubeapi.app.potokennp2.misc.runOnMainThreadSync
import com.liskovsoft.youtubeapi.app.potokennp2.visitor.VisitorService

internal object WebPoTokenProvider {
    val TAG = WebPoTokenProvider::class.simpleName
    private val webViewSupported by lazy { DeviceHelpers.isWebViewSupported() }
    @Volatile
    private var webViewBadImpl = false // whether the system has a bad WebView implementation

    private object WebPoTokenGenLock
    // Volatile: [peekSessionVisitorData] reads it without the lock while a recreate is in flight.
    @Volatile
    private var webPoTokenVisitorData: String? = null
    private var webPoTokenStreamingPot: String? = null
    private var webPoTokenGenerator: PoTokenGenerator? = null
    @Volatile
    private var expirationMs: Long = -1
    
    var poTokenFactory: PoTokenGenerator.Factory? = null
    
    fun getPoToken(videoId: String): PoTokenResult? {
        if (!isPotSupported()) {
            return null
        }

        try {
            return getPoToken(videoId = videoId, forceRecreate = false)
        } catch (e: RuntimeException) {
            // RxJava's Single wraps exceptions into RuntimeErrors, so we need to unwrap them here
            when (val cause = e.cause) {
                is BadWebViewException -> {
                    Log.e(TAG, "Could not obtain poToken because WebView is broken", e)
                    webViewBadImpl = true
                    return null
                }
                null -> throw e
                else -> throw cause // includes PoTokenException
            }
        } catch (e: LinkageError) {
            // NoClassDefFoundError and friends: the poToken code touched a platform API that
            // this (older) device does not provide. An Error is not an Exception, so without
            // this branch it escapes every caller and kills the whole video info lookup.
            // Treat it like a broken WebView so we stop retrying and fall back gracefully.
            Log.e(TAG, "Could not obtain poToken because of a missing platform API", e)
            webViewBadImpl = true
            return null
        }
    }

    /**
     * @param forceRecreate whether to force the recreation of [webPoTokenGenerator], to be used in
     * case the current [webPoTokenGenerator] threw an error last time
     * [PoTokenGenerator.generatePoToken] was called
     */
    private fun getPoToken(videoId: String, forceRecreate: Boolean): PoTokenResult {
        // just a helper class since Kotlin does not have builtin support for 4-tuples
        data class Quadruple<T1, T2, T3, T4>(val t1: T1, val t2: T2, val t3: T3, val t4: T4)

        val (poTokenGenerator, visitorData, streamingPot, hasBeenRecreated) =
            synchronized(WebPoTokenGenLock) {
                val shouldRecreate = webPoTokenGenerator == null || webPoTokenVisitorData == null || webPoTokenStreamingPot == null ||
                   forceRecreate || isPotExpired()

                if (shouldRecreate) {
                    // NEWTUBE(visitor): why this session is being (re)built, captured before the
                    // state below changes - see logWebPotSession.
                    val startedMs = SystemClock.elapsedRealtime()
                    val reason = webPotSessionReason(
                        hadGenerator = webPoTokenGenerator != null,
                        forceRecreate = forceRecreate,
                        rotation = forceFreshVisitor || PlaybackIdentity.isRerollPending(),
                        stateCleared = webPoTokenVisitorData == null || webPoTokenStreamingPot == null
                    )
                    val previousAgeMs =
                        if (webPoTokenSessionBuiltAtMs >= 0) startedMs - webPoTokenSessionBuiltAtMs else -1
                    val visitorSource: String

                    // NEWTUBE(anonymous-recs): bind the whole web-pot session to the app's
                    // persistent visitor instead of minting a throwaway one per session. The
                    // watch-time pings credit whatever visitor the /player call used; with a
                    // throwaway, signed-out history fragments across dead identities and the
                    // anonymous Home never personalizes. Pot, /player and streaming URLs still
                    // share ONE visitor (the deep-range-403 invariant from the Pixel round -
                    // see PoTokenGate.getWebVisitorDataForPlayer). Fallback keeps the old
                    // behavior when AppInfo hasn't produced a visitor yet.
                    // Rotation inverts the preference for exactly one recreate: mint a brand new
                    // visitor and only fall back to the persistent one if minting fails, so a
                    // challenged identity is genuinely left behind rather than re-adopted.
                    // Publish the fresh visitor BEFORE disarming the rotation: peekSessionVisitorData
                    // reads both without this lock, and in between it would hand out the very
                    // identity being rotated away from.
                    // NEWTUBE(playback-identity): a re-roll armed before a restart mints here too.
                    if (forceFreshVisitor || PlaybackIdentity.isRerollPending()) {
                        Log.d(TAG, "Rotating web visitor after a bot challenge")
                        val fresh = VisitorService.getVisitorData()
                        visitorSource = if (fresh != null) "visitor-api" else "app"
                        webPoTokenVisitorData = fresh ?: AppService.instance().visitorData
                        forceFreshVisitor = false
                        // NEWTUBE(playback-identity): completes a playback re-roll's log line (and
                        // keeps the identity when that switch is on); a no-op for anything else.
                        PlaybackIdentity.onFreshVisitorAdopted(fresh)
                    } else {
                        // NEWTUBE(playback-identity): a kept re-rolled identity, else the app's.
                        val kept = PlaybackIdentity.keptVisitor()
                        val persistent = kept ?: AppService.instance().visitorData
                        visitorSource = if (kept != null) "kept" else if (persistent != null) "app" else "visitor-api"
                        webPoTokenVisitorData = persistent ?: VisitorService.getVisitorData()
                    }

                    // close the current webPoTokenGenerator on the main thread
                    // Fixes NullPointerException: android.webkit.WebViewClassic.clearHistory (WebViewClassic.java:3670)
                    release()

                    // NEWTUBE(pot-wv4): set when the selected generator failed and PoTokenWebView was
                    // built instead, so the session line says it is the fallback.
                    var fallbackFields = ""

                    expirationMs = webPoTokenGenerator!!.expirationMs

                    // The streaming poToken needs to be generated exactly once before generating
                    // any other (player) tokens.
                    webPoTokenStreamingPot = webPoTokenGenerator!!
                        .generatePoToken(webPoTokenVisitorData!!)
                }

                return@synchronized Quadruple(
                    webPoTokenGenerator!!,
                    webPoTokenVisitorData!!,
                    webPoTokenStreamingPot!!,
                    shouldRecreate
                )
            }

        val mintStartedMs = SystemClock.elapsedRealtime()
        val playerPot = try {
            // Not using synchronized here, since poTokenGenerator would be able to generate
            // multiple poTokens in parallel if needed. The only important thing is for exactly one
            // visitorData/streaming poToken to be generated before anything else.
            if (videoId.isEmpty()) "" else poTokenGenerator.generatePoToken(videoId).also {
                // NEWTUBE(pot-wv4): the content token's length and mint time. The length is a
                // secret-free hint of which flow minted it (old flow 204-460 chars in 8 mints,
                // upstream reports ~120 for PoTokenWebView4); descriptive, not an invariant.
                android.util.Log.d("NetPath", "web-pot-mint kind=content potLen=" + it.length
                        + " ms=" + (SystemClock.elapsedRealtime() - mintStartedMs)
                        + " generator=" + poTokenGenerator.javaClass.simpleName)
            }
        } catch (throwable: Throwable) {
            if (hasBeenRecreated) {
                // the poTokenGenerator has just been recreated (and possibly this is already the
                // second time we try), so there is likely nothing we can do
                throw throwable
            } else {
                // retry, this time recreating the [webPoTokenGenerator] from scratch;
                // this might happen for example if NewPipe goes in the background and the WebView
                // content is lost
                Log.e(TAG, "Failed to obtain poToken, retrying", throwable)
                return getPoToken(videoId = videoId, forceRecreate = true)
            }
        }

        Log.d(
            TAG,
            "poToken for $videoId: playerPot=$playerPot, " +
                    "streamingPot=$streamingPot, visitor_data=$visitorData"
        )

        return PoTokenResult(videoId, visitorData, playerPot, streamingPot)
    }

    fun isPotExpired() = System.currentTimeMillis() > expirationMs

    fun isPotSupported() = webViewSupported && !webViewBadImpl

    /** Clears all state, including the generator and cached tokens. The next call regenerates everything. */
    fun reset() {
        synchronized(WebPoTokenGenLock) {
            webPoTokenVisitorData = null
            webPoTokenStreamingPot = null
            expirationMs = -1
            release()
        }
    }

    /** Frees the generator to reduce memory. Cached values are kept; the generator is recreated on demand. */
    fun release() {
        synchronized(WebPoTokenGenLock) {
            val old = webPoTokenGenerator
            webPoTokenGenerator = null
            old?.let { runOnMainThreadSync(3) { it.close() } }
        }
    }
}

/**
 * NEWTUBE(visitor): why a web-pot session is being (re)built. Precedence: nothing built yet, a
 * mint failed on the current generator, a rotation was armed, the state was cleared by a reset
 * (PoTokenGate.resetCache - e.g. playback recovery), otherwise the generator expired.
 */
internal fun webPotSessionReason(
    hadGenerator: Boolean,
    forceRecreate: Boolean,
    rotation: Boolean,
    stateCleared: Boolean
): String = when {
    !hadGenerator -> "initial"
    forceRecreate -> "mint-failed"
    rotation -> "rotation"
    stateCleared -> "reset"
    else -> "expired"
}

/**
 * NEWTUBE(pot-wv4): the generator class a factory builds, for NetPath. Every factory is its
 * generator's companion object (`PoTokenWebView4.Companion` -> `PoTokenWebView4`).
 */
internal fun generatorName(factory: PoTokenGenerator.Factory): String =
    factory.javaClass.enclosingClass?.simpleName ?: factory.javaClass.simpleName
