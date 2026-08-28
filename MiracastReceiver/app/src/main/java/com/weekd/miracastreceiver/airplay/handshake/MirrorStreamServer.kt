package com.weekd.miracastreceiver.airplay.handshake

import android.view.Surface
import android.os.SystemClock
import com.weekd.miracastreceiver.airplay.AirPlayPerf
import com.weekd.miracastreceiver.airplay.StreamStats
import com.weekd.miracastreceiver.airplay.VideoDecoder
import com.weekd.miracastreceiver.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * MirrorStreamServer — receives and decodes the AirPlay 2 mirroring video stream.
 *
 * macOS connects to [dataPort] and sends [128-byte header][payload] packets:
 *  - payload_size = little-endian int at header offset 0
 *  - payload_type = little-endian short at header offset 4, low byte
 *      • type 1: unencrypted avcC (SPS/PPS) → (re)configure the decoder
 *      • type 0: AES-CTR-encrypted H.264 (AVCC) → decrypt, convert to Annex-B, decode
 *
 * Architecture: a network thread reads + decrypts packets (keeping the AES-CTR keystream strictly
 * ordered) and pushes work onto a bounded queue; a separate decoder thread consumes it. This way
 * the socket is always drained fast — if the decoder can't keep up (this SoC is modest, and the
 * audio codec competes for resources), frames are dropped from the queue instead of stalling the
 * socket, which previously caused macOS to drop the whole session.
 *
 * Reference: RPiPlay lib/raop_rtp_mirror.c (raop_rtp_mirror_thread).
 */
class MirrorStreamServer(
    aesKey: ByteArray,
    ecdhSecret: ByteArray,
    streamConnectionId: Long,
    private val surfaceProvider: () -> Surface?,
    private val width: Int = 1920,
    private val height: Int = 1080,
    private val onMirrorTransitionStart: (timeoutMs: Long) -> Boolean = { false },
    private val onMirrorTransitionFrameReleased: () -> Unit = {},
    private val onMirrorSourceSizeChanged: (width: Int, height: Int) -> Unit = { _, _ -> },
) {
    private sealed class Item
    private class Config(val sps: ByteArray, val pps: ByteArray) : Item()
    private class Frame(
        val annexB: ByteArray,
        val receivedNs: Long,
        val enqueuedNs: Long,
        val isKeyframe: Boolean,
    ) : Item()

    private val cipher = MirrorCrypto.streamCipher(aesKey, ecdhSecret, streamConnectionId)
    private val serverSocket = ServerSocket(0)            // OS-assigned free port
    private val queue = ArrayBlockingQueue<Item>(QUEUE_CAPACITY)
    private val perf = AirPlayPerf(QUEUE_CAPACITY)

    @Volatile private var running = false
    @Volatile private var client: Socket? = null
    @Volatile private var decoder: VideoDecoder? = null   // owned by the decoder thread
    private var lastSps: ByteArray? = null
    private var lastPps: ByteArray? = null
    // The Surface the current decoder was built against. The SurfaceView destroys its Surface when
    // the app backgrounds and creates a NEW one on return, so we watch for the identity changing
    // and rebuild the decoder — otherwise video stays black after foregrounding.
    @Volatile private var configuredSurface: Surface? = null
    private var framePtsUs = 0L
    private var framesIn = 0
    private var framesDropped = 0
    private var lastStatMs = 0L
    // Set by the reader thread when a frame is dropped under load; the decoder thread then skips
    // frames until the next keyframe (IDR) so it never decodes a reference-broken, corrupt stream.
    @Volatile private var awaitingKeyframe = false
    private var reconfigureProbeStartNs = 0L
    private var reconfigureTarget = "unknown"
    private var reconfigureTargetWidth = 0
    private var reconfigureTargetHeight = 0
    private var transitionMaskPending = false

    /** The OS-assigned TCP port macOS should connect to (returned in the SETUP response). */
    val dataPort: Int get() = serverSocket.localPort

    fun start(scope: CoroutineScope) {
        running = true
        perf.start()
        scope.launch(Dispatchers.IO) { runReader() }
        scope.launch(Dispatchers.IO) { runDecoder() }
    }

    fun stop() {
        running = false
        runCatching { client?.close() }
        runCatching { serverSocket.close() }
        queue.clear()
        perf.onQueueCleared()
        Logger.i("MirrorStreamServer stopped")
    }

    // ─── Network reader thread: read + decrypt (ordered), enqueue, never block on decode ──────
    private fun runReader() {
        try {
            Logger.i("MirrorStreamServer listening on data port $dataPort")
            val socket = serverSocket.accept().also { client = it }
            Logger.i("Mirror data connection from ${socket.inetAddress.hostAddress}")
            val input = socket.getInputStream()
            val header = ByteArray(128)
            while (running && !socket.isClosed) {
                val readStartNs = SystemClock.elapsedRealtimeNanos()
                if (!readFully(input, header, 128)) break
                val payloadSize = leInt(header, 0)
                val payloadType = leShort(header, 4) and 0xFF
                if (payloadSize <= 0 || payloadSize > MAX_PAYLOAD) {
                    Logger.w("Mirror: bad payloadSize=$payloadSize type=$payloadType — stopping")
                    break
                }
                val payload = ByteArray(payloadSize)
                if (!readFully(input, payload, payloadSize)) break
                val receivedNs = SystemClock.elapsedRealtimeNanos()
                perf.onPacketReceived(payloadSize, payloadType, readStartNs, receivedNs)
                StreamStats.videoBytesTotal += payloadSize
                when (payloadType) {
                    0 -> {
                        // ALWAYS advance the AES-CTR keystream, in order, for every video payload —
                        // skipping any packet desyncs the keystream and corrupts all later frames.
                        val decryptStartNs = SystemClock.elapsedRealtimeNanos()
                        val decrypted = cipher.update(payload)
                        val decryptEndNs = SystemClock.elapsedRealtimeNanos()
                        perf.onAesCtrDecrypt(decryptEndNs - decryptStartNs)

                        val assemblyStartNs = decryptEndNs
                        val annexB = MirrorCrypto.avccToAnnexB(decrypted)
                        inspectNalUnits(annexB)
                        perf.onNalAssembly(SystemClock.elapsedRealtimeNanos() - assemblyStartNs)
                        if (annexB.isNotEmpty()) {
                            enqueue(
                                Frame(
                                    annexB,
                                    receivedNs,
                                    SystemClock.elapsedRealtimeNanos(),
                                    isKeyframe(annexB),
                                ),
                            )
                        }
                    }
                    1 -> parseConfig(payload)?.let {
                        perf.onNalUnit(7)
                        perf.onNalUnit(8)
                        enqueue(it)
                    }
                    else -> Logger.v("Mirror: ignoring payload type $payloadType ($payloadSize B)")
                }
            }
        } catch (e: Exception) {
            if (running) Logger.e("Mirror reader error", e)
        } finally {
            running = false
            Logger.i("Mirror data connection ended")
        }
    }

    /** Bounded enqueue — if the decoder is behind, drop the oldest item to keep latency bounded. */
    private fun enqueue(item: Item) {
        framesIn++
        StreamStats.videoFramesTotal++
        if (!queue.offer(item)) {
            // During a cold decoder start the first IDR can sit at the head while MTK blocks in
            // codec.start(). Never evict that recovery point for a newer P-frame: doing so leaves
            // the whole first session waiting for another IDR (which may not arrive for seconds).
            val queuedRecoveryPoint = queue.any {
                it is Config || (it is Frame && it.isKeyframe)
            }
            val preserveQueuedRecovery = item is Frame && !item.isKeyframe && queuedRecoveryPoint
            val dropped = if (preserveQueuedRecovery) {
                item
            } else {
                // A new IDR belongs after its Config. If the Config is still queued, evict a
                // non-keyframe video item instead of accidentally discarding the configuration.
                val removable = if (item is Frame && item.isKeyframe && queue.any { it is Config }) {
                    queue.firstOrNull { it is Frame && !it.isKeyframe }
                } else {
                    null
                }
                if (removable != null && queue.remove(removable)) removable else queue.poll()
            }
            if (!preserveQueuedRecovery) queue.offer(item)
            framesDropped++
            perf.onQueueItemDropped(dropped is Frame)
            awaitingKeyframe = true        // a frame was lost — resync the decoder at the next IDR
        }
        StreamStats.videoQueue = queue.size
        perf.onEnqueued(queue.size)
        if (framesIn % 300 == 0) {
            val now = System.currentTimeMillis()
            if (lastStatMs != 0L) StreamStats.videoFps = (300_000L / (now - lastStatMs).coerceAtLeast(1)).toInt()
            lastStatMs = now
            StreamStats.videoDropPct = framesDropped * 100 / framesIn
            Logger.i("Video stats: in=$framesIn dropped=$framesDropped " +
                "(${StreamStats.videoDropPct}%) queue=${queue.size}/$QUEUE_CAPACITY ${StreamStats.videoFps}fps")
        }
    }

    private fun parseConfig(payload: ByteArray): Config? = try {
        val spsSize = ((payload[6].toInt() and 0xFF) shl 8) or (payload[7].toInt() and 0xFF)
        val sps = payload.copyOfRange(8, 8 + spsSize)
        val ppsLenOffset = 8 + spsSize + 1                   // skip the 1-byte PPS count
        val ppsSize = ((payload[ppsLenOffset].toInt() and 0xFF) shl 8) or
            (payload[ppsLenOffset + 1].toInt() and 0xFF)
        Config(sps, payload.copyOfRange(ppsLenOffset + 2, ppsLenOffset + 2 + ppsSize))
    } catch (e: Exception) {
        Logger.e("Mirror: failed to parse SPS/PPS", e); null
    }

    // ─── Decoder thread: consume the queue; the only thread that touches the decoder ──────────
    private fun runDecoder() {
        try {
            while (running) {
                val item = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val dequeuedNs = SystemClock.elapsedRealtimeNanos()
                perf.onDequeued(queue.size)
                when (item) {
                    is Config -> configureDecoder(item.sps, item.pps)
                    is Frame -> {
                        perf.onFrameDequeued(item.enqueuedNs, dequeuedNs)
                        decodeFrame(item)
                    }
                }
            }
        } catch (e: Exception) {
            if (running) Logger.e("Mirror decoder thread error", e)
        } finally {
            decoder?.release()
            decoder = null
            perf.stop()
        }
    }

    private fun configureDecoder(sps: ByteArray, pps: ByteArray) {
        // New SPS/PPS (or first config) — cache it and attach it to the current surface.
        val d = decoder
        val surface = awaitSurface()
        if (d != null && d.isHealthy && sps.contentEquals(lastSps) && pps.contentEquals(lastPps) &&
            surface === configuredSurface) return
        lastSps = sps
        lastPps = pps
        val sc = MirrorCrypto.START_CODE
        val parsedTarget = VideoDecoder.parseSpsResolution(sc + sps)
        val target = parsedTarget?.let { "${it.first}x${it.second}" } ?: "unknown"
        reconfigureTarget = target
        reconfigureTargetWidth = parsedTarget?.first ?: 0
        reconfigureTargetHeight = parsedTarget?.second ?: 0

        // Second optimization variable: submit new CSD without MTK's ~330ms synchronous flush.
        // The next IDR and its output crop are probed; any rejection falls back to a full rebuild.
        if (d != null && d.isHealthy && surface === configuredSurface) {
            transitionMaskPending = onMirrorTransitionStart(TRANSITION_CAPTURE_TIMEOUT_MS)
            Logger.i("Mirror: transition mask ${if (transitionMaskPending) "armed" else "unavailable"}")
            parsedTarget?.let { onMirrorSourceSizeChanged(it.first, it.second) }
            val startedNs = SystemClock.elapsedRealtimeNanos()
            val queued = d.tryQueueCsdReconfigure(sc + sps, sc + pps)
            val elapsedNs = SystemClock.elapsedRealtimeNanos() - startedNs
            if (queued) {
                reconfigureProbeStartNs = startedNs
                awaitingKeyframe = true
                perf.onCodecReconfigure(
                    AirPlayPerf.ReconfigureEvent.ATTEMPT_QUEUED,
                    elapsedNs,
                    target,
                )
                Logger.i("Mirror: queued no-flush CSD for $target; awaiting probe IDR + output crop")
                return
            }
            perf.onCodecReconfigure(AirPlayPerf.ReconfigureEvent.FALLBACK, elapsedNs, target)
            perf.onCodecTimingReset("csd_queue_failed_rebuild")
        }
        parsedTarget?.let { onMirrorSourceSizeChanged(it.first, it.second) }
        rebuildDecoder(surface)
    }

    /**
     * (Re)creates the decoder for [surface] from the cached SPS/PPS. Safe to call on a surface
     * change (app background→foreground): releases the old decoder and resyncs at the next keyframe.
     * If the surface or config isn't available yet, leaves the decoder null and retries on a later
     * frame (frames are dropped until then).
     */
    private fun rebuildDecoder(surface: Surface?) {
        reconfigureProbeStartNs = 0L
        decoder?.release()
        decoder = null
        configuredSurface = surface
        val sps = lastSps ?: return
        val pps = lastPps ?: return
        if (surface == null) return                            // backgrounded — wait for the surface to return
        if (!surface.isValid) return
        val sc = MirrorCrypto.START_CODE
        decoder = VideoDecoder(surface, perf).also { it.initialize(sc + sps, sc + pps, width, height) }
        awaitingKeyframe = true                                // a fresh decoder must start at an IDR
        StreamStats.videoRes = "${width}x${height}"
        Logger.i("Mirror decoder (re)built for surface (sps=${sps.size}B pps=${pps.size}B)")
    }

    private fun decodeFrame(frame: Frame) {
        val annexB = frame.annexB
        // Re-attach to the live Surface if it changed (the app was backgrounded and returned, so the
        // SurfaceView made a new Surface). Without this, video stays black after foregrounding.
        val liveSurface = surfaceProvider()
        if (liveSurface !== configuredSurface) {
            Logger.i("Mirror: surface ${if (liveSurface == null) "lost" else "changed"} — re-attaching decoder")
            rebuildDecoder(liveSurface)
        }
        var d = decoder ?: run {                               // need surface + SPS/PPS first
            perf.onFrameDropped(AirPlayPerf.DropReason.NO_DECODER)
            return
        }
        if (!d.isHealthy) {                                    // error state — drop, await next config
            if (reconfigureProbeStartNs != 0L) {
                val elapsedNs = SystemClock.elapsedRealtimeNanos() - reconfigureProbeStartNs
                perf.onCodecReconfigure(
                    AirPlayPerf.ReconfigureEvent.FALLBACK,
                    elapsedNs,
                    reconfigureTarget,
                )
                Logger.w("Mirror: in-place codec reconfigure entered error state — rebuilding")
                perf.onCodecTimingReset("csd_codec_error_rebuild")
                rebuildDecoder(liveSurface)
                d = decoder ?: run {
                    perf.onFrameDropped(AirPlayPerf.DropReason.NO_DECODER)
                    return
                }
            } else {
                Logger.w("Mirror: decoder unhealthy — dropping, awaiting new SPS/PPS")
                perf.onFrameDropped(AirPlayPerf.DropReason.NO_DECODER)
                d.release(); decoder = null; configuredSurface = null; lastSps = null; lastPps = null
                return
            }
        }
        if (awaitingKeyframe) {
            // After a dropped frame the stream is reference-broken; skip until the next IDR so we
            // don't feed the decoder predicted frames with missing references (which smear/blocky).
            if (!frame.isKeyframe) {
                perf.onFrameDropped(AirPlayPerf.DropReason.AWAITING_IDR)
                return
            }
            awaitingKeyframe = false
            Logger.i("Mirror: resynced on keyframe after a dropped frame")
        }
        if (framePtsUs == 0L) Logger.i("Mirror: first video frame fed to decoder (${annexB.size}B)")
        val ptsUs = framePtsUs
        val queued = d.decodeNalUnit(annexB, ptsUs, frame.receivedNs)

        // Runtime CSD may be accepted but ignored by a vendor codec. Confirm the first new IDR is
        // released with the target output crop; otherwise replay it through the full-rebuild path.
        if (reconfigureProbeStartNs != 0L && frame.isKeyframe) {
            val probeStartNs = reconfigureProbeStartNs
            val confirmed = queued && d.awaitReconfiguredFrame(
                ptsUs,
                reconfigureTargetWidth,
                reconfigureTargetHeight,
                RECONFIGURE_PROBE_TIMEOUT_MS,
            )
            val elapsedNs = SystemClock.elapsedRealtimeNanos() - probeStartNs
            if (confirmed) {
                perf.onCodecReconfigure(
                    AirPlayPerf.ReconfigureEvent.CONFIRMED,
                    elapsedNs,
                    reconfigureTarget,
                )
                Logger.i("Mirror: no-flush CSD reconfigure confirmed for $reconfigureTarget")
                reconfigureProbeStartNs = 0L
                signalTransitionFrameReleased()
            } else {
                perf.onCodecReconfigure(
                    AirPlayPerf.ReconfigureEvent.FALLBACK,
                    elapsedNs,
                    reconfigureTarget,
                )
                Logger.w("Mirror: no-flush CSD probe validation failed — rebuilding")
                reconfigureProbeStartNs = 0L
                perf.onCodecTimingReset("csd_probe_failed_rebuild")
                rebuildDecoder(liveSurface)
                decoder?.let { rebuilt ->
                    awaitingKeyframe = false
                    val replayed = rebuilt.decodeNalUnit(annexB, ptsUs, frame.receivedNs)
                    if (replayed) {
                        rebuilt.awaitReconfiguredFrame(
                            ptsUs,
                            reconfigureTargetWidth,
                            reconfigureTargetHeight,
                            RECONFIGURE_PROBE_TIMEOUT_MS,
                        )
                        signalTransitionFrameReleased()
                    }
                } ?: perf.onFrameDropped(AirPlayPerf.DropReason.NO_DECODER)
            }
        } else if (transitionMaskPending && queued && frame.isKeyframe) {
            d.awaitReconfiguredFrame(
                ptsUs,
                reconfigureTargetWidth,
                reconfigureTargetHeight,
                RECONFIGURE_PROBE_TIMEOUT_MS,
            )
            signalTransitionFrameReleased()
        }
        framePtsUs += FRAME_INTERVAL_US
    }

    private fun signalTransitionFrameReleased() {
        if (!transitionMaskPending) return
        transitionMaskPending = false
        onMirrorTransitionFrameReleased()
    }

    /** Counts every Annex-B NAL in the access unit without logging per-frame details. */
    private fun inspectNalUnits(annexB: ByteArray) {
        var i = 0
        while (i + 3 < annexB.size) {
            val startCodeLength = when {
                i + 4 < annexB.size && annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 &&
                    annexB[i + 2].toInt() == 0 && annexB[i + 3].toInt() == 1 -> 4
                annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 &&
                    annexB[i + 2].toInt() == 1 -> 3
                else -> 0
            }
            if (startCodeLength != 0 && i + startCodeLength < annexB.size) {
                perf.onNalUnit(annexB[i + startCodeLength].toInt() and 0x1F)
                i += startCodeLength
            } else {
                i++
            }
        }
    }

    /** True if the Annex-B frame contains an IDR NAL unit (type 5) — a decodable resync point. */
    private fun isKeyframe(annexB: ByteArray): Boolean {
        var i = 0
        while (i + 3 < annexB.size) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
                if ((annexB[i + 3].toInt() and 0x1F) == 5) return true   // IDR slice
                i += 3
            } else {
                i++
            }
        }
        return false
    }

    /** The streaming Surface appears shortly after CONNECTED is emitted; poll briefly. */
    private fun awaitSurface(): Surface? {
        repeat(SURFACE_WAIT_TRIES) {
            if (!running) return null
            surfaceProvider()?.let { return it }
            try { Thread.sleep(SURFACE_WAIT_MS) } catch (_: InterruptedException) { return null }
        }
        return surfaceProvider()
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n == -1) return false
            read += n
        }
        return true
    }

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    companion object {
        private const val MAX_PAYLOAD = 8 * 1024 * 1024        // 8 MB sanity cap per frame
        private const val FRAME_INTERVAL_US = 1_000_000L / 60  // monotonic PTS hint (~60fps)
        private const val QUEUE_CAPACITY = 90                  // ~1.5s @60fps before dropping
        private const val SURFACE_WAIT_TRIES = 50
        private const val SURFACE_WAIT_MS = 100L
        private const val RECONFIGURE_PROBE_TIMEOUT_MS = 250L
        private const val TRANSITION_CAPTURE_TIMEOUT_MS = 120L
    }
}
