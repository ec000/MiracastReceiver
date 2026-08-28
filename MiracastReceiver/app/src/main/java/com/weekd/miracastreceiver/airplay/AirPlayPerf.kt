package com.weekd.miracastreceiver.airplay

import android.util.Log
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Per-session, low-overhead diagnostics for the AirPlay mirroring video path.
 *
 * All counters are reported once per second under the fixed [TAG]. A "rendered" frame here means
 * MediaCodec successfully released an output buffer to the Surface. Android does not expose the
 * actual SurfaceFlinger presentation time to this app, so display/VSYNC latency must be correlated
 * with SurfaceFlinger diagnostics rather than inferred from this counter.
 */
internal class AirPlayPerf(private val queueCapacity: Int) : VideoDecoder.PerformanceObserver {

    enum class DropReason { AWAITING_IDR, NO_DECODER, CODEC_INPUT }
    enum class ReconfigureEvent { ATTEMPT_QUEUED, CONFIRMED, FALLBACK }

    private class Counter {
        private val interval = AtomicLong()
        private val total = AtomicLong()

        fun add(delta: Long = 1L) {
            interval.addAndGet(delta)
            total.addAndGet(delta)
        }

        fun take(): Long = interval.getAndSet(0L)
        fun total(): Long = total.get()
    }

    private data class DistSnapshot(
        val count: Int,
        val averageNs: Double,
        val minNs: Long,
        val maxNs: Long,
        val p95Ns: Long,
    )

    /** Fixed-size primitive window: no allocation occurs in the per-frame recording path. */
    private class Distribution(private val capacity: Int = 512) {
        private val values = LongArray(capacity)
        private var count = 0

        @Synchronized
        fun addNanos(value: Long) {
            if (value < 0L || count >= capacity) return
            values[count++] = value
        }

        @Synchronized
        fun snapshotAndReset(): DistSnapshot? {
            if (count == 0) return null
            val snapshot = values.copyOf(count)
            count = 0
            Arrays.sort(snapshot)
            var sum = 0.0
            snapshot.forEach { sum += it.toDouble() }
            val p95Index = (ceil(snapshot.size * 0.95).toInt() - 1).coerceIn(0, snapshot.lastIndex)
            return DistSnapshot(
                count = snapshot.size,
                averageNs = sum / snapshot.size,
                minNs = snapshot.first(),
                maxNs = snapshot.last(),
                p95Ns = snapshot[p95Index],
            )
        }
    }

    private class FrameTiming(val receivedNs: Long, val inputNs: Long) {
        @Volatile var outputNs: Long = 0L
    }

    private val rxPackets = Counter()
    private val rxBytes = Counter()
    private val videoPackets = Counter()
    private val nalCount = Counter()
    private val idrCount = Counter()
    private val spsCount = Counter()
    private val ppsCount = Counter()
    private val frameReceived = Counter()
    private val frameDecodedInput = Counter()
    private val frameDecodedOutput = Counter()
    private val frameRendered = Counter()
    private val pacingOutputDrops = Counter()
    private val frameDropped = Counter()
    private val enqueued = Counter()
    private val dequeued = Counter()
    private val queueDrops = Counter()
    private val awaitingIdrDrops = Counter()
    private val noDecoderDrops = Counter()
    private val codecInputDrops = Counter()
    private val codecResetDrops = Counter()
    private val nonMonotonicPts = Counter()
    private val timingMisses = Counter()
    private val codecReuseAttempts = Counter()
    private val codecReuseConfirmed = Counter()
    private val codecReuseFallbacks = Counter()

    private val socketRead = Distribution()
    private val aesCtrDecrypt = Distribution()
    private val nalAssembly = Distribution()
    private val queueDwell = Distribution()
    private val codecInputWait = Distribution()
    private val receiveToCodecInput = Distribution()
    private val codecInputToOutput = Distribution()
    private val codecOutputToRelease = Distribution()
    private val totalPipeline = Distribution()
    private val arrivalDelta = Distribution()
    private val ptsDelta = Distribution()

    private val queueDepth = AtomicLong()
    private val queueMaxWindow = AtomicLong()
    private val queueMaxEver = AtomicLong()
    private val latestInputPtsUs = AtomicLong(NO_PTS)
    private val latestOutputPtsUs = AtomicLong(NO_PTS)
    private val latestRenderPtsUs = AtomicLong(NO_PTS)
    private val lastArrivalNs = AtomicLong(0L)
    private val timings = ConcurrentHashMap<Long, FrameTiming>()
    private val stopped = AtomicBoolean(false)

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, TAG).apply { isDaemon = true }
    }
    private var lastReportNs = 0L
    private var sessionStartNs = 0L

    fun start() {
        val now = elapsedNs()
        sessionStartNs = now
        lastReportNs = now
        Log.i(
            TAG,
            "sessionStart queueCapacity=$queueCapacity ptsSource=synthetic_30fps " +
                "renderDefinition=timed_release_30hz actualSurfacePresentation=unavailable",
        )
        executor.scheduleAtFixedRate(
            { runCatching { reportWindow() }.onFailure { Log.e(TAG, "report failed", it) } },
            1L,
            1L,
            TimeUnit.SECONDS,
        )
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        executor.shutdownNow()
        val durationMs = (elapsedNs() - sessionStartNs).coerceAtLeast(0L) / 1_000_000L
        Log.i(
            TAG,
            "sessionEnd durationMs=$durationMs rxPacketsTotal=${rxPackets.total()} " +
                "videoPacketsTotal=${videoPackets.total()} frameReceivedTotal=${frameReceived.total()} " +
                "codecInputTotal=${frameDecodedInput.total()} codecOutputTotal=${frameDecodedOutput.total()} " +
                "renderTotal=${frameRendered.total()} pacingOutputDropsTotal=${pacingOutputDrops.total()} " +
                "frameDroppedTotal=${frameDropped.total()} " +
                "queueMaxEver=${queueMaxEver.get()} timingMisses=${timingMisses.total()} " +
                "codecReuseAttempts=${codecReuseAttempts.total()} " +
                "codecReuseConfirmed=${codecReuseConfirmed.total()} " +
                "codecReuseFallbacks=${codecReuseFallbacks.total()}",
        )
        timings.clear()
    }

    fun onPacketReceived(payloadBytes: Int, payloadType: Int, readStartNs: Long, receivedNs: Long) {
        rxPackets.add()
        // The fixed 128-byte AirPlay mirror header is part of the bytes received from the socket.
        rxBytes.add(payloadBytes.toLong() + MIRROR_HEADER_BYTES)
        socketRead.addNanos(receivedNs - readStartNs)
        if (payloadType == 0) {
            videoPackets.add()
            frameReceived.add()
            val previous = lastArrivalNs.getAndSet(receivedNs)
            if (previous != 0L) arrivalDelta.addNanos(receivedNs - previous)
        }
    }

    fun onAesCtrDecrypt(durationNs: Long) = aesCtrDecrypt.addNanos(durationNs)
    fun onNalAssembly(durationNs: Long) = nalAssembly.addNanos(durationNs)

    fun onNalUnit(type: Int) {
        nalCount.add()
        when (type) {
            5 -> idrCount.add()
            7 -> spsCount.add()
            8 -> ppsCount.add()
        }
    }

    fun onEnqueued(depth: Int) {
        enqueued.add()
        updateQueueDepth(depth)
    }

    fun onDequeued(depth: Int) {
        dequeued.add()
        updateQueueDepth(depth)
    }

    fun onQueueCleared() = updateQueueDepth(0)

    fun onFrameDequeued(enqueuedNs: Long, dequeuedNs: Long) {
        queueDwell.addNanos(dequeuedNs - enqueuedNs)
    }

    fun onQueueItemDropped(wasFrame: Boolean) {
        queueDrops.add()
        if (wasFrame) frameDropped.add()
    }

    fun onFrameDropped(reason: DropReason) {
        frameDropped.add()
        when (reason) {
            DropReason.AWAITING_IDR -> awaitingIdrDrops.add()
            DropReason.NO_DECODER -> noDecoderDrops.add()
            DropReason.CODEC_INPUT -> codecInputDrops.add()
        }
    }

    override fun onCodecConfigured(
        codecName: String,
        hardwareAccelerated: Boolean,
        softwareOnly: Boolean,
        lowLatencySupported: Boolean,
        lowLatencyConfigured: Boolean,
        formatSummary: String,
    ) {
        Log.i(
            TAG,
            "codecConfigured name=$codecName hardwareAccelerated=$hardwareAccelerated " +
                "softwareOnly=$softwareOnly lowLatencySupported=$lowLatencySupported " +
                "lowLatencyConfigured=$lowLatencyConfigured $formatSummary",
        )
    }

    override fun onOutputFormatChanged(formatSummary: String) {
        Log.i(TAG, "outputFormatChanged $formatSummary")
    }

    fun onCodecTimingReset(reason: String) {
        val discarded = timings.size.toLong()
        timings.clear()
        if (discarded > 0L) {
            codecResetDrops.add(discarded)
            frameDropped.add(discarded)
        }
        Log.i(TAG, "codecTimingReset reason=$reason discardedInFlight=$discarded")
    }

    fun onCodecReconfigure(
        event: ReconfigureEvent,
        durationNs: Long,
        target: String,
    ) {
        when (event) {
            ReconfigureEvent.ATTEMPT_QUEUED -> codecReuseAttempts.add()
            ReconfigureEvent.CONFIRMED -> codecReuseConfirmed.add()
            ReconfigureEvent.FALLBACK -> codecReuseFallbacks.add()
        }
        Log.i(
            TAG,
            "codecReconfigure strategy=csd_idr_no_flush event=${event.name.lowercase(Locale.US)} " +
                "durationMs=${String.format(Locale.US, "%.3f", durationNs / 1_000_000.0)} " +
                "target=$target queueDepth=${queueDepth.get()}",
        )
    }

    override fun onCodecInputWait(durationNs: Long) {
        codecInputWait.addNanos(durationNs)
    }

    override fun onCodecInputQueued(presentationTimeUs: Long, receivedNs: Long, queuedNs: Long) {
        frameDecodedInput.add()
        receiveToCodecInput.addNanos(queuedNs - receivedNs)

        val previousPts = latestInputPtsUs.getAndSet(presentationTimeUs)
        if (previousPts != NO_PTS) {
            val deltaUs = presentationTimeUs - previousPts
            ptsDelta.addNanos(deltaUs * 1_000L)
            if (deltaUs <= 0L) nonMonotonicPts.add()
        }

        if (timings.size >= MAX_IN_FLIGHT_TIMINGS) {
            timingMisses.add(timings.size.toLong())
            timings.clear()
        }
        timings[presentationTimeUs] = FrameTiming(receivedNs, queuedNs)
    }

    override fun onCodecInputDropped() {
        onFrameDropped(DropReason.CODEC_INPUT)
    }

    override fun onCodecOutput(presentationTimeUs: Long, outputNs: Long) {
        frameDecodedOutput.add()
        latestOutputPtsUs.set(presentationTimeUs)
        val timing = timings[presentationTimeUs]
        if (timing == null) {
            timingMisses.add()
        } else {
            timing.outputNs = outputNs
            codecInputToOutput.addNanos(outputNs - timing.inputNs)
        }
    }

    override fun onFrameReleased(presentationTimeUs: Long, releasedNs: Long) {
        frameRendered.add()
        latestRenderPtsUs.set(presentationTimeUs)
        val timing = timings.remove(presentationTimeUs)
        if (timing == null) {
            timingMisses.add()
        } else {
            if (timing.outputNs != 0L) codecOutputToRelease.addNanos(releasedNs - timing.outputNs)
            totalPipeline.addNanos(releasedNs - timing.receivedNs)
        }
    }

    override fun onOutputFrameDropped(presentationTimeUs: Long) {
        pacingOutputDrops.add()
        timings.remove(presentationTimeUs)
    }

    @Synchronized
    private fun reportWindow() {
        if (stopped.get()) return
        val now = elapsedNs()
        val elapsedSec = ((now - lastReportNs).coerceAtLeast(1L)).toDouble() / 1_000_000_000.0
        lastReportNs = now

        val rxPacketsNow = rxPackets.take()
        val rxBytesNow = rxBytes.take()
        val videoPacketsNow = videoPackets.take()
        val nalNow = nalCount.take()
        val idrNow = idrCount.take()
        val spsNow = spsCount.take()
        val ppsNow = ppsCount.take()
        val receivedNow = frameReceived.take()
        val inputNow = frameDecodedInput.take()
        val outputNow = frameDecodedOutput.take()
        val renderNow = frameRendered.take()
        val pacingDropNow = pacingOutputDrops.take()
        val droppedNow = frameDropped.take()
        val enqueueNow = enqueued.take()
        val dequeueNow = dequeued.take()
        val queueDropNow = queueDrops.take()
        val awaitIdrDropNow = awaitingIdrDrops.take()
        val noDecoderDropNow = noDecoderDrops.take()
        val codecInputDropNow = codecInputDrops.take()
        val codecResetDropNow = codecResetDrops.take()
        val nonMonotonicNow = nonMonotonicPts.take()
        val timingMissNow = timingMisses.take()

        val currentDepth = queueDepth.get()
        val maxDepth = queueMaxWindow.getAndSet(currentDepth)
        val socket = socketRead.snapshotAndReset()
        val decrypt = aesCtrDecrypt.snapshotAndReset()
        val assembly = nalAssembly.snapshotAndReset()
        val dwell = queueDwell.snapshotAndReset()
        val inputWait = codecInputWait.snapshotAndReset()
        val receiveInput = receiveToCodecInput.snapshotAndReset()
        val decode = codecInputToOutput.snapshotAndReset()
        val outputRelease = codecOutputToRelease.snapshotAndReset()
        val total = totalPipeline.snapshotAndReset()
        val arrivals = arrivalDelta.snapshotAndReset()
        val pts = ptsDelta.snapshotAndReset()

        Log.i(
            TAG,
            "windowMs=${(elapsedSec * 1000.0).toLong()} rxPackets=$rxPacketsNow rxBytes=$rxBytesNow " +
                "rxMbps=${rateMbps(rxBytesNow, elapsedSec)} videoPackets=$videoPacketsNow " +
                "nalCount=$nalNow idrCount=$idrNow spsCount=$spsNow ppsCount=$ppsNow",
        )
        Log.i(
            TAG,
            "frameReceived=$receivedNow frameDecodedInput=$inputNow frameDecodedOutput=$outputNow " +
                "frameRendered=$renderNow frameDropped=$droppedNow inputFps=${rate(inputNow, elapsedSec)} " +
                "outputFps=${rate(outputNow, elapsedSec)} renderFps=${rate(renderNow, elapsedSec)} " +
                "pacingOutputDrops=$pacingDropNow " +
                "videoQueueDepth=$currentDepth videoQueueMaxDepth=$maxDepth queueMaxEver=${queueMaxEver.get()} " +
                "enqueueRate=${rate(enqueueNow, elapsedSec)} dequeueRate=${rate(dequeueNow, elapsedSec)} " +
                "codecInFlight=${timings.size}",
        )
        Log.i(
            TAG,
            "drops queue=$queueDropNow awaitingIdr=$awaitIdrDropNow noDecoder=$noDecoderDropNow " +
                "codecInput=$codecInputDropNow codecReset=$codecResetDropNow " +
                "total=${frameDropped.total()} timingMisses=$timingMissNow " +
                "latestInputPts=${latestInputPtsUs.get()} latestOutputPts=${latestOutputPtsUs.get()} " +
                "latestRenderPts=${latestRenderPtsUs.get()} " +
                "inputOutputPtsDiffMs=${ptsDiffMs(latestInputPtsUs.get(), latestOutputPtsUs.get())} " +
                "renderPtsDiffMs=${ptsDiffMs(latestInputPtsUs.get(), latestRenderPtsUs.get())}",
        )
        Log.i(
            TAG,
            "latencyMs(avg/min/max/p95) socketRead=${formatDist(socket)} aesCtrDecrypt=${formatDist(decrypt)} " +
                "nalAssembly=${formatDist(assembly)} queueDwell=${formatDist(dwell)} " +
                "codecInputWait=${formatDist(inputWait)} networkToCodecInput=${formatDist(receiveInput)} " +
                "codecInputToOutput=${formatDist(decode)} codecOutputToRenderRelease=${formatDist(outputRelease)} " +
                "totalPipeline=${formatDist(total)} codecInputQueueDelay=${averageMs(receiveInput)} " +
                "codecOutputDelay=${averageMs(decode)} decodeLatencyMs=${averageMs(decode)} " +
                "endToEndPipelineLatencyMs=${averageMs(total)}",
        )
        Log.i(
            TAG,
            "timingMs(avg/min/max/p95) arrivalDelta=${formatDist(arrivals)} ptsDelta=${formatDist(pts)} " +
                "ptsNonMonotonic=$nonMonotonicNow ptsSource=synthetic_30fps",
        )
    }

    private fun updateQueueDepth(depth: Int) {
        val value = depth.coerceAtLeast(0).toLong()
        queueDepth.set(value)
        updateMax(queueMaxWindow, value)
        updateMax(queueMaxEver, value)
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val old = target.get()
            if (value <= old || target.compareAndSet(old, value)) return
        }
    }

    private fun formatDist(value: DistSnapshot?): String {
        if (value == null) return "na"
        return String.format(
            Locale.US,
            "%.2f/%.2f/%.2f/%.2f",
            value.averageNs / 1_000_000.0,
            value.minNs / 1_000_000.0,
            value.maxNs / 1_000_000.0,
            value.p95Ns / 1_000_000.0,
        )
    }

    private fun averageMs(value: DistSnapshot?): String =
        value?.let { String.format(Locale.US, "%.2f", it.averageNs / 1_000_000.0) } ?: "na"

    private fun rate(count: Long, elapsedSec: Double): String =
        String.format(Locale.US, "%.1f", count / elapsedSec)

    private fun rateMbps(bytes: Long, elapsedSec: Double): String =
        String.format(Locale.US, "%.3f", bytes * 8.0 / 1_000_000.0 / elapsedSec)

    private fun ptsDiffMs(newerUs: Long, olderUs: Long): String =
        if (newerUs == NO_PTS || olderUs == NO_PTS) "na"
        else String.format(Locale.US, "%.3f", (newerUs - olderUs) / 1_000.0)

    private fun elapsedNs(): Long = android.os.SystemClock.elapsedRealtimeNanos()

    companion object {
        const val TAG = "AirPlayPerf"
        private const val MIRROR_HEADER_BYTES = 128L
        private const val MAX_IN_FLIGHT_TIMINGS = 2_048
        private const val NO_PTS = -1L
    }
}
