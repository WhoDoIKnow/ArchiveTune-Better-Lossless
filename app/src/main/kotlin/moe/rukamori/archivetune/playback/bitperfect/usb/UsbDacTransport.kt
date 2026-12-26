/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.playback.bitperfect.usb

import android.content.Context
import dev.usbdac.BitPerfectBlocker
import dev.usbdac.BitPerfectState
import dev.usbdac.DacConfig
import dev.usbdac.DacDeviceInfo
import dev.usbdac.DacErrorCode
import dev.usbdac.DacEvent
import dev.usbdac.DacException
import dev.usbdac.DacSession
import dev.usbdac.DacState
import dev.usbdac.DacStream
import dev.usbdac.DacVolume
import dev.usbdac.HandBack
import dev.usbdac.StartupVolume
import dev.usbdac.StreamRequest
import dev.usbdac.StreamState
import dev.usbdac.UsbDac
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import moe.rukamori.archivetune.playback.bitperfect.BitPerfectTransport
import moe.rukamori.archivetune.playback.bitperfect.BitPerfectTransportException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

internal data class UsbDacDiagnostics(
    val bitPerfect: Boolean?,
    val blocker: String?,
    val blockerDescription: String?,
    val streamState: StreamState?,
    val sessionState: DacState,
    val softwareGain: Float,
    val hardwareVolume: Boolean,
)

/**
 * Direct USB output backed by johnneerdael/usbdac. One transport owns one DacSession and one
 * DacStream; the session is closed when the transport is released.
 */
internal class UsbDacTransport private constructor(
    val dacInfo: DacDeviceInfo,
    val dacSession: DacSession,
    val dacStream: DacStream,
    override val deviceName: String,
    private val scope: CoroutineScope,
    private val onEvent: (DacEvent) -> Unit,
    private val onStatusChanged: () -> Unit,
) : BitPerfectTransport {
    override val sampleRate: Int = dacStream.format.sampleRate
    override val channelCount: Int = dacStream.format.channels
    override val outputBits: Int = dacStream.format.subslotBytes * 8
    override val validBits: Int = dacStream.format.validBits
    override val bufferSizeFrames: Long =
        max(1L, sampleRate.toLong() * dacSession.config.bufferTargetMs / 1000L)
    override val releasesWhenIdle: Boolean = true

    @Volatile
    override var failure: String? = null
        private set

    @Volatile
    private var lastPlayedFrames: Long = 0L

    @Volatile
    private var softwareGain: Float = 1f

    private val closed = AtomicBoolean(false)
    private val jobs = ArrayList<Job>(4)

    val dacVolume: DacVolume?
        get() = dacSession.volume?.takeIf { it.available }

    init {
        jobs +=
            dacSession.events
                .onEach { event ->
                    if (closed.get()) return@onEach
                    when (event) {
                        is DacEvent.DeviceLost -> failure = "USB disconnected"
                        is DacEvent.StreamFailed -> failure = describe(event.error)
                        else -> Unit
                    }
                    onEvent(event)
                    onStatusChanged()
                }.launchIn(scope)
        jobs +=
            dacStream.bitPerfect
                .onEach { if (!closed.get()) onStatusChanged() }
                .launchIn(scope)
        jobs +=
            dacStream.state
                .onEach { if (!closed.get()) onStatusChanged() }
                .launchIn(scope)
    }

    fun markDetached() {
        failure = "USB disconnected"
    }

    fun setSoftwareGain(gain: Float) {
        val safe = gain.coerceIn(0f, 16f)
        if (kotlin.math.abs(safe - softwareGain) < 0.000001f) return
        if (closed.get()) return
        try {
            dacStream.setSoftwareGain(safe)
            softwareGain = safe
            onStatusChanged()
        } catch (error: DacException) {
            if (error.code == DacErrorCode.INVALID_STATE) return
            throw mapFailure(error)
        }
    }

    fun diagnostics(): UsbDacDiagnostics {
        val state = runCatching { dacStream.bitPerfect.value }.getOrNull()
        val stats = runCatching { dacStream.stats() }.getOrNull()
        val verified = stats?.bitPerfect ?: (state?.isVerified == true)
        val blocker =
            stats?.bitPerfectBlocker
                ?: (state as? BitPerfectState.NotVerified)?.blocker
        val description =
            blocker?.description
                ?: (state as? BitPerfectState.NotVerified)?.reason
        val streamState = stats?.state ?: runCatching { dacStream.state.value }.getOrNull()
        return UsbDacDiagnostics(
            bitPerfect = verified,
            blocker = blocker?.name,
            blockerDescription = description,
            streamState = streamState,
            sessionState = dacSession.state.value,
            softwareGain = stats?.softwareGain ?: softwareGain,
            hardwareVolume = dacSession.volume?.available == true,
        )
    }

    override fun write(buffer: ByteBuffer): Int {
        failure?.let { throw BitPerfectTransportException(it) }
        return try {
            dacStream.write(buffer)
        } catch (error: DacException) {
            throw fail(error)
        }
    }

    override fun play() {
        failure?.let { throw BitPerfectTransportException(it) }
        try {
            dacStream.play()
        } catch (error: DacException) {
            throw fail(error)
        }
        onStatusChanged()
    }

    override fun pause() {
        failure?.let { throw BitPerfectTransportException(it) }
        try {
            dacStream.pause()
        } catch (error: DacException) {
            throw fail(error)
        }
        onStatusChanged()
    }

    override fun flush() {
        failure?.let { throw BitPerfectTransportException(it) }
        try {
            dacStream.flush()
        } catch (error: DacException) {
            throw fail(error)
        }
        lastPlayedFrames = 0L
        onStatusChanged()
    }

    override fun stop() {
        failure?.let { throw BitPerfectTransportException(it) }
        try {
            dacStream.drain()
        } catch (error: DacException) {
            throw fail(error)
        }
        onStatusChanged()
    }

    override fun playedFrames(): Long {
        if (closed.get()) return lastPlayedFrames
        val played = runCatching { dacStream.playedFrames }.getOrDefault(lastPlayedFrames)
        if (played > lastPlayedFrames) lastPlayedFrames = played
        return lastPlayedFrames
    }

    override fun release() {
        if (!closed.compareAndSet(false, true)) return
        jobs.forEach { it.cancel() }
        jobs.clear()
        runCatching { dacStream.close() }
        runCatching { dacSession.close() }
    }

    private fun fail(error: DacException): BitPerfectTransportException {
        val mapped = mapFailure(error)
        failure = mapped.message ?: "USB output failed"
        onStatusChanged()
        return mapped
    }

    companion object {
        const val REASON_VOLUME_UNAVAILABLE = "volume_unavailable"

        fun open(
            context: Context,
            dacInfo: DacDeviceInfo,
            sampleRate: Int,
            channels: Int,
            sourceBits: Int,
            fixedLevel: Boolean,
            scope: CoroutineScope,
            onEvent: (DacEvent) -> Unit,
            onStatusChanged: () -> Unit,
        ): UsbDacTransport {
            val config =
                if (fixedLevel) {
                    DacConfig(
                        requireHardwareVolume = false,
                        startupVolume = StartupVolume.Keep,
                        handBack = HandBack.KEEP,
                    )
                } else {
                    DacConfig(
                        requireHardwareVolume = false,
                        startupVolume = StartupVolume.Attenuate(),
                        handBack = HandBack.RESTORE_ORIGINAL,
                    )
                }
            val session =
                try {
                    UsbDac.open(context.applicationContext, dacInfo, config)
                } catch (error: DacException) {
                    throw mapFailure(error)
                }
            try {
                val request = StreamRequest.pcm(sampleRate, channels, sourceBits)
                val format = session.negotiate(request)
                val stream = session.openStream(format)
                return UsbDacTransport(
                    dacInfo = dacInfo,
                    dacSession = session,
                    dacStream = stream,
                    deviceName = dacInfo.productName.takeIf { it.isNotBlank() } ?: "USB",
                    scope = scope,
                    onEvent = onEvent,
                    onStatusChanged = onStatusChanged,
                )
            } catch (error: Throwable) {
                runCatching { session.close() }
                throw mapFailure(error)
            }
        }

        fun mapFailure(error: Throwable): BitPerfectTransportException =
            when (error) {
                is BitPerfectTransportException -> error
                is DacException -> BitPerfectTransportException(describe(error), error)
                else -> BitPerfectTransportException(error.message ?: "USB output failed", error)
            }

        private fun describe(error: DacException): String =
            when (error.code) {
                DacErrorCode.VOLUME_UNAVAILABLE -> REASON_VOLUME_UNAVAILABLE
                DacErrorCode.PERMISSION_DENIED -> "permission_denied"
                DacErrorCode.BUSY -> "busy"
                DacErrorCode.DEVICE_LOST -> "USB disconnected"
                DacErrorCode.OPEN_FAILED -> "cannot_open_usb"
                DacErrorCode.UNSUPPORTED,
                DacErrorCode.INVALID_ARGUMENT,
                DacErrorCode.CLOCK_UNVERIFIED,
                DacErrorCode.IMPLICIT_FEEDBACK_UNSUPPORTED,
                -> "unsupported"
                else -> error.detail.takeIf { it.isNotBlank() } ?: error.code.name.lowercase()
            }
    }
}
