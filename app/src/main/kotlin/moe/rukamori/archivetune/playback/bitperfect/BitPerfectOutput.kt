/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 *
 * Adapted from BitChord (https://github.com/kushagrasinghx/BitChord),
 * playback/audio/bitperfect/BitPerfectOutput.kt, Copyright (C) 2026 BitChord Project,
 * licensed under the Apache License, Version 2.0.
 */

package moe.rukamori.archivetune.playback.bitperfect

import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.compose.runtime.Immutable
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.usbdac.DacDeviceInfo
import dev.usbdac.DacEvent
import dev.usbdac.DacHotplugEvent
import dev.usbdac.DacState
import dev.usbdac.DacVolume
import dev.usbdac.UsbDac
import dev.usbdac.controls.DacVolumeKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.rukamori.archivetune.constants.UsbBitPerfectDriver
import moe.rukamori.archivetune.playback.bitperfect.usb.UsbDacDiagnostics
import moe.rukamori.archivetune.playback.bitperfect.usb.UsbDacTransport
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

enum class BitPerfectFallback {
    NONE,
    UNAVAILABLE,
    NO_HARDWARE_VOLUME,
}

enum class BitPerfectEvent {
    OUTPUT_CHANGED,
    DAC_DETACHED,
}

enum class BitPerfectConnectionState {
    DISCONNECTED,
    PERMISSION_REQUIRED,
    READY,
    OPENING,
    STREAMING,
    LOST,
}

@Immutable
data class BitPerfectStatus(
    val dacName: String? = null,
    val permissionRequired: Boolean = false,
    val active: Boolean = false,
    val exact: Boolean = true,
    val sampleRateHz: Int = 0,
    val outputBits: Int = 0,
    val fallback: BitPerfectFallback = BitPerfectFallback.NONE,
    val connectionState: BitPerfectConnectionState = BitPerfectConnectionState.DISCONNECTED,
    val bitPerfect: Boolean? = null,
    val bitPerfectBlocker: String? = null,
    val bitPerfectBlockerDescription: String? = null,
    val hardwareVolumeAvailable: Boolean? = null,
    val softwareGainActive: Boolean = false,
    val volumePercent: Int = 0,
    val fixedLevel: Boolean = false,
)

@Singleton
class BitPerfectOutput
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) {
        private val appContext = context.applicationContext
        private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        @Volatile
        private var volumeFraction: Float = currentMediaFraction()

        @Volatile
        private var lastObservedSystemVolumeIndex: Int = currentMediaIndex()

        @Volatile
        private var lastSyncedSystemVolumeIndex: Int = lastObservedSystemVolumeIndex

        @Volatile
        private var lastVolumeRequestAtMs: Long = 0L

        private val _volumePercent = MutableStateFlow(percentOf(volumeFraction))
        val volumePercent: StateFlow<Int> = _volumePercent.asStateFlow()

        private val _status =
            MutableStateFlow(
                BitPerfectStatus(volumePercent = percentOf(volumeFraction)),
            )
        val status: StateFlow<BitPerfectStatus> = _status.asStateFlow()

        private val _events = MutableSharedFlow<BitPerfectEvent>(extraBufferCapacity = 8)
        val events: SharedFlow<BitPerfectEvent> = _events.asSharedFlow()

        private val _dacClaimed = MutableStateFlow(false)
        val dacClaimed: StateFlow<Boolean> = _dacClaimed.asStateFlow()

        private val _dacVolume = MutableStateFlow<DacVolume?>(null)
        val dacVolume: StateFlow<DacVolume?> = _dacVolume.asStateFlow()

        @Volatile
        var enabled = false
            private set

        @Volatile
        private var driver = UsbBitPerfectDriver.ANDROID

        @Volatile
        private var allowFixedVolume = false

        @Volatile
        private var directReleasedAtMs = 0L

        private var owner: Any? = null
        private var activeTransport: BitPerfectTransport? = null
        private val failedFormats = HashSet<String>()
        private var failedDeviceKey = NO_DEVICE
        private var hotplugJob: Job? = null
        private val volumeJobs = ArrayList<Job>(2)
        private var volumeObserverRegistered = false
        private var requestedPermissionFor: String? = null

        private val volumeObserver =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    onSystemMediaVolumeChanged()
                }
            }

        val ownsUsbDisconnectHandling: Boolean
            get() {
                if (!enabled || driver != UsbBitPerfectDriver.DIRECT) return false
                val dac = attachedDac() ?: return false
                return hasPermission(dac)
            }

        internal val silenced: Boolean
            get() = !allowFixedVolume && volumeFraction <= 0f && driver == UsbBitPerfectDriver.DIRECT

        @Synchronized
        fun configure(
            enabled: Boolean,
            driver: UsbBitPerfectDriver,
            allowFixedVolume: Boolean,
        ): Boolean {
            val effectiveDriver = if (isMixerSupported) driver else UsbBitPerfectDriver.DIRECT
            if (this.enabled == enabled && this.driver == effectiveDriver && this.allowFixedVolume == allowFixedVolume) {
                return false
            }
            val wasDirectVolumeBound = this.enabled && this.driver == UsbBitPerfectDriver.DIRECT && !this.allowFixedVolume
            this.enabled = enabled
            this.driver = effectiveDriver
            this.allowFixedVolume = allowFixedVolume
            failedFormats.clear()
            _status.update { it.copy(fallback = BitPerfectFallback.NONE) }
            val directVolumeBound = enabled && effectiveDriver == UsbBitPerfectDriver.DIRECT && !allowFixedVolume
            if (directVolumeBound && !wasDirectVolumeBound) {
                // Bind the DAC to the device's media volume the first time direct output is enabled.
                volumeFraction = currentMediaFraction()
                lastObservedSystemVolumeIndex = currentMediaIndex()
                lastSyncedSystemVolumeIndex = lastObservedSystemVolumeIndex
                _volumePercent.value = percentOf(volumeFraction)
            }
            if (enabled && effectiveDriver == UsbBitPerfectDriver.DIRECT) startHotplugWatch() else stopHotplugWatch()
            updateVolumeObserver()
            applyActiveVolumePolicy()
            publishVolumeState(syncSystemVolume = false)
            refreshDevice()
            return true
        }

        fun refreshDevice() {
            var name: String? = null
            var permissionRequired = false
            var claimed = false
            var connection = BitPerfectConnectionState.DISCONNECTED
            if (enabled && driver == UsbBitPerfectDriver.DIRECT) {
                val dac = attachedDac()
                if (dac != null) {
                    name = dac.productName.takeIf { it.isNotBlank() } ?: DEFAULT_DEVICE_NAME
                    permissionRequired = !hasPermission(dac)
                    if (permissionRequired) {
                        connection = BitPerfectConnectionState.PERMISSION_REQUIRED
                        requestUsbPermissionInternal(force = false)
                    } else {
                        claimed = true
                        connection =
                            if (synchronized(this) { activeTransport != null }) {
                                BitPerfectConnectionState.STREAMING
                            } else {
                                BitPerfectConnectionState.READY
                            }
                    }
                }
            } else if (enabled) {
                audioManager.usbOutputDevice()?.let { device ->
                    name = device.usbDisplayName()
                    claimed = isMixerSupported && UsbBitPerfectTransport.supportsBitPerfect(audioManager, device)
                    connection = if (claimed) BitPerfectConnectionState.READY else BitPerfectConnectionState.DISCONNECTED
                }
            }
            val active = synchronized(this) { activeTransport }
            _dacClaimed.value = claimed || active != null
            _status.update { current ->
                if (active != null) {
                    if (current.dacName == name && current.connectionState == BitPerfectConnectionState.STREAMING) {
                        current
                    } else {
                        current.copy(
                            dacName = name,
                            permissionRequired = false,
                            connectionState = BitPerfectConnectionState.STREAMING,
                        )
                    }
                } else if (
                    current.dacName == name &&
                    current.permissionRequired == permissionRequired &&
                    current.connectionState == connection
                ) {
                    current
                } else {
                    current.copy(
                        dacName = name,
                        permissionRequired = permissionRequired,
                        connectionState = connection,
                        fallback =
                            if (name != current.dacName || permissionRequired != current.permissionRequired) {
                                BitPerfectFallback.NONE
                            } else {
                                current.fallback
                            },
                    )
                }
            }
            (active as? UsbDacTransport)?.let(::publishDiagnostics)
        }

        fun requestUsbPermission() {
            if (enabled && driver == UsbBitPerfectDriver.DIRECT) requestUsbPermissionInternal(force = true)
        }

        /**
         * Sets the DAC level from a 0..1 device-media-volume fraction. In fixed-level mode the
         * output stays at 100% and this call is ignored.
         */
        fun setDeviceVolume(fraction: Float) {
            if (driver == UsbBitPerfectDriver.DIRECT && allowFixedVolume) return
            val clamped = fraction.coerceIn(0f, 1f)
            volumeFraction = clamped
            val logicalPercent = percentOf(clamped)
            _volumePercent.value = logicalPercent
            if (driver == UsbBitPerfectDriver.DIRECT && !allowFixedVolume) {
                applyFractionToActive(clamped)
                syncSystemMediaVolume(logicalPercent)
            }
            _status.update {
                it.copy(
                    volumePercent = effectiveVolumePercent(),
                    fixedLevel = allowFixedVolume,
                )
            }
        }

        /**
         * Foreground volume keys. Returns true when the event belongs to the direct USB volume
         * binding and must be consumed by the Activity.
         */
        fun handleVolumeKey(event: KeyEvent): Boolean {
            if (!enabled || driver != UsbBitPerfectDriver.DIRECT || allowFixedVolume) return false
            if (event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
                return false
            }
            val transport = synchronized(this) { activeTransport as? UsbDacTransport }
            val hardwareVolume = _dacVolume.value
            if (transport == null && hardwareVolume == null) return false
            if (hardwareVolume != null) return DacVolumeKeys.handle(event, hardwareVolume)
            if (event.action != KeyEvent.ACTION_DOWN) return true
            val direction = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
            setDeviceVolume((volumeFraction + direction / VOLUME_KEY_STEPS.toFloat()).coerceIn(0f, 1f))
            return true
        }

        internal fun normalOutputPending(): Boolean {
            val releasedAt = directReleasedAtMs
            if (releasedAt == 0L) return false
            if (SystemClock.elapsedRealtime() - releasedAt > DIRECT_HANDBACK_MS) {
                directReleasedAtMs = 0L
                return false
            }
            val returned = audioManager.usbOutputDevice() != null
            if (returned) directReleasedAtMs = 0L
            return !returned
        }

        @Synchronized
        internal fun canOpen(
            sampleRate: Int,
            channelCount: Int,
            sourceBits: Int,
            requester: Any,
            reportUnsupported: Boolean,
        ): Boolean {
            if (!enabled) return false
            if (owner != null && owner !== requester) return false
            val key = formatKey(sampleRate, channelCount, sourceBits)
            val supported =
                if (driver == UsbBitPerfectDriver.DIRECT) {
                    val dac = attachedDac() ?: return false
                    if (!hasPermission(dac)) return false
                    sampleRate > 0 &&
                        channelCount in 1..2 &&
                        sourceBits in 16..32 &&
                        key !in failuresFor("dac:${dac.deviceName}")
                } else {
                    if (!isMixerSupported) return false
                    val device = audioManager.usbOutputDevice() ?: return false
                    key !in failuresFor("android:${device.id}") &&
                        UsbBitPerfectTransport.matchingFormat(audioManager, device, sampleRate, channelCount, sourceBits) != null
                }
            if (!supported && reportUnsupported) {
                _status.update { current ->
                    if (current.active || current.fallback != BitPerfectFallback.NONE) {
                        current
                    } else {
                        current.copy(fallback = BitPerfectFallback.UNAVAILABLE)
                    }
                }
            }
            return supported
        }

        internal fun open(
            sampleRate: Int,
            channelCount: Int,
            sourceBits: Int,
            requester: Any,
        ): BitPerfectTransport {
            var direct = false
            var dac: DacDeviceInfo? = null
            synchronized(this) {
                if (!enabled) throw BitPerfectTransportException("off")
                if (owner != null && owner !== requester) throw BitPerfectTransportException("busy")
                direct = driver == UsbBitPerfectDriver.DIRECT
                if (direct) {
                    val attached = attachedDac() ?: throw BitPerfectTransportException("no_usb")
                    if (!hasPermission(attached)) throw BitPerfectTransportException("permission_denied")
                    dac = attached
                }
            }
            val transport =
                if (direct) {
                    val info = checkNotNull(dac)
                    _status.update {
                        it.copy(
                            dacName = info.productName.takeIf { name -> name.isNotBlank() } ?: DEFAULT_DEVICE_NAME,
                            permissionRequired = false,
                            connectionState = BitPerfectConnectionState.OPENING,
                        )
                    }
                    try {
                        UsbDacTransport.open(
                            context = appContext,
                            dacInfo = info,
                            sampleRate = sampleRate,
                            channels = channelCount,
                            sourceBits = sourceBits,
                            fixedLevel = allowFixedVolume,
                            scope = scope,
                            onEvent = ::onTransportEvent,
                            onStatusChanged = ::onTransportStatusChanged,
                        )
                    } catch (error: BitPerfectTransportException) {
                        _status.update {
                            it.copy(
                                connectionState =
                                    if (enabled && driver == UsbBitPerfectDriver.DIRECT && attachedDac() != null) {
                                        BitPerfectConnectionState.READY
                                    } else {
                                        BitPerfectConnectionState.DISCONNECTED
                                    },
                            )
                        }
                        throw error
                    }
                } else {
                    if (!isMixerSupported) throw BitPerfectTransportException("android_version")
                    UsbBitPerfectTransport.open(audioManager, sampleRate, channelCount, sourceBits)
                }
            val attached =
                synchronized(this) {
                    if (enabled && (owner == null || owner === requester)) {
                        owner = requester
                        activeTransport = transport
                        true
                    } else {
                        false
                    }
                }
            if (!attached) {
                runCatching { transport.release() }
                throw BitPerfectTransportException("off")
            }
            if (transport is UsbDacTransport) {
                attachSession(transport)
                publishDiagnostics(transport)
                _status.update {
                    it.copy(
                        dacName = transport.deviceName,
                        permissionRequired = false,
                        connectionState = BitPerfectConnectionState.STREAMING,
                    )
                }
            }
            return transport
        }

        @Synchronized
        internal fun release(requester: Any) {
            if (owner !== requester) return
            if (activeTransport is UsbDacTransport) directReleasedAtMs = SystemClock.elapsedRealtime()
            owner = null
            activeTransport = null
            cancelVolumeJobs()
            _dacVolume.value = null
            if (!enabled) _dacClaimed.value = false
            _status.value =
                BitPerfectStatus(
                    dacName = _status.value.dacName,
                    permissionRequired = _status.value.permissionRequired,
                    fallback = _status.value.fallback,
                    connectionState =
                        if (enabled && driver == UsbBitPerfectDriver.DIRECT) {
                            if (_status.value.dacName != null) {
                                BitPerfectConnectionState.READY
                            } else {
                                BitPerfectConnectionState.DISCONNECTED
                            }
                        } else {
                            _status.value.connectionState
                        },
                    volumePercent = effectiveVolumePercent(),
                    fixedLevel = allowFixedVolume,
                )
            refreshDevice()
        }

        @Synchronized
        internal fun markFailed(
            sampleRate: Int,
            channelCount: Int,
            sourceBits: Int,
            reason: String,
        ) {
            failuresFor(currentDeviceKey()).add(formatKey(sampleRate, channelCount, sourceBits))
            Timber.tag(TAG).i("Bit-perfect output unavailable (%s) for %d Hz/%d ch/%d-bit", reason, sampleRate, channelCount, sourceBits)
            val fallback =
                if (reason == UsbDacTransport.REASON_VOLUME_UNAVAILABLE) {
                    BitPerfectFallback.NO_HARDWARE_VOLUME
                } else {
                    BitPerfectFallback.UNAVAILABLE
                }
            _status.value =
                BitPerfectStatus(
                    dacName = _status.value.dacName,
                    permissionRequired = _status.value.permissionRequired,
                    fallback = fallback,
                    connectionState =
                        if (enabled && driver == UsbBitPerfectDriver.DIRECT && _status.value.dacName != null) {
                            BitPerfectConnectionState.READY
                        } else {
                            _status.value.connectionState
                        },
                    volumePercent = effectiveVolumePercent(),
                    fixedLevel = allowFixedVolume,
                )
        }

        internal fun publishActive(
            transport: BitPerfectTransport,
            exact: Boolean,
        ) {
            val usb = transport as? UsbDacTransport
            _status.update { current ->
                current.copy(
                    dacName = transport.deviceName,
                    permissionRequired = false,
                    active = true,
                    exact = exact,
                    sampleRateHz = transport.sampleRate,
                    outputBits = transport.validBits,
                    fallback = BitPerfectFallback.NONE,
                    connectionState = if (usb != null) BitPerfectConnectionState.STREAMING else current.connectionState,
                    fixedLevel = allowFixedVolume,
                    volumePercent = effectiveVolumePercent(),
                )
            }
            usb?.let(::publishDiagnostics)
        }

        private fun onUsbDevicesChanged() {
            synchronized(this) { failedFormats.clear() }
            refreshDevice()
            _events.tryEmit(BitPerfectEvent.OUTPUT_CHANGED)
        }

        private fun onUsbDeviceDetached(device: DacDeviceInfo) {
            val streaming =
                synchronized(this) {
                    (activeTransport as? UsbDacTransport)?.takeIf { it.dacInfo.deviceName == device.deviceName }
                }
            streaming?.markDetached()
            if (requestedPermissionFor == device.deviceName) requestedPermissionFor = null
            if (enabled && driver == UsbBitPerfectDriver.DIRECT) {
                if (streaming != null) {
                    _status.update { it.copy(connectionState = BitPerfectConnectionState.LOST) }
                }
                _events.tryEmit(BitPerfectEvent.DAC_DETACHED)
            }
            onUsbDevicesChanged()
        }

        private fun onTransportEvent(event: DacEvent) {
            val transport = synchronized(this) { activeTransport as? UsbDacTransport }
            when (event) {
                is DacEvent.DeviceLost -> {
                    if (enabled && driver == UsbBitPerfectDriver.DIRECT) {
                        _events.tryEmit(BitPerfectEvent.DAC_DETACHED)
                    }
                    _status.update { it.copy(connectionState = BitPerfectConnectionState.LOST) }
                    transport?.let(::publishDiagnostics)
                }
                else -> transport?.let(::publishDiagnostics)
            }
        }

        private fun onTransportStatusChanged() {
            val transport = synchronized(this) { activeTransport as? UsbDacTransport } ?: return
            publishDiagnostics(transport)
        }

        private fun publishDiagnostics(transport: UsbDacTransport) {
            if (synchronized(this) { activeTransport !== transport }) return
            val diagnostics: UsbDacDiagnostics = transport.diagnostics()
            val connection =
                when (diagnostics.sessionState) {
                    DacState.LOST -> BitPerfectConnectionState.LOST
                    DacState.CLOSED -> BitPerfectConnectionState.DISCONNECTED
                    DacState.READY, DacState.STREAMING -> BitPerfectConnectionState.STREAMING
                }
            _status.update { current ->
                current.copy(
                    dacName = transport.deviceName,
                    permissionRequired = false,
                    connectionState = connection,
                    bitPerfect = diagnostics.bitPerfect,
                    bitPerfectBlocker = diagnostics.blocker,
                    bitPerfectBlockerDescription = diagnostics.blockerDescription,
                    hardwareVolumeAvailable = diagnostics.hardwareVolume,
                    softwareGainActive = diagnostics.softwareGain != 1f,
                    fixedLevel = allowFixedVolume,
                    volumePercent = effectiveVolumePercent(),
                )
            }
        }

        @Synchronized
        private fun attachSession(transport: UsbDacTransport) {
            cancelVolumeJobsLocked()
            applyVolumePolicy(transport)
            val volume = transport.dacSession.volume ?: return
            volumeJobs +=
                volume.state
                    .drop(1)
                    .onEach { state -> onHardwareVolumeState(transport, state.fraction) }
                    .launchIn(scope)
            volumeJobs +=
                volume.control
                    .drop(1)
                    .onEach { applyVolumePolicy(transport) }
                    .launchIn(scope)
        }

        private fun onHardwareVolumeState(
            transport: UsbDacTransport,
            fraction: Double,
        ) {
            if (synchronized(this) { activeTransport !== transport }) return
            if (!enabled || driver != UsbBitPerfectDriver.DIRECT || allowFixedVolume) return
            if (transport.dacVolume == null) return
            if (!fraction.isFinite()) return
            if (SystemClock.elapsedRealtime() - lastVolumeRequestAtMs < VOLUME_ECHO_WINDOW_MS) return
            val clamped = fraction.toFloat().coerceIn(0f, 1f)
            if (abs(clamped - volumeFraction) <= VOLUME_SYNC_TOLERANCE) return
            volumeFraction = clamped
            _volumePercent.value = percentOf(clamped)
            publishVolumeState(syncSystemVolume = true)
        }

        @Synchronized
        private fun cancelVolumeJobs() {
            cancelVolumeJobsLocked()
        }

        private fun cancelVolumeJobsLocked() {
            volumeJobs.forEach { it.cancel() }
            volumeJobs.clear()
        }

        private fun applyActiveVolumePolicy() {
            val transport = synchronized(this) { activeTransport as? UsbDacTransport } ?: return
            applyVolumePolicy(transport)
        }

        private fun applyVolumePolicy(transport: UsbDacTransport) {
            if (synchronized(this) { activeTransport !== transport } || !enabled || driver != UsbBitPerfectDriver.DIRECT) {
                _dacVolume.value = null
                return
            }
            if (allowFixedVolume) {
                _dacVolume.value = null
                runCatching { transport.setSoftwareGain(1f) }
                return
            }
            val volume = transport.dacVolume
            if (volume != null) {
                _dacVolume.value = volume
                runCatching { transport.setSoftwareGain(1f) }
                runCatching { volume.setFraction(volumeFraction.toDouble()) }
                lastVolumeRequestAtMs = SystemClock.elapsedRealtime()
            } else {
                _dacVolume.value = null
                runCatching { transport.setSoftwareGain(softwareGainFor(volumeFraction)) }
            }
        }

        private fun applyFractionToActive(fraction: Float) {
            val transport = synchronized(this) { activeTransport as? UsbDacTransport } ?: return
            if (!enabled || driver != UsbBitPerfectDriver.DIRECT || allowFixedVolume) return
            val volume = transport.dacVolume
            if (volume != null) {
                _dacVolume.value = volume
                runCatching { transport.setSoftwareGain(1f) }
                runCatching { volume.setFraction(fraction.toDouble()) }
                lastVolumeRequestAtMs = SystemClock.elapsedRealtime()
            } else {
                _dacVolume.value = null
                runCatching { transport.setSoftwareGain(softwareGainFor(fraction)) }
            }
        }

        private fun publishVolumeState(syncSystemVolume: Boolean) {
            val logicalPercent = percentOf(volumeFraction)
            _volumePercent.value = logicalPercent
            if (syncSystemVolume && enabled && driver == UsbBitPerfectDriver.DIRECT && !allowFixedVolume) {
                syncSystemMediaVolume(logicalPercent)
            }
            val hardwareAvailable =
                synchronized(this) { (activeTransport as? UsbDacTransport)?.dacVolume != null }
            _status.update {
                it.copy(
                    volumePercent = effectiveVolumePercent(),
                    fixedLevel = allowFixedVolume,
                    hardwareVolumeAvailable =
                        if (it.active || synchronized(this) { activeTransport != null }) {
                            hardwareAvailable
                        } else {
                            it.hardwareVolumeAvailable
                        },
                )
            }
        }

        private fun effectiveVolumePercent(): Int =
            if (allowFixedVolume) 100 else percentOf(volumeFraction)

        private fun softwareGainFor(fraction: Float): Float {
            val level = fraction.coerceIn(0f, 1f)
            if (level <= 0f) return 0f
            if (level >= 1f) return 1f
            val db = SOFTWARE_GAIN_FLOOR_DB * (1.0 - level)
            return 10.0.pow(db / 20.0).toFloat().coerceIn(0f, 1f)
        }

        private fun onSystemMediaVolumeChanged() {
            val max = runCatching { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (max <= 0) return
            val index =
                runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }
                    .getOrDefault(lastObservedSystemVolumeIndex)
                    .coerceIn(0, max)
            if (index == lastObservedSystemVolumeIndex) return
            lastObservedSystemVolumeIndex = index
            if (index == lastSyncedSystemVolumeIndex) return
            lastSyncedSystemVolumeIndex = NO_VOLUME_INDEX
            if (!enabled || driver != UsbBitPerfectDriver.DIRECT || allowFixedVolume) return
            setDeviceVolume(index.toFloat() / max)
        }

        private fun syncSystemMediaVolume(percent: Int) {
            val max = runCatching { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (max <= 0) return
            val target =
                ((percent.coerceIn(0, 100) / 100f) * max)
                    .roundToInt()
                    .coerceIn(0, max)
            val current =
                runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }
                    .getOrDefault(target)
            if (current == target) {
                lastObservedSystemVolumeIndex = target
                lastSyncedSystemVolumeIndex = target
                return
            }
            val result = runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
            if (result.isSuccess) {
                lastObservedSystemVolumeIndex = target
                lastSyncedSystemVolumeIndex = target
            } else {
                lastSyncedSystemVolumeIndex = NO_VOLUME_INDEX
            }
        }

        private fun updateVolumeObserver() {
            val shouldObserve = enabled && driver == UsbBitPerfectDriver.DIRECT && !allowFixedVolume
            if (shouldObserve && !volumeObserverRegistered) {
                runCatching {
                    appContext.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver)
                    volumeObserverRegistered = true
                }
            } else if (!shouldObserve && volumeObserverRegistered) {
                runCatching { appContext.contentResolver.unregisterContentObserver(volumeObserver) }
                volumeObserverRegistered = false
            }
        }

        private fun startHotplugWatch() {
            if (hotplugJob?.isActive == true) return
            hotplugJob =
                UsbDac.hotplug(appContext)
                    .onEach(::onHotplugEvent)
                    .launchIn(scope)
        }

        private fun stopHotplugWatch() {
            hotplugJob?.cancel()
            hotplugJob = null
        }

        private fun onHotplugEvent(event: DacHotplugEvent) {
            when (event) {
                is DacHotplugEvent.Attached -> {
                    if (requestedPermissionFor == event.device.deviceName) requestedPermissionFor = null
                    onUsbDevicesChanged()
                }
                is DacHotplugEvent.PermissionGranted -> {
                    requestedPermissionFor = null
                    onUsbDevicesChanged()
                }
                is DacHotplugEvent.Detached -> onUsbDeviceDetached(event.device)
            }
        }

        private fun requestUsbPermissionInternal(force: Boolean) {
            val dac = attachedDac() ?: return
            if (hasPermission(dac)) return
            if (!force && requestedPermissionFor == dac.deviceName) return
            requestedPermissionFor = dac.deviceName
            scope.launch {
                if (hasPermission(dac)) {
                    requestedPermissionFor = null
                    onUsbDevicesChanged()
                    return@launch
                }
                runCatching {
                    UsbDac.requestPermission(appContext, dac) { granted ->
                        if (granted) {
                            requestedPermissionFor = null
                            onUsbDevicesChanged()
                        }
                    }
                }.onFailure { requestedPermissionFor = null }
            }
        }

        private fun attachedDac(): DacDeviceInfo? =
            runCatching { UsbDac.attachedDacs(appContext).firstOrNull() }.getOrNull()

        private fun hasPermission(dac: DacDeviceInfo): Boolean =
            runCatching { UsbDac.hasPermission(appContext, dac) }.getOrDefault(false)

        private fun currentDeviceKey(): String =
            if (driver == UsbBitPerfectDriver.DIRECT) {
                "dac:" + (attachedDac()?.deviceName ?: NO_DEVICE)
            } else {
                "android:" + (audioManager.usbOutputDevice()?.id ?: NO_DEVICE)
            }

        private fun failuresFor(deviceKey: String): MutableSet<String> {
            if (failedDeviceKey != deviceKey) {
                failedFormats.clear()
                failedDeviceKey = deviceKey
            }
            return failedFormats
        }

        private fun currentMediaIndex(): Int =
            runCatching {
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (max <= 0) 0 else audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
            }.getOrDefault(0)

        private fun currentMediaFraction(): Float {
            val max = runCatching { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (max <= 0) return DEFAULT_VOLUME_FRACTION
            val current = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            return current.coerceIn(0, max).toFloat() / max
        }

        private fun percentOf(fraction: Float): Int =
            (fraction.coerceIn(0f, 1f) * 100f).roundToInt().coerceIn(0, 100)

        private fun formatKey(
            sampleRate: Int,
            channelCount: Int,
            sourceBits: Int,
        ) = "$sampleRate/$channelCount/$sourceBits"

        companion object {
            private const val TAG = "BitPerfectOutput"
            private const val NO_DEVICE = "none"
            private const val NO_VOLUME_INDEX = -1
            private const val DIRECT_HANDBACK_MS = 3000L
            private const val DEFAULT_VOLUME_FRACTION = 0.25f
            private const val DEFAULT_DEVICE_NAME = "USB"
            private const val VOLUME_KEY_STEPS = 16
            private const val VOLUME_ECHO_WINDOW_MS = 750L
            private const val VOLUME_SYNC_TOLERANCE = 0.005f
            private const val SOFTWARE_GAIN_FLOOR_DB = -60.0

            @get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            val isMixerSupported: Boolean
                get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        }
    }
