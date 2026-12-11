package com.liskovsoft.sharedutils.cronet

import android.content.Context
import androidx.annotation.OptIn
import com.liskovsoft.sharedutils.mylogger.Log
import java.io.File
import java.util.concurrent.Executors
import org.chromium.net.CronetEngine
import org.chromium.net.DnsOptions
import org.chromium.net.ExperimentalCronetEngine
import org.chromium.net.RequestFinishedInfo
import org.chromium.net.impl.NativeCronetProvider

object CronetManager {
    private val TAG = CronetManager::class.java.simpleName
    /**
     * In the app's no-backup dir: Cronet's own data, its host cache among it (see newBuilder). Not in its cache dir: the app empties
     * that on each exit with Back (ViewManager#clearCaches), and the cache kept across runs would never reach the next.
     */
    private const val STORAGE_DIR = "cronet"
    /**
     * A new lookup of a name whose cached answer expired that takes longer is answered from the cache (see newDnsOptions). One the
     * system's cache answers takes a few ms.
     */
    private const val STALE_DNS_FRESH_LOOKUP_MS = 100L
    /**
     * At most this long past its expiry, a cached answer is taken (see newDnsOptions)
     */
    private const val STALE_DNS_MAX_EXPIRED_MS = 24 * 60 * 60 * 1_000L
    /**
     * Of the engine's making: one thread makes it, the others wait for it (see warmUp)
     */
    private val lock = Any()
    @Volatile
    private var engine: CronetEngine? = null
    // Under the lock
    private var isWarmUpStarted = false
    @Volatile
    private var requestFinishedListener: RequestFinishedListener? = null

    /**
     * Told of each of the engine's requests that ended, with its metrics: when its lookup, connect, TLS handshake and answer were, a
     * reused connection, the protocol (see RequestFinishedInfo). On a thread of its own.
     */
    fun interface RequestFinishedListener {
        fun onRequestFinished(info: RequestFinishedInfo)
    }

    /**
     * E.g. the app's diagnostics, which time the player's requests (see Connections in the app). The engine tells each request once
     * it's made with a listener of its own (see makeEngine), which goes to this one, so it can be set any time: null for none.
     */
    @JvmStatic
    fun setRequestFinishedListener(listener: RequestFinishedListener?) {
        requestFinishedListener = listener
    }

    /**
     * Makes the engine ahead, on a thread of its own: making it loads its native library, which the run's first video did on the main
     * thread while it opened (6EZTNXBF: 833 ms of a start's media source, 16-38 ms for the others). Once a run. A call for the engine
     * meanwhile waits for it, no longer than it took to make it itself.
     */
    @JvmStatic
    fun warmUp(context: Context) {
        synchronized(lock) {
            if (engine != null || isWarmUpStarted) {
                return
            }

            isWarmUpStarted = true
        }

        val appContext = context.applicationContext

        Thread({
            try {
                getEngine(appContext)
            } catch (e: Throwable) {
                // Made when it's asked for, as before: what fails there is told there
                Log.e(TAG, "Can't make the engine ahead: " + e.message)
            }
        }, "CronetWarmUp").apply {
            isDaemon = true
            start()
        }
    }

    @JvmStatic
    fun getEngine(context: Context): CronetEngine? {
        engine?.let { return it }

        return synchronized(lock) { makeEngine(context) }
    }

    /**
     * The engine when it's made already, null when it isn't: not made for the asking, as getEngine does (see CronetHostWarmUp)
     */
    @JvmStatic
    fun peekEngine(): CronetEngine? = engine

    /**
     * Under the lock
     */
    private fun makeEngine(context: Context): CronetEngine? {
        if (engine == null) {
            //val wrapper = CronetEngineWrapper(context)
            //engine = wrapper.cronetEngine

            //engine = CronetEngine.Builder(context)
            //    .enableQuic(true)
            //    .enableHttp2(true)
            //    .enableBrotli(true)
            //    .build()

            try {
                // Cache dir for QUIC cache support.
                // NOTE: the caching is mainly intended to fix the bot guard check errors (e.g. auto-translated subtitles).
                // NOTE: Cronet QUIC/HTTP cache is not suitable here. Use ExoPlayer CacheDataSource for media/subtitle caching instead.
                // More info: https://github.com/yuliskov/SharedModules/pull/11
                //val cacheDir = File(context.cacheDir, "StCronet")
                //cacheDir.mkdirs()

                val built = try {
                    newBuilder(context, true).build()
                } catch (e: RuntimeException) {
                    // E.g. its storage path refused ("Disk cache storage path already in use"): made as before, the host cache kept
                    // in memory only by the lookups of this run
                    Log.e(TAG, "Can't make the engine with its host cache kept: " + e.message)
                    newBuilder(context, false).build()
                }

                engine = built.also { addRequestFinishedListener(it) }
            } catch (e: UnsatisfiedLinkError) {
                // Fatal Exception: java.lang.UnsatisfiedLinkError
                // Cannot load library: soinfo_relocate(linker.cpp:982): cannot locate symbol "getauxval" referenced by "libcronet.101.0.4951.41.so".
                e.printStackTrace()
                Log.e(TAG, e.message)
            }
        }

        return engine
    }

    /**
     * @param withHostCache the host cache kept on disk, its lookups answered from it once they expire (see newDnsOptions)
     */
    @OptIn(DnsOptions.Experimental::class)
    private fun newBuilder(context: Context, withHostCache: Boolean): CronetEngine.Builder {
        val builder = NativeCronetProvider(context).createBuilder()

        builder
            .enableQuic(true)
            .enableHttp2(true)
            .enableBrotli(true)
            //.setStoragePath(cacheDir.absolutePath) // cache dir
            //.enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK_NO_HTTP, 2 * 1024 * 1024) // cache size
            //.addQuicHint("youtube.com", 80, 80)

        // Do these tweaks have negative side effects? (StaleDNS is on, see newDnsOptions)
        //if (builder is ExperimentalCronetEngine.Builder) {
        //    val experimentalOptions = """
        //        {
        //            "AsyncResolver": {
        //                "enable_async_resolver": true
        //            },
        //            "QUIC": {
        //                "delay_tcp_race": true,
        //                "estimate_initial_rtt": true,
        //                "max_server_configs_stored_in_properties": 8,
        //                "idle_connection_timeout_seconds": 30,
        //                "goaway_sessions_on_ip_change": true,
        //                "initial_rtt_for_handshake_milliseconds": 100,
        //                "allow_other_network_reuse": true
        //            }
        //        }
        //    """.trimIndent()
        //
        //    builder.setExperimentalOptions(experimentalOptions)
        //}

        if (!withHostCache) {
            return builder
        }

        // Only Cronet's own data (its host cache and what it knows of the servers' protocols): the HTTP cache stays off, see above
        val storageDir = getStorageDir(context)

        if (storageDir != null) {
            builder.setStoragePath(storageDir.absolutePath)
        }

        builder.setDnsOptions(newDnsOptions(storageDir != null))

        return builder
    }

    /**
     * A lookup of a name looked up before is answered from the host cache once it expired, when a new one takes longer than
     * STALE_DNS_FRESH_LOOKUP_MS; the new one goes on and updates the cache. The cache is kept on disk, for the next runs. Q9Z128AF:
     * Cronet's lookup of the video's googlevideo host took 0.3-2.0 s in 20 starts (17.4 s), 11 of them a host resolved before, 7 in an
     * earlier run. Not across networks (see DnsOptions.StaleDnsOptions#allowCrossNetworkUsage): another one may answer otherwise.
     *
     * @param persist the cache is kept on disk: the engine has a storage path
     */
    @OptIn(DnsOptions.Experimental::class)
    private fun newDnsOptions(persist: Boolean): DnsOptions {
        return DnsOptions.builder()
            .enableStaleDns(true)
            .setStaleDnsOptions(
                DnsOptions.StaleDnsOptions.builder()
                    .setFreshLookupTimeoutMillis(STALE_DNS_FRESH_LOOKUP_MS)
                    .setMaxExpiredDelayMillis(STALE_DNS_MAX_EXPIRED_MS)
                    .build()
            )
            .persistHostCache(persist)
            .build()
    }

    /**
     * Of Cronet's own data (see newBuilder), null when it can't be made: the cache isn't kept then
     */
    private fun getStorageDir(context: Context): File? {
        return try {
            // Cronet takes only an existing dir (IllegalArgumentException)
            File(context.noBackupFilesDir, STORAGE_DIR).also { it.mkdirs() }.takeIf { it.isDirectory }
        } catch (e: SecurityException) {
            Log.e(TAG, "Can't make Cronet's storage dir: " + e.message)
            null
        }
    }

    /**
     * From the engine's first request: the metrics of a request are gathered only when the engine has a listener as it starts. The
     * listener's thread is one of its own: Cronet's network thread isn't held up.
     */
    private fun addRequestFinishedListener(engine: CronetEngine) {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "CronetRequestFinished").apply { isDaemon = true }
        }

        try {
            engine.addRequestFinishedListener(object : RequestFinishedInfo.Listener(executor) {
                override fun onRequestFinished(requestInfo: RequestFinishedInfo) {
                    try {
                        requestFinishedListener?.onRequestFinished(requestInfo)
                    } catch (e: RuntimeException) {
                        // The request is done with: only its metrics are lost
                        Log.e(TAG, "Request finished listener failed: " + e.message)
                    }
                }
            })
        } catch (e: RuntimeException) {
            // E.g. an engine that can't tell them: its requests go on untimed
            Log.e(TAG, "Can't listen to the engine's requests: " + e.message)
            executor.shutdown()
        }
    }
}
