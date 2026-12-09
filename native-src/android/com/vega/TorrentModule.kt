package com.vega

import android.util.Log
import com.facebook.react.bridge.*
import org.libtorrent4j.*
import org.libtorrent4j.alerts.*
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TorrentModule(reactContext: ReactApplicationContext) : ReactContextBaseJavaModule(reactContext) {

    companion object {
        private const val TAG = "TorrentModule"
        private const val STREAM_STARTUP_BYTES = 8L * 1024L * 1024L
        // When resuming, only the container header is needed from the start of the file.
        private const val RESUME_HEADER_BYTES = 2L * 1024L * 1024L
        // MKV Cues and a trailing MP4 moov live here; players read them before playing.
        private const val STREAM_TAIL_BYTES = 2L * 1024L * 1024L
        // Many magnets from providers carry no trackers, which leaves peer discovery to
        // the DHT alone. These public trackers find peers in a few seconds. Torrentio
        // drops a release's own trackers, so RuTracker's and Rutor's announce URLs are
        // added too: most of their swarms are behind them.
        private val PUBLIC_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://open.tracker.cl:1337/announce",
            "udp://tracker.qu.ax:6969/announce",
            "udp://tracker.theoks.net:6969/announce",
            "udp://tracker.tryhackx.org:6969/announce",
            "udp://tracker-udp.gbitt.info:80/announce",
            "udp://tracker.gmi.gd:6969/announce",
            "http://tracker.dler.org:6969/announce",
            "udp://retracker01-msk-virt.corbina.net:80/announce",
            "udp://opentor.net:6969",
            "http://retracker.local/announce",
            "http://bt.t-ru.org/ann?magnet",
            "http://bt2.t-ru.org/ann?magnet"
        )
        // A stream whose peers send nothing is nudged the way re-opening the source
        // used to fix it: first a fresh announce, then new peer connections.
        private const val WATCHDOG_INTERVAL_MS = 2_000L
        // A swarm that sends torrent info does so within seconds; a stuck attempt is
        // added again (from JS), which on its own was what re-opening the source did.
        private const val METADATA_TIMEOUT_SECONDS = 30
        // Swarm probe: DHT get_peers for every listed release, twice, since a single
        // lookup on a fresh routing table misses some live swarms.
        private const val PROBE_ROUND_MS = 3_500L
        private const val PROBE_ROUNDS = 2
        private const val PROBE_BOOTSTRAP_MS = 6_000L
        private const val STALL_REANNOUNCE_MS = 10_000L
        private const val STALL_RECONNECT_MS = 30_000L
        private const val REANNOUNCE_GAP_MS = 20_000L
        private const val RECONNECT_GAP_MS = 45_000L
        private var sessionManager: SessionManager? = null
        private var streamServer: TorrentStreamServer? = null
        private val torrentHandles = ConcurrentHashMap<String, TorrentHandle>()
        private val torrentSavePaths = ConcurrentHashMap<String, String>()
        private val torrentOutputPaths = ConcurrentHashMap<String, String>()
        private val health = ConcurrentHashMap<String, StreamHealth>()
        // libtorrent removes torrents asynchronously. Adding the same hash right after
        // a delete (a retry) must not pick up the handle that is about to disappear.
        private val removing = ConcurrentHashMap<String, Long>()
        private val userPaused = ConcurrentHashMap.newKeySet<String>()
        private var watchdog: java.util.concurrent.ScheduledExecutorService? = null
        @Volatile private var sessionStartedAt = 0L
        // Swarm monitor: releases added while a source list is open, each downloading
        // the start of its video, to show their real peers and speed.
        private const val TEST_BYTES = 24L * 1024L * 1024L
        private val testing = ConcurrentHashMap<String, Long>()
        private val monitored = ConcurrentHashMap<String, MonitorSample>()
        // Public trackers asked for live seeder counts (BEP 15 UDP scrape).
        private val SCRAPE_TRACKERS = listOf(
            "tracker.opentrackr.org" to 1337, "open.stealth.si" to 80, "tracker.torrent.eu.org" to 451,
            "exodus.desync.com" to 6969, "open.demonii.com" to 1337, "tracker.qu.ax" to 6969,
            "opentor.net" to 6969, "retracker01-msk-virt.corbina.net" to 80,
        )
        // Monitored releases the player picked; stopping the monitor leaves them running.
        private val claimed = ConcurrentHashMap.newKeySet<String>()
    }

    override fun getName(): String = "TorrentModule"

    private fun streamCacheDir(): File = File(reactApplicationContext.cacheDir, "torrents")

    private fun legacyStreamDir(): File = File(reactApplicationContext.filesDir, "torrents")

    private fun hasActiveTorrentIn(dir: File): Boolean {
        val dirPath = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
        val prefix = dirPath + File.separator
        return torrentSavePaths.values.any { saved ->
            val savedPath = try { File(saved).canonicalPath } catch (_: Exception) { saved }
            savedPath == dirPath || savedPath.startsWith(prefix)
        }
    }

    private fun cleanupStaleStreamDirs() {
        for (dir in listOf(legacyStreamDir(), streamCacheDir())) {
            if (dir.exists() && !hasActiveTorrentIn(dir)) {
                try {
                    dir.deleteRecursively()
                } catch (e: Exception) {
                    VegaLog.w(TAG, "Failed to clean stale torrent dir ${dir.absolutePath}", e)
                }
            }
        }
    }

    private fun ensureSession(): SessionManager {
        sessionManager?.let { if (it.isRunning) return it }

        val sm = SessionManager(false)
        val sp = SettingsPack()
        sp.setEnableDht(true)
        sp.setEnableLsd(true)
        // A system-chosen port: networks that throttle BitTorrent's well-known 6881-6891
        // drop the UDP replies the DHT and trackers depend on, so magnets never find peers.
        sp.listenInterfaces("0.0.0.0:0")
        sp.setDhtBootstrapNodes("router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.aelitis.com:6881")
        // Streaming waits on single pieces, so a slow peer must not hold a block for
        // libtorrent's default 20 s (piece) or 60 s (request) before it is re-requested.
        // Shorter limits (6 s / 12 s before) snubbed ordinary mobile peers: a snubbed
        // peer gets one request at a time, which kept whole swarms slow.
        sp.setInteger(settings_pack.int_types.piece_timeout.swigValue(), 12)
        sp.setInteger(settings_pack.int_types.request_timeout.swigValue(), 25)
        sp.setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 7)
        // Deeper request pipelines for fast peers on high-latency mobile links.
        sp.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 1500)
        // Streams are not auto-managed (see takeControl); downloads still are, and
        // libtorrent's default of 3 active ones queued new torrents behind stale ones.
        sp.setInteger(settings_pack.int_types.active_downloads.swigValue(), 12)
        sp.setInteger(settings_pack.int_types.active_limit.swigValue(), 30)
        // The default 8 KB/s DHT budget would spread a swarm probe of a hundred
        // releases over a minute.
        sp.setInteger(settings_pack.int_types.dht_upload_rate_limit.swigValue(), 64_000)
        // Connect to more peers right after adding, so the first pieces arrive sooner.
        sp.setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 60)
        sp.setInteger(settings_pack.int_types.connection_speed.swigValue(), 60)
        sp.setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), false)
        sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
        sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
        // mmapped files fault with SIGBUS when they are truncated or replaced behind
        // libtorrent's back (cache cleanup, user delete, storage manager). Regular
        // pread/pwrite returns a clean error instead of killing the process.
        sp.setInteger(settings_pack.int_types.mmap_file_size_cutoff.swigValue(), Int.MAX_VALUE)

        // Network-level outcomes; without them a magnet that never gets peers says nothing.
        sm.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(alert: Alert<*>) {
                when (alert) {
                    is ListenSucceededAlert, is ListenFailedAlert, is UdpErrorAlert, is DhtErrorAlert,
                    is DhtBootstrapAlert, is TrackerErrorAlert, is TrackerReplyAlert ->
                        VegaLog.d(TAG, "Session ${alert.type()}: ${alert.message()}")
                }
            }
        })
        sm.start(SessionParams(sp))
        sessionStartedAt = System.currentTimeMillis()
        sessionManager = sm
        cleanupStaleStreamDirs()
        VegaLog.d(TAG, "SessionManager started, running=${sm.isRunning}")
        ensureWatchdog()
        return sm
    }

    // Auto-managed torrents beyond active_downloads stay paused in libtorrent's queue
    // with no error: a stream looked hung at 0 B/s until the source was opened again.
    private fun takeControl(th: TorrentHandle?) {
        if (th == null || !th.isValid) return
        try {
            th.unsetFlags(TorrentFlags.AUTO_MANAGED)
            th.resume()
        } catch (_: Exception) {}
    }

    private fun ensureWatchdog() {
        if (watchdog != null) return
        val executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "TorrentWatchdog").apply { isDaemon = true }
        }
        executor.scheduleWithFixedDelay({
            try { checkStreams() } catch (e: Throwable) { VegaLog.w(TAG, "Watchdog failed: ${e.message}") }
        }, WATCHDOG_INTERVAL_MS, WATCHDOG_INTERVAL_MS, TimeUnit.MILLISECONDS)
        watchdog = executor
    }

    // Progress is payload bytes received, not verified pieces: a 16 MB piece can take
    // a minute on a slow swarm while data keeps arriving.
    private fun checkStreams() {
        val sm = sessionManager ?: return
        if (!sm.isRunning) return
        val now = System.currentTimeMillis()
        for ((hash, h) in health) {
            val th = try { sm.find(Sha1Hash.parseHex(hash)) } catch (_: Exception) { null }
            if (th == null || !th.isValid) continue
            val st = try { th.status() } catch (_: Exception) { continue }
            val received = st.totalPayloadDownload()
            val idle = hash in userPaused || (st.hasMetadata() && (st.isFinished || st.isSeeding))
            if (received > h.received || idle) {
                h.received = received
                h.lastProgressAt = now
                h.action = ""
                continue
            }
            // Pausing a torrent restarts its session counters.
            if (received < h.received) h.received = received
            val stalled = now - h.lastProgressAt
            val reconnect = stalled >= STALL_RECONNECT_MS && now - h.lastReconnectAt >= RECONNECT_GAP_MS
            val reannounce = stalled >= STALL_REANNOUNCE_MS && now - h.lastReannounceAt >= REANNOUNCE_GAP_MS
            if (!reconnect && !reannounce) continue
            h.recoveries++
            h.lastReannounceAt = now
            VegaLog.w(TAG, "Stream $hash: no data for ${stalled / 1000}s (metadata=${st.hasMetadata()} " +
                "peers=${st.numPeers()} seeds=${st.numSeeds()} known=${st.listPeers()} " +
                "candidates=${st.connectCandidates()} dht=${sm.dhtNodes()}): " +
                if (reconnect) "reconnecting" else "re-announcing")
            try {
                if (reconnect) {
                    h.lastReconnectAt = now
                    h.action = "reconnecting"
                    // A network change leaves the listen and DHT sockets dead.
                    if (sm.dhtNodes() == 0L) sm.reopenNetworkSockets()
                    th.pause()
                    th.resume()
                } else {
                    h.action = "searching"
                }
                th.unsetFlags(TorrentFlags.AUTO_MANAGED)
                th.resume()
                th.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                th.forceDHTAnnounce()
            } catch (e: Exception) {
                VegaLog.w(TAG, "Recovery of $hash failed: ${e.message}")
            }
        }
    }

    private fun ensureServer(): TorrentStreamServer {
        streamServer?.let { return it }
        val server = TorrentStreamServer()
        server.sessionManager = ensureSession()
        // Use a 60s socket read timeout instead of NanoHTTPD's 5s default so keep-alive
        // connections stay alive across pauses and buffering without dropping every 5s.
        server.start(60_000, false)
        streamServer = server
        VegaLog.d(TAG, "Stream server started on port ${server.listeningPort}")
        return server
    }

    private fun withPublicTrackers(magnet: String): String {
        val builder = StringBuilder(magnet)
        for (tracker in PUBLIC_TRACKERS) {
            val encoded = java.net.URLEncoder.encode(tracker, "UTF-8")
            if (!magnet.contains(encoded) && !magnet.contains(tracker)) {
                builder.append("&tr=").append(encoded)
            }
        }
        return builder.toString()
    }

    private fun sanitizeMagnet(magnet: String): String? {
        val trimmed = magnet.trim()
        if (trimmed.length > 8192 || !trimmed.startsWith("magnet:?", ignoreCase = true)) {
            return null
        }
        val params = trimmed.substringAfter('?').split('&')
        if (params.none { it.startsWith("xt=", ignoreCase = true) }) return null
        val kept = ArrayList<String>(params.size)
        for (param in params) {
            if (!param.startsWith("tr=", ignoreCase = true)) {
                kept.add(param)
                continue
            }
            val raw = param.substring(3)
            val decoded = try {
                java.net.URLDecoder.decode(raw, "UTF-8")
            } catch (_: Exception) {
                continue
            }
            if (isSafeTrackerUrl(decoded)) {
                kept.add("tr=" + java.net.URLEncoder.encode(decoded, "UTF-8"))
            }
        }
        if (kept.isEmpty()) return null
        return "magnet:?" + kept.joinToString("&")
    }

    private fun isSafeTrackerUrl(value: String): Boolean {
        if (value.isEmpty() || value.length > 2048) return false
        return try {
            val uri = URI(value)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https" && scheme != "udp" &&
                scheme != "ws" && scheme != "wss") return false
            val host = uri.host
            if (host.isNullOrEmpty() || host.length > 253) return false
            if (host.any { it.isWhitespace() || it == '/' || it == '\\' }) return false
            val port = uri.port
            if (port != -1 && (port < 1 || port > 65535)) return false
            true
        } catch (_: Exception) {
            false
        }
    }

    @ReactMethod
    fun initEngine(promise: Promise) {
        try {
            val sm = ensureSession()
            val server = ensureServer()
            val result = WritableNativeMap().apply {
                putBoolean("running", sm.isRunning)
                putInt("streamPort", server.listeningPort)
            }
            promise.resolve(result)
        } catch (e: Exception) {
            VegaLog.e(TAG, "initEngine failed", e)
            promise.reject("INIT_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun addTorrent(magnetOrUrl: String, outputFolder: String?, fileName: String?, promise: Promise) {
        Thread {
            try {
                val expectedHash = if (magnetOrUrl.startsWith("magnet:")) {
                    Regex("btih:([a-fA-F0-9]{40})", RegexOption.IGNORE_CASE)
                        .find(magnetOrUrl)?.groupValues?.get(1)?.lowercase()
                } else null

                val sm = ensureSession()
                val server = ensureServer()
                val downloadDir = outputFolder ?: streamCacheDir().absolutePath
                val isStreaming = outputFolder == null
                File(downloadDir).mkdirs()

                if (expectedHash != null) {
                    // A release under a swarm test is the player's now; the test must not remove it.
                    if (testing.containsKey(expectedHash)) claimed.add(expectedHash)
                    userPaused.remove(expectedHash)
                    if (removing.remove(expectedHash) != null) {
                        var waits = 0
                        while (waits < 50 && sm.find(Sha1Hash.parseHex(expectedHash))?.isValid == true) {
                            Thread.sleep(100)
                            waits++
                        }
                    }
                }

                // Check both our Map and the actual C++ session manager
                var existing = if (expectedHash != null) torrentHandles[expectedHash] else null
                if (existing == null && expectedHash != null) {
                    existing = sm.find(Sha1Hash.parseHex(expectedHash))
                    if (existing != null && existing.isValid) {
                        torrentHandles[expectedHash] = existing
                        torrentSavePaths.putIfAbsent(expectedHash, downloadDir)
                    }
                }

                if (existing != null && existing.isValid) {
                    takeControl(existing)
                    if (isStreaming) {
                        try { existing.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) } catch (_: Exception) {}
                    }
                    // A swarm test let only the first megabytes download; the player
                    // needs the whole file (prepareVideoFile picks the episode).
                    if (expectedHash != null && expectedHash in claimed) {
                        try {
                            existing.torrentFile()?.let { ti ->
                                existing.prioritizePieces(Priority.array(Priority.DEFAULT, ti.numPieces()))
                            }
                        } catch (_: Exception) {}
                    }
                    try {
                        if (existing.status().hasMetadata()) {
                            expectedHash?.let { health.putIfAbsent(it, StreamHealth()) }
                            val existingDir = expectedHash?.let { torrentSavePaths[it] } ?: downloadDir
                            server.registerTorrent(expectedHash!!, File(existingDir))
                            promise.resolve(buildTorrentInfo(existing))
                            return@Thread
                        }
                    } catch (e: Exception) {
                        torrentHandles.remove(expectedHash!!)
                        torrentSavePaths.remove(expectedHash)
                    }
                }

                var addError: String? = null
                val metadataLatch = CountDownLatch(1)

                val listener = object : AlertListener {
                    override fun types(): IntArray? = null
                    override fun alert(alert: Alert<*>) {
                        when (alert) {
                            is AddTorrentAlert -> {
                                if (alert.error().isError) {
                                    addError = alert.error().toString()
                                    metadataLatch.countDown()
                                    return
                                }
                                val th = alert.handle()
                                val alertHash = try { th.infoHash().toHex() } catch(_: Exception) { return }
                                if (expectedHash != null && alertHash != expectedHash) return
                                VegaLog.d(TAG, "Alert: AddTorrentAlert for $alertHash")

                                try {
                                    // alert.handle() points into alert storage that libtorrent recycles,
                                    // so only the session's own copy may outlive this callback.
                                    sm.find(Sha1Hash.parseHex(alertHash))?.let {
                                        torrentHandles[alertHash] = it
                                        takeControl(it)
                                    }
                                    torrentSavePaths[alertHash] = downloadDir
                                    if (th.status().hasMetadata()) {
                                        metadataLatch.countDown()
                                    }
                                } catch(_: Exception) {}
                            }
                            is MetadataReceivedAlert -> {
                                val alertHash = try { alert.handle().infoHash().toHex() } catch(_: Exception) { return }
                                if (expectedHash != null && alertHash != expectedHash) return
                                VegaLog.d(TAG, "Alert: MetadataReceivedAlert for $alertHash")
                                metadataLatch.countDown()
                            }
                            is MetadataFailedAlert -> {
                                val alertHash = try { alert.handle().infoHash().toHex() } catch(_: Exception) { return }
                                if (expectedHash != null && alertHash != expectedHash) return
                                VegaLog.d(TAG, "Alert: MetadataFailedAlert for $alertHash")
                                addError = "Failed to fetch magnet metadata"
                                metadataLatch.countDown()
                            }
                            is TorrentErrorAlert -> {
                                val alertHash = try { alert.handle().infoHash().toHex() } catch(_: Exception) { return }
                                if (expectedHash != null && alertHash == expectedHash) {
                                    VegaLog.e(TAG, "Alert: TorrentErrorAlert for $alertHash - ${alert.error().message}")
                                }
                            }
                            is TorrentRemovedAlert -> {
                                val alertHash = try { alert.handle().infoHash().toHex() } catch(_: Exception) { return }
                                if (expectedHash != null && alertHash == expectedHash) {
                                    VegaLog.d(TAG, "Alert: TorrentRemovedAlert for $alertHash")
                                }
                            }
                        }
                    }
                }

                sm.addListener(listener)

                VegaLog.d(TAG, "Starting download: $magnetOrUrl -> $downloadDir")
                if (magnetOrUrl.startsWith("magnet:") ||
                    magnetOrUrl.startsWith("http://") ||
                    magnetOrUrl.startsWith("https://")) {
                    val source =
                        if (magnetOrUrl.startsWith("magnet:")) {
                            val safeMagnet = sanitizeMagnet(magnetOrUrl)
                            if (safeMagnet == null) {
                                sm.removeListener(listener)
                                promise.reject(
                                    "TORRENT_INVALID_MAGNET",
                                    "The magnet link is malformed",
                                )
                                return@Thread
                            }
                            withPublicTrackers(safeMagnet)
                        } else {
                            magnetOrUrl
                        }
                    if (expectedHash != null) health.putIfAbsent(expectedHash, StreamHealth())
                    sm.download(source, File(downloadDir), TorrentFlags.AUTO_MANAGED)
                } else {
                    if (magnetOrUrl.length > 4096 || magnetOrUrl.indexOf('\u0000') >= 0) {
                        sm.removeListener(listener)
                        promise.reject("TORRENT_INVALID_FILE", "The torrent file path is invalid")
                        return@Thread
                    }
                    val ti = TorrentInfo(File(magnetOrUrl))
                    if (expectedHash != null) health.putIfAbsent(expectedHash, StreamHealth())
                    sm.download(ti, File(downloadDir))
                }
                // download() ignores a torrent kept from an earlier attempt, so no add alert
                // follows; its metadata may also have arrived before the listener.
                val added = expectedHash?.let { sm.find(Sha1Hash.parseHex(it)) }
                takeControl(added)
                if (added?.status()?.hasMetadata() == true) {
                    metadataLatch.countDown()
                }
                VegaLog.d(TAG, "Waiting for metadata (${METADATA_TIMEOUT_SECONDS}s timeout)...")
                var gotMetadata = false
                for (waited in 5..METADATA_TIMEOUT_SECONDS step 5) {
                    if (metadataLatch.await(5, TimeUnit.SECONDS)) {
                        gotMetadata = true
                        break
                    }
                    logMetadataWait(sm, expectedHash, waited)
                }
                VegaLog.d(TAG, "Metadata wait done: gotMetadata=$gotMetadata, addError=$addError")
                sm.removeListener(listener)

                if (addError != null) {
                    expectedHash?.let { health.remove(it) }
                    promise.reject("ADD_ERROR", addError)
                    return@Thread
                }

                if (!gotMetadata) {
                    // A torrent left behind would hold connections and come back
                    // half-initialised on the next attempt.
                    val stale = expectedHash?.let { sm.find(Sha1Hash.parseHex(it)) }
                    // Peers trackers or the DHT named, connected or not.
                    val known = try { stale?.status()?.let { maxOf(it.listPeers(), it.numPeers()) } ?: 0 } catch (_: Exception) { 0 }
                    if (stale != null) try { sm.remove(stale) } catch (_: Exception) {}
                    expectedHash?.let {
                        health.remove(it)
                        torrentHandles.remove(it)
                        torrentSavePaths.remove(it)
                    }
                    if (known == 0) {
                        promise.reject("NO_PEERS", "No peers found for this torrent in $METADATA_TIMEOUT_SECONDS s")
                    } else {
                        promise.reject("TIMEOUT", "$known peers were found but did not send the torrent info in $METADATA_TIMEOUT_SECONDS s")
                    }
                    return@Thread
                }

                val finalHashHex = expectedHash ?: return@Thread promise.reject("INVALID_HANDLE", "Could not determine infoHash")
                
                val th = sm.find(Sha1Hash.parseHex(finalHashHex))
                VegaLog.d(TAG, "Found handle for $finalHashHex: valid=${th?.isValid}, hasMetadata=${try { th?.status()?.hasMetadata() } catch(_:Exception) { "error" }}")
                if (th == null || !th.isValid) {
                    promise.reject("INVALID_HANDLE", "Torrent handle became invalid after addition")
                    return@Thread
                }
                
                try {
                    torrentHandles[finalHashHex] = th
                    torrentSavePaths[finalHashHex] = downloadDir
                    if (isStreaming) {
                        try { th.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) } catch (_: Exception) {}
                    }
                    if (th.status().hasMetadata()) {
                        if (fileName != null) {
                            try {
                                val ti = th.torrentFile()
                                if (ti != null) {
                                    var maxIdx = 0
                                    var maxSize = 0L
                                    val fs = ti.files()
                                    for (i in 0 until fs.numFiles()) {
                                        val size = fs.fileSize(i)
                                        if (size > maxSize) {
                                            maxSize = size
                                            maxIdx = i
                                        }
                                    }
                                    if (maxSize > 0) {
                                        val originalPath = fs.filePath(maxIdx)
                                        val ext = File(originalPath).extension
                                        val newName = if (ext.isNotEmpty()) "$fileName.$ext" else fileName
                                        th.renameFile(maxIdx, newName)
                                        torrentOutputPaths[finalHashHex] = File(downloadDir, newName).absolutePath
                                        VegaLog.d(TAG, "Renamed torrent file $originalPath to $newName")
                                    }
                                }
                            } catch (e: Exception) {
                                VegaLog.e(TAG, "Failed to rename torrent file", e)
                            }
                        }
                        
                        server.registerTorrent(finalHashHex, File(downloadDir))
                        VegaLog.d(TAG, "Registered torrent with stream server: $finalHashHex")
                    }
                    promise.resolve(buildTorrentInfo(th))
                } catch(e: Exception) {
                    promise.reject("INVALID_HANDLE", "Torrent handle error: ${e.message}")
                }

            } catch (e: Exception) {
                VegaLog.e(TAG, "addTorrent failed", e)
                promise.reject("ADD_ERROR", e.message, e)
            }
        }.start()
    }

    /**
     * Peers the DHT knows for each info hash, to drop dead releases from a source
     * list before one is picked. Resolves {peers: {hash: count}, nodes}.
     */
    @ReactMethod
    fun probeSwarms(hashes: ReadableArray, promise: Promise) {
        Thread {
            try {
                val sm = ensureSession()
                val wanted = (0 until hashes.size())
                    .mapNotNull { hashes.getString(it)?.lowercase() }
                    .filter { it.matches(Regex("[0-9a-f]{40}")) }
                    .distinct()
                val found = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
                val listener = object : AlertListener {
                    override fun types(): IntArray = intArrayOf(AlertType.DHT_GET_PEERS_REPLY.swig())
                    override fun alert(alert: Alert<*>) {
                        if (alert !is DhtGetPeersReplyAlert) return
                        val hash = try { alert.infoHash().toHex() } catch (_: Exception) { return }
                        val peers = found.getOrPut(hash) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
                        try { alert.peers().forEach { peers.add(it.toString()) } } catch (_: Exception) {}
                    }
                }
                // A freshly started session has no DHT routing table yet.
                val sessionAge = System.currentTimeMillis() - sessionStartedAt
                if (sessionAge < PROBE_BOOTSTRAP_MS) Thread.sleep(PROBE_BOOTSTRAP_MS - sessionAge)
                sm.addListener(listener)
                try {
                    for (round in 0 until PROBE_ROUNDS) {
                        for (hash in wanted) {
                            if (found[hash].isNullOrEmpty()) {
                                try { sm.swig().dht_get_peers(Sha1Hash.parseHex(hash).swig()) } catch (_: Exception) {}
                            }
                        }
                        Thread.sleep(PROBE_ROUND_MS)
                        if (wanted.all { !found[it].isNullOrEmpty() }) break
                    }
                } finally {
                    sm.removeListener(listener)
                }
                val peers = WritableNativeMap()
                for (hash in wanted) peers.putInt(hash, found[hash]?.size ?: 0)
                val alive = wanted.count { !found[it].isNullOrEmpty() }
                VegaLog.d(TAG, "Swarm probe: $alive/${wanted.size} releases have DHT peers (dht nodes ${sm.dhtNodes()})")
                promise.resolve(WritableNativeMap().apply {
                    putMap("peers", peers)
                    putDouble("nodes", sm.dhtNodes().toDouble())
                })
            } catch (e: Exception) {
                promise.reject("PROBE_ERROR", e.message, e)
            }
        }.start()
    }

    @ReactMethod
    fun getStats(infoHash: String, promise: Promise) {
        try {
            val th = try { ensureSession().find(Sha1Hash.parseHex(infoHash)) } catch(e: Exception) { null }
            if (th == null || !th.isValid) {
                promise.reject("NOT_FOUND", "Torrent handle not found or invalid")
                return
            }
            
            val status = try { th.status() } catch(e: Exception) {
                promise.reject("INVALID_HANDLE", "Torrent handle is no longer valid")
                return
            }
            
            val result = WritableNativeMap().apply {
                putString("state", mapState(status.state()))
                putDouble("progress", status.progress().toDouble())
                putDouble("downloadRate", status.downloadRate().toDouble())
                putDouble("uploadRate", status.uploadRate().toDouble())
                putInt("numPeers", status.numPeers())
                putInt("numSeeds", status.numSeeds())
                putDouble("totalDone", status.totalDone().toDouble())
                putDouble("totalWanted", status.totalWanted().toDouble())
                putBoolean("hasMetadata", status.hasMetadata())
                putInt("numConnections", status.numConnections())
                putInt("knownPeers", status.listPeers())
                putInt("knownSeeds", status.listSeeds())
                putDouble("dhtNodes", (sessionManager?.dhtNodes() ?: 0L).toDouble())
                val h = health[infoHash]
                if (h != null) {
                    putDouble("stalledMs", (System.currentTimeMillis() - h.lastProgressAt).toDouble())
                    putInt("recoveries", h.recoveries)
                    putString("recovery", h.action)
                }
            }
            promise.resolve(result)
        } catch (e: Exception) {
            promise.reject("STATS_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun getStreamUrl(infoHash: String, fileIndex: Int, promise: Promise) {
        try {
            val server = ensureServer()
            var filename = "video.mp4"
            val th = try { ensureSession().find(Sha1Hash.parseHex(infoHash)) } catch(e: Exception) { null }
            if (th != null && th.isValid) {
                try {
                    val ti = th.torrentFile()
                    filename = ti.files().fileName(fileIndex)
                } catch(e: Exception) {}
            }
            val encodedFilename = java.net.URLEncoder.encode(filename, "UTF-8").replace("+", "%20")
            val url = "http://127.0.0.1:${server.listeningPort}/stream/$infoHash/$fileIndex/$encodedFilename"
            promise.resolve(url)
        } catch (e: Exception) {
            promise.reject("STREAM_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun prepareVideoFile(
        infoHash: String,
        fileIndex: Int,
        resuming: Boolean,
        fullDownload: Boolean,
        promise: Promise
    ) {
        Thread {
            try {
                VegaLog.d(TAG, "prepareVideoFile: infoHash=$infoHash, fileIndex=$fileIndex")
                val sm = ensureSession()
                val th = sm.find(Sha1Hash.parseHex(infoHash))
                if (th == null || !th.isValid) {
                    promise.reject("NOT_FOUND", "Torrent handle not found or invalid")
                    return@Thread
                }
                
                if (!th.status().hasMetadata()) {
                    promise.reject("NO_METADATA", "No metadata yet")
                    return@Thread
                }
                
                val ti = try { th.torrentFile() } catch(e: Exception) { null }
                if (ti == null) {
                    promise.reject("INVALID_HANDLE", "Torrent handle invalid")
                    return@Thread
                }
                
                val fs = ti.files()
                if (fileIndex >= fs.numFiles() || fileIndex < 0) {
                    promise.reject("INVALID_INDEX", "File index out of bounds")
                    return@Thread
                }
                
                val fileOffset = fs.fileOffset(fileIndex)
                val fileSize = fs.fileSize(fileIndex)
                val pieceLength = ti.pieceLength().toLong()
                val startPiece = (fileOffset / pieceLength).toInt()
                // A resumed video starts mid-file, so fetching the opening minutes first
                // would only compete with the header, the index and the resume point.
                val startupBytes = minOf(fileSize, if (resuming) RESUME_HEADER_BYTES else STREAM_STARTUP_BYTES)
                val startupEndOffset = fileOffset + startupBytes - 1L
                val startupEndPiece = (startupEndOffset / pieceLength).toInt()

                // Download the read-ahead window in playback order instead of rarest-first,
                // while keeping piece deadlines for the immediate playback head.
                th.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                // The video file stays at normal priority: a file set to IGNORE has its
                // pieces stored in libtorrent's part file, not the real file the stream
                // server reads. Full download also skips the other files; limited download
                // leaves file priorities alone and skips pieces instead.
                streamServer?.setFullDownload(infoHash, fullDownload)
                val filePriorities = if (fullDownload) {
                    Priority.array(Priority.IGNORE, fs.numFiles())
                } else {
                    th.filePriorities()
                }
                filePriorities[fileIndex] = Priority.DEFAULT
                applyFilePriorities(th, filePriorities)
                if (fullDownload) {
                    // Unchanged file priorities leave piece priorities as they were,
                    // such as a swarm test's "first megabytes only": the whole file
                    // must download.
                    val lastPiece = ((fileOffset + fileSize - 1L) / pieceLength).toInt()
                    for (pieceIndex in startPiece..lastPiece) {
                        if (th.piecePriority(pieceIndex) == Priority.IGNORE) th.piecePriority(pieceIndex, Priority.DEFAULT)
                    }
                }
                if (!fullDownload) {
                    // Only the pieces marked below and by the stream server download.
                    th.prioritizePieces(Priority.array(Priority.IGNORE, ti.numPieces()))
                }

                for (pieceIndex in startPiece..startupEndPiece) {
                    if (!th.havePiece(pieceIndex)) {
                        th.piecePriority(pieceIndex, Priority.TOP_PRIORITY)
                        th.setPieceDeadline(pieceIndex, 1000 + (pieceIndex - startPiece) * 250)
                    }
                }

                val endPiece = ((fileOffset + fileSize - 1L) / pieceLength).toInt()
                val tailStartPiece = maxOf(
                    startupEndPiece + 1,
                    ((fileOffset + maxOf(0L, fileSize - STREAM_TAIL_BYTES)) / pieceLength).toInt()
                )
                for (pieceIndex in tailStartPiece..endPiece) {
                    if (!th.havePiece(pieceIndex)) {
                        th.piecePriority(pieceIndex, Priority.TOP_PRIORITY)
                        th.setPieceDeadline(pieceIndex, 2000)
                    }
                }

                VegaLog.d(
                    TAG,
                    "prepareVideoFile: file=$fileIndex, pieces=$startPiece-$startupEndPiece, startupBytes=$startupBytes, resuming=$resuming, fullDownload=$fullDownload"
                )

                var waitCount = 0
                while (th.isValid && waitCount < 3000) {
                    if (th.havePiece(startPiece)) {
                        promise.resolve(true)
                        return@Thread
                    }
                    Thread.sleep(100)
                    waitCount++
                }

                if (!th.isValid) {
                    promise.reject("INVALID_HANDLE", "Torrent handle became invalid while preparing video")
                } else {
                    promise.reject("TIMEOUT", "Timed out waiting for the first video piece")
                }
            } catch (e: Exception) {
                promise.reject("PREPARE_ERROR", e.message, e)
            }
        }.start()
    }

    @ReactMethod
    fun getFiles(infoHash: String, promise: Promise) {
        try {
            val th = try { ensureSession().find(Sha1Hash.parseHex(infoHash)) } catch(e: Exception) { null }
            if (th == null || !th.isValid) {
                promise.reject("NOT_FOUND", "Torrent handle not found or invalid")
                return
            }

            val status = try { th.status() } catch(e: Exception) {
                promise.reject("INVALID_HANDLE", "Torrent handle is no longer valid")
                return
            }

            if (!status.hasMetadata()) {
                promise.reject("NO_METADATA", "Torrent metadata not available")
                return
            }

            val ti = try { th.torrentFile() } catch(e: Exception) { null }
            if (ti == null) {
                promise.reject("INVALID_HANDLE", "Torrent handle invalid")
                return
            }
            val files = WritableNativeArray()
            val fs = ti.files()
            for (i in 0 until fs.numFiles()) {
                val file = WritableNativeMap().apply {
                    putInt("index", i)
                    putString("name", fs.fileName(i))
                    putString("path", fs.filePath(i))
                    putDouble("size", fs.fileSize(i).toDouble())
                }
                files.pushMap(file)
            }
            promise.resolve(files)
        } catch (e: Exception) {
            promise.reject("FILES_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun pauseTorrent(infoHash: String, promise: Promise) {
        try {
            userPaused.add(infoHash)
            val th = try { ensureSession().find(Sha1Hash.parseHex(infoHash)) } catch(e: Exception) { null }
            th?.pause()
            promise.resolve(null)
        } catch (e: Exception) {
            promise.reject("PAUSE_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun resumeTorrent(infoHash: String, promise: Promise) {
        try {
            userPaused.remove(infoHash)
            health[infoHash]?.lastProgressAt = System.currentTimeMillis()
            val th = try { ensureSession().find(Sha1Hash.parseHex(infoHash)) } catch(e: Exception) { null }
            th?.resume()
            promise.resolve(null)
        } catch (e: Exception) {
            promise.reject("RESUME_ERROR", e.message, e)
        }
    }

    @ReactMethod
    fun completeTorrent(infoHash: String, promise: Promise) {
        try {
            val outputPath = torrentOutputPaths[infoHash]
            if (outputPath == null) {
                promise.reject("OUTPUT_NOT_FOUND", "Torrent output path is unavailable")
                return
            }
            val outputFile = File(outputPath)
            if (!outputFile.exists() || outputFile.length() <= 0L) {
                promise.reject("OUTPUT_NOT_FOUND", "Torrent output file is missing")
                return
            }
            val result = WritableNativeMap().apply {
                putBoolean("success", true)
                putString("outputPath", outputFile.absolutePath)
                putString("fileName", outputFile.name)
                putDouble("size", outputFile.length().toDouble())
            }
            promise.resolve(result)
        } catch (e: Exception) {
            promise.reject("COMPLETE_ERROR", e.message, e)
        }
    }

    // libtorrent applies file priorities on its disk thread and then recomputes every
    // piece priority from them, so piece priorities set before that finishes are lost.
    private fun applyFilePriorities(th: TorrentHandle, priorities: Array<Priority>) {
        if (th.filePriorities().contentEquals(priorities)) return
        th.prioritizeFiles(priorities)
        var waitCount = 0
        while (waitCount < 30 && !th.filePriorities().contentEquals(priorities)) {
            Thread.sleep(100)
            waitCount++
        }
    }

    @ReactMethod
    fun setStreamDuration(infoHash: String, durationSeconds: Double, promise: Promise) {
        streamServer?.setDuration(infoHash, durationSeconds)
        promise.resolve(true)
    }

    @ReactMethod
    fun deleteTorrent(infoHash: String, deleteFiles: Boolean, promise: Promise) {
        VegaLog.e(TAG, "deleteTorrent called for infoHash: $infoHash, deleteFiles: $deleteFiles")
        try {
            removeTorrent(infoHash, deleteFiles)
            promise.resolve(null)
        } catch (e: Exception) {
            promise.reject("DELETE_ERROR", e.message, e)
        }
    }

    private fun removeTorrent(infoHash: String, deleteFiles: Boolean) {
        val sm = ensureSession()
        val th = try { sm.find(Sha1Hash.parseHex(infoHash)) } catch(e: Exception) { null }

        val pathsToDelete = mutableListOf<String>()
        val savePath = torrentSavePaths[infoHash]
        torrentOutputPaths[infoHash]?.let { pathsToDelete.add(it) }
        if (deleteFiles && th != null && savePath != null) {
            try {
                val ti = th.torrentFile()
                if (ti != null) {
                    val fs = ti.files()
                    for (i in 0 until fs.numFiles()) {
                        // libtorrent's remove does not delete files, so the original paths are.
                        pathsToDelete.add(File(savePath, fs.filePath(i)).absolutePath)
                    }
                }
            } catch (_: Exception) {}
        }

        if (th != null) {
            removing[infoHash] = System.currentTimeMillis()
            try { th.pause() } catch (_: Exception) {}
            try { sm.remove(th) } catch (_: Exception) {}
        }

        streamServer?.unregisterTorrent(infoHash)
        health.remove(infoHash)
        userPaused.remove(infoHash)
        claimed.remove(infoHash)
        torrentHandles.remove(infoHash)
        torrentSavePaths.remove(infoHash)
        torrentOutputPaths.remove(infoHash)

        val saveRoot = savePath?.let { path ->
            try { File(path).canonicalFile } catch (_: Exception) { File(path) }
        }
        for (path in pathsToDelete) {
            try {
                val f = File(path)
                f.delete()
                var parent = f.parentFile
                while (parent != null) {
                    val canonicalParent = try { parent.canonicalFile } catch (_: Exception) { parent }
                    if (saveRoot != null && canonicalParent == saveRoot) break
                    if (parent.list()?.isEmpty() != true) break
                    if (!parent.delete()) break
                    parent = parent.parentFile
                }
            } catch (_: Exception) {}
        }
    }

    @ReactMethod
    fun clearStreamCache(promise: Promise) {
        Thread {
            try {
                cleanupStaleStreamDirs()
                promise.resolve(true)
            } catch (e: Exception) {
                promise.reject("CLEANUP_ERROR", e.message, e)
            }
        }.start()
    }

    /** What the monitor has seen of a release since it was added. */
    private class MonitorSample(val addedAt: Long, val owned: Boolean) {
        var prepared = false
        var metadataAt = -1L
        var bytesAtMetadata = 0L
        var bytes = 0L
        var maxRate = 0
        var maxPeers = 0
        var maxSeeds = 0
        var known = 0
        val peerList = LinkedHashSet<String>()
    }

    /**
     * Starts measuring releases while a source list is open: each one not already
     * in the session is added and downloads the start of its main video. Nothing
     * is decided here; swarmStats reports how each is doing, as often as asked,
     * and stopSwarmMonitor ends it.
     */
    @ReactMethod
    fun monitorSwarms(magnets: ReadableArray, promise: Promise) {
        Thread {
            try {
                val sm = ensureSession()
                val dir = streamCacheDir()
                dir.mkdirs()
                for (i in 0 until magnets.size()) {
                    val magnet = magnets.getString(i) ?: continue
                    val safeMagnet = sanitizeMagnet(magnet) ?: continue
                    val hash = Regex("btih:([a-fA-F0-9]{40})", RegexOption.IGNORE_CASE)
                        .find(safeMagnet)?.groupValues?.get(1)?.lowercase() ?: continue
                    if (monitored.containsKey(hash)) continue
                    // A release already in the session (playing) is measured as it is.
                    val present = sm.find(Sha1Hash.parseHex(hash))?.isValid == true
                    if (!present) {
                        testing[hash] = System.currentTimeMillis()
                        torrentSavePaths[hash] = dir.absolutePath
                        sm.download(withPublicTrackers(safeMagnet), dir, TorrentFlags.AUTO_MANAGED)
                        takeControl(sm.find(Sha1Hash.parseHex(hash)))
                    }
                    monitored[hash] = MonitorSample(System.currentTimeMillis(), !present)
                }
                promise.resolve(null)
            } catch (e: Throwable) {
                VegaLog.w(TAG, "Swarm monitor could not start: ${e.message}")
                try { promise.reject("MONITOR_ERROR", e.message, e) } catch (_: Throwable) {}
            }
        }.start()
    }

    /**
     * How each monitored release is doing: {hash: {metadata, elapsedMs, dataMs,
     * bytes, rate, maxRate, peers, seeds, maxPeers, maxSeeds, known, done,
     * peerList}}. bytes and dataMs count from the moment the torrent info arrived.
     */
    @ReactMethod
    fun swarmStats(hashes: ReadableArray, promise: Promise) {
        Thread {
            try {
                val sm = sessionManager
                val result = WritableNativeMap()
                val now = System.currentTimeMillis()
                for (i in 0 until hashes.size()) {
                    val hash = hashes.getString(i)?.lowercase() ?: continue
                    val sample = monitored[hash] ?: continue
                    var peersNow = 0
                    var seedsNow = 0
                    var rate = 0
                    val th = try { sm?.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid } } catch (_: Exception) { null }
                    if (th != null) {
                        try {
                            val st = th.status()
                            sample.known = maxOf(sample.known, st.listPeers())
                            if (st.hasMetadata()) {
                                if (sample.metadataAt < 0) {
                                    sample.metadataAt = now
                                    sample.bytesAtMetadata = st.totalPayloadDownload()
                                }
                                if (sample.owned && !sample.prepared && hash !in claimed) {
                                    sample.prepared = true
                                    prioritizeTestPieces(th)
                                }
                                sample.bytes = (st.totalPayloadDownload() - sample.bytesAtMetadata).coerceAtLeast(0L)
                                rate = st.downloadPayloadRate()
                                sample.maxRate = maxOf(sample.maxRate, rate)
                            }
                            val peers = th.peerInfo()
                            peersNow = peers.size
                            seedsNow = peers.count { it.progress() >= 0.999f }
                            sample.maxPeers = maxOf(sample.maxPeers, peersNow)
                            sample.maxSeeds = maxOf(sample.maxSeeds, seedsNow)
                            for (peer in peers) {
                                // "tcp://1.2.3.4:6881" -> "1.2.3.4:6881", the form a magnet's x.pe takes.
                                if (sample.peerList.size < 40) sample.peerList.add(peer.ip().substringAfter("://"))
                            }
                        } catch (_: Exception) {}
                    }
                    result.putMap(hash, WritableNativeMap().apply {
                        putBoolean("metadata", sample.metadataAt >= 0)
                        putDouble("elapsedMs", (now - sample.addedAt).toDouble())
                        putDouble("dataMs", if (sample.metadataAt >= 0) (now - sample.metadataAt).toDouble() else 0.0)
                        putDouble("bytes", sample.bytes.toDouble())
                        putDouble("rate", rate.toDouble())
                        putDouble("maxRate", sample.maxRate.toDouble())
                        putInt("peers", peersNow)
                        putInt("seeds", seedsNow)
                        putInt("maxPeers", sample.maxPeers)
                        putInt("maxSeeds", sample.maxSeeds)
                        putInt("known", sample.known)
                        // The start of the video is in: enough to tell the speed.
                        putBoolean("done", sample.bytes >= TEST_BYTES * 95 / 100)
                        putArray("peerList", WritableNativeArray().apply { sample.peerList.forEach { pushString(it) } })
                    })
                }
                promise.resolve(result)
            } catch (e: Throwable) {
                try { promise.reject("MONITOR_ERROR", e.message, e) } catch (_: Throwable) {}
            }
        }.start()
    }

    /**
     * Ends measuring these releases. The ones the monitor added go, with what
     * they downloaded, unless the player took them over.
     */
    @ReactMethod
    fun stopSwarmMonitor(hashes: ReadableArray, promise: Promise) {
        Thread {
            for (i in 0 until hashes.size()) {
                val hash = hashes.getString(i)?.lowercase() ?: continue
                val sample = monitored.remove(hash) ?: continue
                testing.remove(hash)
                if (sample.owned && hash !in claimed) {
                    try { removeTorrent(hash, true) } catch (_: Exception) {}
                }
            }
            try { promise.resolve(null) } catch (_: Throwable) {}
        }.start()
    }

    /**
     * Live seeders and leechers of releases from public trackers (UDP scrape,
     * up to 70 releases per packet): {hash: {seeders, leechers, trackers}}.
     * Index snapshots are often months old.
     */
    @ReactMethod
    fun scrapeSwarms(hashes: ReadableArray, promise: Promise) {
        Thread {
            try {
                val list = (0 until hashes.size()).mapNotNull { hashes.getString(it)?.lowercase() }
                    .filter { it.length == 40 }.distinct()
                val best = ConcurrentHashMap<String, IntArray>()
                val threads = SCRAPE_TRACKERS.map { (host, port) ->
                    Thread {
                        for ((hash, counts) in scrapeTracker(host, port, list)) {
                            best.merge(hash, intArrayOf(counts[0], counts[1], 1)) { a, b ->
                                intArrayOf(maxOf(a[0], b[0]), maxOf(a[1], b[1]), a[2] + b[2])
                            }
                        }
                    }.also { it.start() }
                }
                threads.forEach { it.join(9000) }
                val result = WritableNativeMap()
                for ((hash, counts) in best) {
                    result.putMap(hash, WritableNativeMap().apply {
                        putInt("seeders", counts[0])
                        putInt("leechers", counts[1])
                        putInt("trackers", counts[2])
                    })
                }
                promise.resolve(result)
            } catch (e: Throwable) {
                try { promise.reject("SCRAPE_ERROR", e.message, e) } catch (_: Throwable) {}
            }
        }.start()
    }

    // One tracker: connect, then scrape the hashes in packets of 70 (BEP 15).
    private fun scrapeTracker(host: String, port: Int, hashes: List<String>): Map<String, IntArray> {
        val out = HashMap<String, IntArray>()
        try {
            java.net.DatagramSocket().use { socket ->
                socket.soTimeout = 2500
                val address = java.net.InetAddress.getByName(host)
                fun exchange(request: ByteArray): ByteArray {
                    socket.send(java.net.DatagramPacket(request, request.size, address, port))
                    val buffer = ByteArray(2048)
                    val packet = java.net.DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    return buffer.copyOf(packet.length)
                }
                var transaction = (System.nanoTime() and 0x7fffffffL).toInt()
                val connect = java.nio.ByteBuffer.allocate(16).putLong(0x41727101980L).putInt(0).putInt(transaction).array()
                val reply = java.nio.ByteBuffer.wrap(exchange(connect))
                if (reply.limit() < 16 || reply.getInt(0) != 0 || reply.getInt(4) != transaction) return out
                val connection = reply.getLong(8)
                for (chunk in hashes.chunked(70)) {
                    transaction++
                    val request = java.nio.ByteBuffer.allocate(16 + 20 * chunk.size)
                        .putLong(connection).putInt(2).putInt(transaction)
                    for (hash in chunk) {
                        request.put(ByteArray(20) { i -> hash.substring(2 * i, 2 * i + 2).toInt(16).toByte() })
                    }
                    val answer = java.nio.ByteBuffer.wrap(exchange(request.array()))
                    if (answer.limit() < 8 || answer.getInt(0) != 2 || answer.getInt(4) != transaction) break
                    chunk.forEachIndexed { i, hash ->
                        val at = 8 + i * 12
                        if (at + 12 <= answer.limit()) out[hash] = intArrayOf(answer.getInt(at), answer.getInt(at + 8))
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    /** The viewer picked a tested release: keep it running for the player. */
    @ReactMethod
    fun claimSwarmTest(infoHash: String, promise: Promise) {
        val hash = infoHash.lowercase()
        if (testing.containsKey(hash)) claimed.add(hash)
        promise.resolve(null)
    }

    // Only the start of the largest video downloads during a test: enough to measure
    // speed, and what the player reads first if the viewer picks this release.
    private fun prioritizeTestPieces(th: TorrentHandle) {
        try {
            val ti = th.torrentFile() ?: return
            val fs = ti.files()
            var index = 0
            var largest = -1L
            for (i in 0 until fs.numFiles()) {
                if (fs.fileSize(i) > largest) {
                    largest = fs.fileSize(i)
                    index = i
                }
            }
            val pieceLength = ti.pieceLength().toLong()
            val first = (fs.fileOffset(index) / pieceLength).toInt()
            val count = maxOf(2L, (TEST_BYTES + pieceLength - 1) / pieceLength).toInt()
            val last = minOf(ti.numPieces() - 1, first + count - 1)
            th.prioritizePieces(Priority.array(Priority.IGNORE, ti.numPieces()))
            for (piece in first..last) th.piecePriority(piece, Priority.TOP_PRIORITY)
        } catch (e: Exception) {
            VegaLog.w(TAG, "Swarm test priorities failed: ${e.message}")
        }
    }

    private fun buildTorrentInfo(th: TorrentHandle): WritableMap {
        val hasMeta = try { th.status().hasMetadata() } catch(e: Exception) { false }
        val infoHash = try { th.infoHash().toHex() } catch(e: Exception) { "" }
        
        val result = WritableNativeMap().apply {
            putString("infoHash", infoHash)
            putBoolean("hasMetadata", hasMeta)
        }

        if (hasMeta) {
            try {
                val ti = th.torrentFile()
                if (ti != null) {
                    result.putString("name", ti.name())
                    result.putDouble("totalSize", ti.totalSize().toDouble())
        
                    val files = WritableNativeArray()
                    val fs = ti.files()
                    for (i in 0 until fs.numFiles()) {
                        val file = WritableNativeMap().apply {
                            putInt("index", i)
                            putString("name", fs.fileName(i))
                            putString("path", fs.filePath(i))
                            putDouble("size", fs.fileSize(i).toDouble())
                        }
                        files.pushMap(file)
                    }
                    result.putArray("files", files)
                }
            } catch(e: Exception) {}
        }
        return result
    }

    // Shows why a magnet gets no metadata: no DHT, no peers found, or queued.
    private fun logMetadataWait(sm: SessionManager, hash: String?, waitedSeconds: Int) {
        try {
            val st = hash?.let { sm.find(Sha1Hash.parseHex(it)) }?.status()
            VegaLog.d(TAG, "Metadata wait ${waitedSeconds}s: state=${st?.state()} peers=${st?.numPeers()} " +
                "connections=${st?.numConnections()} known=${st?.listPeers()} queue=${st?.queuePosition()} " +
                "dhtNodes=${sm.dhtNodes()} torrents=${sm.swig().get_torrents().size} sessionPaused=${sm.isPaused}")
        } catch (e: Exception) {
            VegaLog.d(TAG, "Metadata wait ${waitedSeconds}s: status unavailable (${e.message})")
        }
    }

    private fun mapState(state: TorrentStatus.State): String {
        return when (state) {
            TorrentStatus.State.CHECKING_FILES -> "checking"
            TorrentStatus.State.DOWNLOADING_METADATA -> "metadata"
            TorrentStatus.State.DOWNLOADING -> "downloading"
            TorrentStatus.State.FINISHED -> "finished"
            TorrentStatus.State.SEEDING -> "seeding"
            TorrentStatus.State.CHECKING_RESUME_DATA -> "checking"
            else -> "unknown"
        }
    }
}

private class StreamHealth {
    @Volatile var received = 0L
    @Volatile var lastProgressAt = System.currentTimeMillis()
    @Volatile var lastReannounceAt = 0L
    @Volatile var lastReconnectAt = 0L
    @Volatile var recoveries = 0
    @Volatile var action = ""
}
