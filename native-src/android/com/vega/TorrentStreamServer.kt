package com.vega

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.Priority
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

// Bound to loopback so other devices on the network cannot read the stream.
class TorrentStreamServer : NanoHTTPD("127.0.0.1", 0) {

    companion object {
        private const val TAG = "TorrentStreamServer"
        private const val PIECE_WAIT_INTERVAL_MS = 100L
        private const val PIECE_WAIT_MAX_ITERATIONS = 600 // 60 seconds
        private const val INITIAL_PIECE_WAIT_MAX = 300 // 30 seconds for initial response
        // Read-ahead is about 1% of the file, roughly a minute of video at the
        // file's average bitrate, so it scales from small episodes to 4K remuxes.
        private const val READAHEAD_FRACTION = 100L
        private const val MIN_READAHEAD_BYTES = 16L * 1024L * 1024L
        private const val MAX_READAHEAD_BYTES = 256L * 1024L * 1024L
        // With full download off, only this much video past the reader is fetched.
        private const val LIMITED_BUFFER_SECONDS = 60.0
        private const val MIN_LIMITED_READAHEAD_BYTES = 4L * 1024L * 1024L
        // Only the next few pieces get deadlines. libtorrent treats deadline pieces as
        // time-critical and, once a deadline passes, requests their blocks from several
        // peers at once. Scale the critical window with bitrate (15 s, clamped to 24-64 MB).
        private const val MIN_CRITICAL_BYTES = 24L * 1024L * 1024L
        private const val MAX_CRITICAL_BYTES = 64L * 1024L * 1024L
        private const val CRITICAL_SECONDS = 15.0
        // Until the player reports the duration, assume a two-hour film.
        private const val ASSUMED_DURATION_SECONDS = 7200.0
        private const val MIN_BYTES_PER_SECOND = 256.0 * 1024.0
        // A piece still missing after this long gets its deadline again.
        private const val DEADLINE_REFRESH_ITERATIONS = 50
    }

    var sessionManager: org.libtorrent4j.SessionManager? = null

    private data class TorrentEntry(val saveDir: File)
    private data class PrefetchWindow(val startPiece: Int, val endPiece: Int)
    private val torrents = mutableMapOf<String, TorrentEntry>()
    // Torrents that download only the buffer ahead of playback, not the whole file.
    private val limitedTorrents = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // Video duration reported by the player, used to size the buffer by time.
    private val durations = java.util.concurrent.ConcurrentHashMap<String, Double>()
    // Tracks the previous read-ahead window per torrent so seeks can clear stale deadlines.
    private val lastPrefetchWindows = java.util.concurrent.ConcurrentHashMap<String, PrefetchWindow>()

    fun registerTorrent(infoHash: String, saveDir: File) {
        torrents[infoHash] = TorrentEntry(saveDir)
        VegaLog.d(TAG, "Registered torrent $infoHash, saveDir=$saveDir")
    }

    fun unregisterTorrent(infoHash: String) {
        torrents.remove(infoHash)
        limitedTorrents.remove(infoHash)
        durations.remove(infoHash)
        lastPrefetchWindows.remove(infoHash)
    }

    fun setFullDownload(infoHash: String, fullDownload: Boolean) {
        if (fullDownload) limitedTorrents.remove(infoHash) else limitedTorrents.add(infoHash)
    }

    fun setDuration(infoHash: String, durationSeconds: Double) {
        if (durationSeconds > 0) durations[infoHash] = durationSeconds
    }

    private fun readaheadBytes(infoHash: String, fileSize: Long): Long {
        if (infoHash in limitedTorrents) {
            // About a minute of video past the reader, so a paused player soon stops
            // downloading. Until the duration is known, 1% of the file stands in.
            val duration = durations[infoHash] ?: 0.0
            val minute = if (duration > 0) {
                (fileSize / duration * LIMITED_BUFFER_SECONDS).toLong()
            } else {
                fileSize / READAHEAD_FRACTION
            }
            return minute.coerceIn(MIN_LIMITED_READAHEAD_BYTES, MAX_READAHEAD_BYTES)
        }
        return (fileSize / READAHEAD_FRACTION).coerceIn(MIN_READAHEAD_BYTES, MAX_READAHEAD_BYTES)
    }

    private fun freshHandle(infoHash: String): TorrentHandle? {
        return try {
            sessionManager?.find(Sha1Hash.parseHex(infoHash))?.takeIf { it.isValid }
        } catch (e: Exception) {
            VegaLog.w(TAG, "freshHandle($infoHash) failed: ${e.message}")
            null
        }
    }

    private fun waitForPieceAvailable(infoHash: String, pieceIndex: Int, maxWait: Int = PIECE_WAIT_MAX_ITERATIONS): Boolean {
        var waitCount = 0
        while (waitCount < maxWait) {
            val th = freshHandle(infoHash) ?: return false
            try {
                if (th.havePiece(pieceIndex)) return true
                // Reconnecting peers or a reset priority must not leave the piece the
                // reader is blocked on without a deadline.
                if (waitCount % DEADLINE_REFRESH_ITERATIONS == 0) {
                    th.piecePriority(pieceIndex, Priority.TOP_PRIORITY)
                    th.setPieceDeadline(pieceIndex, 1000)
                }
            } catch (e: Exception) {
                VegaLog.w(TAG, "waitForPiece error: ${e.message}")
                return false
            }
            Thread.sleep(PIECE_WAIT_INTERVAL_MS)
            waitCount++
        }
        return false
    }

    private fun isFileComplete(
        th: TorrentHandle,
        fileIndex: Int,
        fileSize: Long,
        status: TorrentStatus? = null
    ): Boolean {
        return try {
            val st = status ?: th.status()
            if (st.isFinished || st.isSeeding) return true
            if (fileSize <= 0L) return true
            val progress = th.fileProgress()
            fileIndex in progress.indices && progress[fileIndex] >= fileSize
        } catch (_: Exception) {
            false
        }
    }

    // Requests the pieces just ahead of the reader first so playback keeps going
    // while the rest of the file downloads at normal priority. The nearest pieces are
    // due when playback reaches them at the video's bitrate; the rest of the
    // read-ahead only gets top priority.
    private fun prefetchNextPieces(infoHash: String, currentPiece: Int, fileOffset: Long, fileSize: Long) {
        try {
            val th = freshHandle(infoHash) ?: return
            val ti = th.torrentFile() ?: return
            val numPieces = ti.numPieces()
            if (numPieces <= 0) return
            val pieceLength = ti.pieceLength().toLong()
            if (pieceLength <= 0L) return
            val fileEndPiece = if (fileSize > 0L) {
                minOf(numPieces - 1, ((fileOffset + fileSize - 1L) / pieceLength).toInt())
            } else {
                numPieces - 1
            }
            val readahead = readaheadBytes(infoHash, fileSize)
            val count = ((readahead + pieceLength - 1) / pieceLength).toInt()
            val newEnd = minOf(fileEndPiece, currentPiece + count)
            val limited = infoHash in limitedTorrents

            val prevWindow = lastPrefetchWindows.put(infoHash, PrefetchWindow(currentPiece, newEnd))
            if (prevWindow != null && prevWindow.startPiece != currentPiece) {
                val staleStart = prevWindow.startPiece.coerceIn(0, numPieces - 1)
                val staleEnd = prevWindow.endPiece.coerceIn(0, numPieces - 1)
                for (piece in staleStart..staleEnd) {
                    if (piece in currentPiece..newEnd) continue
                    if (th.havePiece(piece)) continue
                    th.resetPieceDeadline(piece)
                    th.piecePriority(piece, if (limited) Priority.IGNORE else Priority.DEFAULT)
                }
            }

            val duration = durations[infoHash]?.takeIf { it > 0 } ?: ASSUMED_DURATION_SECONDS
            val bytesPerSecond = maxOf(fileSize / duration, MIN_BYTES_PER_SECOND)
            val bitrateCriticalBytes = maxOf(
                MIN_CRITICAL_BYTES,
                (bytesPerSecond * CRITICAL_SECONDS).toLong()
            ).coerceAtMost(MAX_CRITICAL_BYTES)
            val criticalBytes = maxOf(bitrateCriticalBytes, pieceLength * 2)
            for (i in 1..count) {
                val next = currentPiece + i
                if (next > fileEndPiece) break
                if (th.havePiece(next)) continue
                th.piecePriority(next, Priority.TOP_PRIORITY)
                val ahead = i * pieceLength
                if (ahead <= criticalBytes) {
                    // Due well before playback gets there, never sooner than 1.5 s.
                    val dueMs = (ahead / bytesPerSecond * 600.0).toLong().coerceIn(1500L, 60_000L)
                    th.setPieceDeadline(next, dueMs.toInt())
                }
            }
        } catch (_: Exception) {}
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        VegaLog.d(TAG, "Request: $uri, headers: ${session.headers["range"] ?: "no-range"}")

        val parts = uri.trimStart('/').split("/")
        if (parts.size < 3 || parts[0] != "stream") {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }

        val infoHash = parts[1]
        val fileIndex = parts[2].toIntOrNull() ?: 0

        val entry = torrents[infoHash]
        if (entry == null) {
            VegaLog.w(TAG, "Torrent $infoHash not registered")
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Torrent not found")
        }

        val th = freshHandle(infoHash)
        if (th == null) {
            VegaLog.w(TAG, "No valid handle for $infoHash")
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "Torrent not ready")
        }

        val status = try { th.status() } catch (e: Exception) {
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "Handle error")
        }

        if (!status.hasMetadata()) {
            VegaLog.w(TAG, "No metadata for $infoHash")
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "No metadata yet")
        }

        val ti = try { th.torrentFile() } catch (e: Exception) {
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "Metadata error")
        }

        val fs = ti.files()
        if (fileIndex >= fs.numFiles()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File index out of range")
        }

        val filePath = fs.filePath(fileIndex)
        val file = File(entry.saveDir, filePath)
        val fileSize = fs.fileSize(fileIndex)
        val fileOffset = fs.fileOffset(fileIndex)
        val pieceLength = ti.pieceLength().toLong()
        val mimeType = guessMimeType(filePath)

        val rangeHeader = session.headers["range"]
        val requestedRange = parseRange(rangeHeader, fileSize)
        if (requestedRange == null && rangeHeader != null) {
            return newFixedLengthResponse(
                Response.Status.RANGE_NOT_SATISFIABLE,
                MIME_PLAINTEXT,
                "Invalid range"
            ).apply {
                addHeader("Content-Range", "bytes */$fileSize")
            }
        }
        val start = requestedRange?.first ?: 0L
        val end = requestedRange?.last ?: (fileSize - 1L)

        val contentLength = end - start + 1
        val startPiece = ((fileOffset + start) / pieceLength).toInt()

        val fileComplete = isFileComplete(th, fileIndex, fileSize, status)

        VegaLog.d(TAG, "Serving $infoHash file=$fileIndex range=$start-$end (piece $startPiece, pieceLen=$pieceLength, complete=$fileComplete)")

        if (!fileComplete && !waitForPieceAvailable(infoHash, startPiece, INITIAL_PIECE_WAIT_MAX)) {
            VegaLog.e(TAG, "Timeout waiting for initial piece $startPiece")
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "Piece not available yet")
        }

        // Wait for file to appear on disk
        var fileWait = 0
        while (!file.exists() && fileWait < 100) {
            Thread.sleep(100)
            fileWait++
        }
        if (!file.exists()) {
            VegaLog.e(TAG, "File still doesn't exist after waiting: ${file.absolutePath}")
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "File not ready")
        }

        val raf = try {
            RandomAccessFile(file, "r")
        } catch (e: Exception) {
            VegaLog.e(TAG, "Cannot open file: ${e.message}")
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "File error: ${e.message}")
        }

        try { raf.seek(start) } catch (e: Exception) {
            raf.close()
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Seek error")
        }

        val initialPrefetchedPiece = if (fileComplete) {
            -1
        } else {
            prefetchNextPieces(infoHash, startPiece, fileOffset, fileSize)
            startPiece
        }

        val inputStream = TorrentInputStream(
            raf = raf,
            infoHash = infoHash,
            fileIndex = fileIndex,
            fileOffset = fileOffset,
            fileSize = fileSize,
            pieceLength = pieceLength,
            startPos = start,
            totalLength = contentLength,
            initiallyComplete = fileComplete,
            initialPrefetchedPiece = initialPrefetchedPiece
        )

        val response = newFixedLengthResponse(
            if (requestedRange != null) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
            mimeType,
            inputStream,
            contentLength
        )
        if (requestedRange != null) {
            response.addHeader("Content-Range", "bytes $start-$end/$fileSize")
        }
        response.addHeader("Accept-Ranges", "bytes")
        response.addHeader("Content-Length", contentLength.toString())
        // NanoHTTPD chooses this header from the request's Connection policy.
        // Advertising keep-alive after a client requested close makes FFmpeg reuse
        // a dead socket while probing the MKV tail, invalidating its seek index.

        VegaLog.d(TAG, "Response ready: 206, Content-Length=$contentLength, Content-Range=bytes $start-$end/$fileSize")
        return response
    }

    private fun parseRange(rangeHeader: String?, fileSize: Long): LongRange? {
        if (rangeHeader == null) return null
        if (!rangeHeader.startsWith("bytes=") || fileSize <= 0L) return null

        val value = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
        val separator = value.indexOf('-')
        if (separator < 0) return null

        val startValue = value.substring(0, separator).trim()
        val endValue = value.substring(separator + 1).trim()

        if (startValue.isEmpty()) {
            val suffixLength = endValue.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val start = maxOf(0L, fileSize - suffixLength)
            return start..(fileSize - 1L)
        }

        val start = startValue.toLongOrNull()?.takeIf { it >= 0L && it < fileSize }
            ?: return null
        val end = if (endValue.isEmpty()) {
            fileSize - 1L
        } else {
            minOf(endValue.toLongOrNull() ?: return null, fileSize - 1L)
        }
        if (end < start) return null
        return start..end
    }

    private inner class TorrentInputStream(
        private val raf: RandomAccessFile,
        private val infoHash: String,
        private val fileIndex: Int,
        private val fileOffset: Long,
        private val fileSize: Long,
        private val pieceLength: Long,
        startPos: Long,
        totalLength: Long,
        initiallyComplete: Boolean,
        initialPrefetchedPiece: Int
    ) : InputStream() {

        private var remaining = totalLength
        private var currentPos = startPos
        private var isComplete = initiallyComplete
        // Piece readiness is checked only when crossing into a new piece, not on every 16 KB read.
        private var lastVerifiedPiece = -1
        // Read-ahead is refreshed once per piece, not on every small read.
        private var prefetchedPiece = initialPrefetchedPiece

        @Throws(IOException::class)
        private fun ensurePieceReady(pieceIndex: Int) {
            if (isComplete || pieceIndex == lastVerifiedPiece) return

            val th = freshHandle(infoHash)
            if (th != null && isFileComplete(th, fileIndex, fileSize)) {
                isComplete = true
                lastVerifiedPiece = pieceIndex
                return
            }

            if (!waitForPieceAvailable(infoHash, pieceIndex, PIECE_WAIT_MAX_ITERATIONS)) {
                throw IOException("Timeout waiting for piece $pieceIndex (pos=$currentPos)")
            }

            lastVerifiedPiece = pieceIndex

            if (pieceIndex != prefetchedPiece) {
                prefetchedPiece = pieceIndex
                prefetchNextPieces(infoHash, pieceIndex, fileOffset, fileSize)
            }
        }

        @Throws(IOException::class)
        override fun read(): Int {
            if (remaining <= 0) return -1
            if (!isComplete) {
                val pieceIndex = ((fileOffset + currentPos) / pieceLength).toInt()
                if (pieceIndex != lastVerifiedPiece) {
                    ensurePieceReady(pieceIndex)
                }
            }
            val r = try {
                raf.read()
            } catch (e: IOException) {
                VegaLog.e(TAG, "RAF read error at pos=$currentPos: ${e.message}")
                throw e
            } catch (e: Exception) {
                VegaLog.e(TAG, "RAF read error at pos=$currentPos: ${e.message}")
                throw IOException("RAF read error at pos=$currentPos", e)
            }
            if (r != -1) {
                remaining--
                currentPos++
            }
            return r
        }

        @Throws(IOException::class)
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            if (toRead <= 0) return 0

            if (!isComplete) {
                val firstPiece = ((fileOffset + currentPos) / pieceLength).toInt()
                val lastPiece = ((fileOffset + currentPos + toRead - 1L) / pieceLength).toInt()
                if (firstPiece != lastVerifiedPiece) {
                    ensurePieceReady(firstPiece)
                }
                if (!isComplete && lastPiece != firstPiece) {
                    for (pieceIndex in (firstPiece + 1)..lastPiece) {
                        if (isComplete) break
                        if (pieceIndex != lastVerifiedPiece) {
                            ensurePieceReady(pieceIndex)
                        }
                    }
                }
            }

            val r = try {
                raf.read(b, off, toRead)
            } catch (e: IOException) {
                VegaLog.e(TAG, "RAF read error at pos=$currentPos: ${e.message}")
                throw e
            } catch (e: Exception) {
                VegaLog.e(TAG, "RAF read error at pos=$currentPos: ${e.message}")
                throw IOException("RAF read error at pos=$currentPos", e)
            }
            if (r > 0) {
                remaining -= r
                currentPos += r
            }
            return r
        }

        override fun close() {
            try { raf.close() } catch (_: Exception) {}
        }
    }

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".ts") -> "video/mp2t"
            lower.endsWith(".flv") -> "video/x-flv"
            lower.endsWith(".wmv") -> "video/x-ms-wmv"
            lower.endsWith(".m4v") -> "video/mp4"
            lower.endsWith(".srt") -> "text/plain"
            lower.endsWith(".ass") || lower.endsWith(".ssa") -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}
