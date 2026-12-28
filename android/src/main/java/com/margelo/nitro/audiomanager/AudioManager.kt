package com.margelo.nitro.audiomanager

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager as SysAudioManager
import android.os.Build
import android.util.Log
import com.facebook.proguard.annotations.DoNotStrip
import com.margelo.nitro.NitroModules
import com.margelo.nitro.core.Promise
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

data class Listener<T>(
  val id: Double,
  val callback: T
)

@DoNotStrip
class AudioManager : HybridAudioManagerSpec() {

  companion object {
    private const val TAG = "AudioManager"
  }

  private val sessionExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "NitroAudioManagerSession").apply { isDaemon = true }
  }

  @Volatile
  private var cachedAudioManager: SysAudioManager? = null

  private fun requireAudioManager(): SysAudioManager {
    cachedAudioManager?.let { return it }
    val ctx = NitroModules.applicationContext
      ?: throw IllegalStateException("AudioManager: applicationContext is null")
    val resolved = ctx.getSystemService(Context.AUDIO_SERVICE) as SysAudioManager
    cachedAudioManager = resolved
    return resolved
  }

  init {
    NitroModules.applicationContext?.let { ctx ->
      cachedAudioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as SysAudioManager
      Log.d(TAG, "AudioManager initialized via init{}")
    } ?: run {
      Log.e(TAG, "AudioManager: applicationContext was null during init")
    }
  }

  private val interruptionListeners = CopyOnWriteArrayList<Listener<(InterruptionEvent) -> Unit>>()
  private val routeChangeListeners = CopyOnWriteArrayList<Listener<(RouteChangeEvent) -> Unit>>()
  private val volumeListeners = CopyOnWriteArrayList<Listener<(Double) -> Unit>>()
  private val listenerRegistrationLock = Any()

  private var volumeReceiver: VolumeReceiver? = null
  private var deviceCallbackRegistered = false
  private val nextListenerId = AtomicInteger(0)

  @Volatile
  private var lastRoute: Array<PortDescription> = emptyArray()
  private var currentFocusRequest: AudioFocusRequest? = null
  private val hasAudioFocus = AtomicBoolean(false)

  @Volatile
  private var focusGainType: Int = SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
  @Volatile
  private var usage: Int = AudioAttributes.USAGE_MEDIA
  @Volatile
  private var contentType: Int = AudioAttributes.CONTENT_TYPE_MUSIC
  @Volatile
  private var willPauseWhenDucked: Boolean = true
  @Volatile
  private var acceptsDelayedFocusGain: Boolean = false

  private fun runOnSessionExecutor(work: () -> Unit): Promise<Unit> {
    val promise = Promise<Unit>()
    sessionExecutor.execute {
      try {
        work()
        promise.resolve(Unit)
      } catch (t: Throwable) {
        promise.reject(t)
      }
    }
    return promise
  }

  private val focusCallback = SysAudioManager.OnAudioFocusChangeListener { focus ->
    val type = when (focus) {
      SysAudioManager.AUDIOFOCUS_LOSS,
      SysAudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
      SysAudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
        hasAudioFocus.set(false)
        InterruptionType.BEGAN
      }
      SysAudioManager.AUDIOFOCUS_GAIN,
      SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
      SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
      SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE -> {
        hasAudioFocus.set(true)
        InterruptionType.ENDED
      }
      else -> {
        hasAudioFocus.set(false)
        InterruptionType.BEGAN
      }
    }

    val reason = when (focus) {
      SysAudioManager.AUDIOFOCUS_LOSS,
      SysAudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
      SysAudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> InterruptionReason.APPWASSUSPENDED
      else -> InterruptionReason.DEFAULT
    }

    val ev = InterruptionEvent(type, reason)
    interruptionListeners.forEach { it.callback(ev) }
  }

  private val deviceCallback = object : AudioDeviceCallback() {
    override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) {
      dispatchRouteChange(RouteChangeReason.NEWDEVICEAVAILABLE)
    }

    override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) {
      dispatchRouteChange(RouteChangeReason.OLDDEVICEUNAVAILABLE)
    }
  }

  override fun addInterruptionListener(callback: (InterruptionEvent) -> Unit): Double {
    val id = nextListenerId.getAndIncrement().toDouble()
    interruptionListeners.add(Listener(id, callback))
    return id
  }

  override fun removeInterruptionListener(id: Double) {
    interruptionListeners.removeAll { it.id == id }
  }

  override fun addRouteChangeListener(callback: (RouteChangeEvent) -> Unit): Double {
    val id = nextListenerId.getAndIncrement().toDouble()
    synchronized(listenerRegistrationLock) {
      if (!deviceCallbackRegistered) {
        val am = requireAudioManager()
        lastRoute = am
          .getDevices(SysAudioManager.GET_DEVICES_OUTPUTS)
          .map { mapToPort(it) }
          .toTypedArray()
        am.registerAudioDeviceCallback(deviceCallback, null)
        deviceCallbackRegistered = true
      }
      routeChangeListeners.add(Listener(id, callback))
    }
    return id
  }

  override fun removeRouteChangeListener(id: Double) {
    synchronized(listenerRegistrationLock) {
      routeChangeListeners.removeAll { it.id == id }
      if (routeChangeListeners.isEmpty() && deviceCallbackRegistered) {
        try {
          requireAudioManager().unregisterAudioDeviceCallback(deviceCallback)
        } catch (e: Throwable) {
          Log.w(TAG, "Failed to unregister AudioDeviceCallback: ${e.message}")
        }
        deviceCallbackRegistered = false
        lastRoute = emptyArray()
      }
    }
  }

  private fun dispatchRouteChange(reason: RouteChangeReason) {
    val am = cachedAudioManager ?: return
    val currentRoute = am
      .getDevices(SysAudioManager.GET_DEVICES_OUTPUTS)
      .map { mapToPort(it) }
      .toTypedArray()

    val ev = RouteChangeEvent(
      prevRoute = lastRoute,
      currentRoute = currentRoute,
      reason = reason
    )

    lastRoute = currentRoute
    routeChangeListeners.forEach { it.callback(ev) }
  }

  private inner class VolumeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
        val am = cachedAudioManager ?: return
        val current = am.getStreamVolume(SysAudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(SysAudioManager.STREAM_MUSIC)
        val normalized = if (max > 0) current.toDouble() / max.toDouble() else 0.0
        volumeListeners.forEach { it.callback(normalized) }
      }
    }
  }

  override fun addVolumeListener(callback: (Double) -> Unit): Double {
    val id = nextListenerId.getAndIncrement().toDouble()
    synchronized(listenerRegistrationLock) {
      if (volumeReceiver == null) {
        val receiver = VolumeReceiver()
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        NitroModules.applicationContext?.let { ctx ->
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
          } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            ctx.registerReceiver(receiver, filter)
          }
          volumeReceiver = receiver
        }
      }
      volumeListeners.add(Listener(id, callback))
    }
    return id
  }

  override fun removeVolumeListener(id: Double) {
    synchronized(listenerRegistrationLock) {
      volumeListeners.removeAll { it.id == id }
      if (volumeListeners.isEmpty()) {
        volumeReceiver?.let { receiver ->
          try {
            NitroModules.applicationContext?.unregisterReceiver(receiver)
          } catch (e: IllegalArgumentException) {
            Log.w(TAG, "VolumeReceiver was already unregistered: ${e.message}")
          }
          volumeReceiver = null
        }
      }
    }
  }

  override fun getSystemVolume(): Double {
    val am = requireAudioManager()
    val current = am.getStreamVolume(SysAudioManager.STREAM_MUSIC)
    val max = am.getStreamMaxVolume(SysAudioManager.STREAM_MUSIC)
    return if (max > 0) current.toDouble() / max.toDouble() else 0.0
  }

  override fun setSystemVolume(value: Double, showUI: Boolean): Promise<Unit> = runOnSessionExecutor {
    val am = requireAudioManager()
    val maxVolume = am.getStreamMaxVolume(SysAudioManager.STREAM_MUSIC)
    val newVolume = (value.coerceIn(0.0, 1.0) * maxVolume).roundToInt()
    val flags = if (showUI) SysAudioManager.FLAG_SHOW_UI else 0

    am.setStreamVolume(
      SysAudioManager.STREAM_MUSIC,
      newVolume,
      flags
    )
  }

  override fun isActive(): Boolean {
    return hasAudioFocus.get()
  }

  override fun activate(warningCallback: (AudioSessionWarning) -> Unit): Promise<Unit> =
    runOnSessionExecutor {
      val am = requireAudioManager()

      val attrs = AudioAttributes.Builder()
        .setUsage(usage)
        .setContentType(contentType)
        .build()

      val request = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        AudioFocusRequest.Builder(focusGainType)
          .setAudioAttributes(attrs)
          .setWillPauseWhenDucked(willPauseWhenDucked)
          .setAcceptsDelayedFocusGain(acceptsDelayedFocusGain)
          .setOnAudioFocusChangeListener(focusCallback)
          .build()
      } else {
        null
      }

      val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && request != null) {
        currentFocusRequest = request
        am.requestAudioFocus(request)
      } else {
        @Suppress("DEPRECATION")
        am.requestAudioFocus(
          focusCallback,
          SysAudioManager.STREAM_MUSIC,
          focusGainType
        )
      }

      when (result) {
        SysAudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
          hasAudioFocus.set(true)
        }
        SysAudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
          hasAudioFocus.set(false)
          warningCallback(
            AudioSessionWarning(
              name = "AUDIO_FOCUS_DELAYED",
              message = "Android audio focus request was delayed."
            )
          )
        }
        else -> {
          hasAudioFocus.set(false)
          throw Exception("Audio focus request failed: $result")
        }
      }
    }

  override fun deactivate(
    restorePreviousSessionOnDeactivation: Boolean,
    fallbackToAmbientCategoryAndLeaveActiveForVolumeListener: Boolean,
    warningCallback: (AudioSessionWarning) -> Unit
  ): Promise<Unit> = runOnSessionExecutor {
    val am = requireAudioManager()
    val request = currentFocusRequest
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && request != null) {
      am.abandonAudioFocusRequest(request)
      currentFocusRequest = null
    } else {
      @Suppress("DEPRECATION")
      am.abandonAudioFocus(focusCallback)
    }
    hasAudioFocus.set(false)
  }

  /**
   * Returns the buffer-size / sample-rate = seconds of latency per buffer.
   * E.g. 256 frames @ 48 000 Hz ≈ 5.3 ms = 0.0053 s
   */
  override fun getOutputLatency(): Double {
    val am = requireAudioManager()
    val srStr = am.getProperty(SysAudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
    val bufStr = am.getProperty(SysAudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)

    if (srStr == null || bufStr == null) {
      Log.w(TAG, "Output latency props unavailable")
      return -1.0
    }

    val sampleRate = srStr.toIntOrNull() ?: return -1.0
    val framesPerBuf = bufStr.toIntOrNull() ?: return -1.0

    return framesPerBuf.toDouble() / sampleRate.toDouble()
  }

  /**
   * On Android S+ you can query the input buffer size; on older releases it's not exposed.
   */
  override fun getInputLatency(): Double {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val am = requireAudioManager()
      val inFramesStr = am.getProperty("android.media.property.INPUT_FRAMES_PER_BUFFER")
      val srStr = am.getProperty(SysAudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
      val inFrames = inFramesStr?.toIntOrNull() ?: return -1.0
      val sr = srStr?.toIntOrNull() ?: return -1.0
      return inFrames.toDouble() / sr.toDouble()
    }
    return -1.0
  }

  private fun mapToPort(device: AudioDeviceInfo): PortDescription {
    val type = when (device.type) {
      AudioDeviceInfo.TYPE_BUILTIN_MIC -> PortType.BUILTINMIC
      AudioDeviceInfo.TYPE_WIRED_HEADSET,
      AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> PortType.HEADSETMIC
      AudioDeviceInfo.TYPE_LINE_ANALOG,
      AudioDeviceInfo.TYPE_LINE_DIGITAL -> PortType.LINEIN

      AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> PortType.BLUETOOTHA2DP
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> PortType.BLUETOOTHHFP
      AudioDeviceInfo.TYPE_HEARING_AID,
      AudioDeviceInfo.TYPE_BLE_HEADSET,
      AudioDeviceInfo.TYPE_BLE_SPEAKER,
      AudioDeviceInfo.TYPE_BLE_BROADCAST -> PortType.BLUETOOTHLE

      AudioDeviceInfo.TYPE_HDMI -> PortType.HDMI
      AudioDeviceInfo.TYPE_USB_DEVICE,
      AudioDeviceInfo.TYPE_USB_HEADSET -> PortType.USBAUDIO

      AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> PortType.BUILTINSPEAKER
      AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
      AudioDeviceInfo.TYPE_TELEPHONY -> PortType.BUILTINRECEIVER

      else -> PortType.UNKNOWN
    }

    return PortDescription(
      portName = device.productName?.toString() ?: "Unknown",
      portType = type,
      uid = device.id.toString(),
      channels = device.channelCounts.takeIf { it.isNotEmpty() }?.map { it.toDouble() }?.toDoubleArray(),
      isDataSourceSupported = true,
      selectedDataSourceId = null
    )
  }

  private fun isBluetoothDevice(device: AudioDeviceInfo): Boolean {
    return when (device.type) {
      AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
      AudioDeviceInfo.TYPE_HEARING_AID,
      AudioDeviceInfo.TYPE_BLE_HEADSET,
      AudioDeviceInfo.TYPE_BLE_SPEAKER,
      AudioDeviceInfo.TYPE_BLE_BROADCAST -> true
      else -> false
    }
  }

  private fun isWiredDevice(device: AudioDeviceInfo): Boolean {
    return when (device.type) {
      AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
      AudioDeviceInfo.TYPE_WIRED_HEADSET,
      AudioDeviceInfo.TYPE_USB_HEADSET,
      AudioDeviceInfo.TYPE_USB_DEVICE -> true
      else -> false
    }
  }

  private fun getRoutedOutputFromAttributes(): AudioDeviceInfo? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      return null
    }

    val attributes = AudioAttributes.Builder()
      .setUsage(usage)
      .setContentType(contentType)
      .build()

    return requireAudioManager().getAudioDevicesForAttributes(attributes)
      .firstOrNull { it.isSink }
  }

  override fun getCategoryCompatibleInputs(): Array<PortDescription> {
    val inputs = requireAudioManager().getDevices(SysAudioManager.GET_DEVICES_INPUTS)
    return inputs.map { mapToPort(it) }.toTypedArray()
  }

  override fun getCurrentInputRoutes(): Array<PortDescription> {
    val am = requireAudioManager()
    val inputs = am.getDevices(SysAudioManager.GET_DEVICES_INPUTS)

    val activeFromCommunicationDevice: AudioDeviceInfo? =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        am.communicationDevice?.takeIf { it.isSource }
      } else {
        null
      }

    val activeFromLegacyFlags: AudioDeviceInfo? = when {
      @Suppress("DEPRECATION")
      am.isWiredHeadsetOn -> inputs.firstOrNull { isWiredDevice(it) }

      @Suppress("DEPRECATION")
      am.isBluetoothScoOn -> inputs.firstOrNull {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
      }

      else -> inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    val chosen = activeFromCommunicationDevice
      ?: activeFromLegacyFlags
      ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
      ?: inputs.firstOrNull()

    return chosen
      ?.let { arrayOf(mapToPort(it)) }
      ?: arrayOf()
  }

  override fun getCurrentOutputRoutes(): Array<PortDescription> {
    val am = requireAudioManager()
    val outputs = am.getDevices(SysAudioManager.GET_DEVICES_OUTPUTS)

    val activeFromAttributes = getRoutedOutputFromAttributes()

    val activeFromCommunicationDevice: AudioDeviceInfo? =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        am.communicationDevice?.takeIf { it.isSink }
      } else {
        null
      }

    val activeFromLegacyFlags: AudioDeviceInfo? = when {
      @Suppress("DEPRECATION")
      am.isBluetoothA2dpOn -> outputs.firstOrNull {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
        it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
      }

      @Suppress("DEPRECATION")
      am.isWiredHeadsetOn -> outputs.firstOrNull { isWiredDevice(it) }

      @Suppress("DEPRECATION")
      am.isSpeakerphoneOn -> outputs.firstOrNull {
        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
      }

      else -> outputs.firstOrNull {
        it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
        it.type == AudioDeviceInfo.TYPE_TELEPHONY
      }
    }

    val active = activeFromAttributes
      ?: activeFromCommunicationDevice
      ?: activeFromLegacyFlags
      ?: outputs.firstOrNull { isBluetoothDevice(it) }
      ?: outputs.firstOrNull { isWiredDevice(it) }
      ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
      ?: outputs.firstOrNull {
        it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
        it.type == AudioDeviceInfo.TYPE_TELEPHONY
      }
      ?: outputs.firstOrNull()

    return active
      ?.let { arrayOf(mapToPort(it)) }
      ?: arrayOf()
  }

  override fun forceOutputToSpeaker(warningCallback: (AudioSessionWarning) -> Unit) {
    // no-op on Android
  }

  override fun cancelForcedOutputToSpeaker() {
    // no-op on Android
  }

  override fun setOutputMuted(
    muted: Boolean,
    warningCallback: (AudioSessionWarning) -> Unit
  ): Promise<Unit> {
    // no-op on Android
    return Promise.resolved(Unit)
  }

  override fun isWiredHeadphonesConnected(): Boolean {
    val outputs = requireAudioManager().getDevices(SysAudioManager.GET_DEVICES_OUTPUTS)
    return outputs.any { isWiredDevice(it) }
  }

  override fun isBluetoothHeadphonesConnected(): Boolean {
    val outputs = requireAudioManager().getDevices(SysAudioManager.GET_DEVICES_OUTPUTS)
    return outputs.any { isBluetoothDevice(it) }
  }

  override fun getAudioSessionStatusIOS(): AudioSessionStatus? {
    // no-op on Android
    return null
  }

  override fun getAudioManagerStatusAndroid(): AudioManagerStatus? {
    val am = requireAudioManager()
    val mode = when {
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
        am.mode == SysAudioManager.MODE_CALL_SCREENING ->
          AudioMode.CALLSCREENING
      am.mode == SysAudioManager.MODE_RINGTONE ->
          AudioMode.RINGTONE
      am.mode == SysAudioManager.MODE_IN_CALL ->
          AudioMode.INCALL
      am.mode == SysAudioManager.MODE_IN_COMMUNICATION ->
          AudioMode.INCOMMUNICATION
      else ->
          AudioMode.NORMAL
    }

    val ringer = when (am.ringerMode) {
      SysAudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
      SysAudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
      else -> RingerMode.NORMAL
    }

    val focusGainEnum = when (focusGainType) {
      SysAudioManager.AUDIOFOCUS_GAIN -> AudioFocusGainType.GAIN
      SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT -> AudioFocusGainType.GAINTRANSIENT
      SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK -> AudioFocusGainType.GAINTRANSIENTMAYDUCK
      SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE -> AudioFocusGainType.GAINTRANSIENTEXCLUSIVE
      else -> AudioFocusGainType.GAIN
    }

    val usageEnum = when (usage) {
      AudioAttributes.USAGE_ALARM -> AudioUsage.ALARM
      AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY -> AudioUsage.ASSISTANCEACCESSIBILITY
      AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> AudioUsage.ASSISTANCENAVIGATIONGUIDANCE
      AudioAttributes.USAGE_ASSISTANCE_SONIFICATION -> AudioUsage.ASSISTANCESONIFICATION
      AudioAttributes.USAGE_ASSISTANT -> AudioUsage.ASSISTANT
      AudioAttributes.USAGE_GAME -> AudioUsage.GAME
      AudioAttributes.USAGE_MEDIA -> AudioUsage.MEDIA
      AudioAttributes.USAGE_NOTIFICATION -> AudioUsage.NOTIFICATION
      AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
      AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
      AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST -> AudioUsage.NOTIFICATION
      AudioAttributes.USAGE_NOTIFICATION_EVENT -> AudioUsage.NOTIFICATIONEVENT
      AudioAttributes.USAGE_NOTIFICATION_RINGTONE -> AudioUsage.NOTIFICATIONRINGTONE
      AudioAttributes.USAGE_UNKNOWN -> AudioUsage.UNKNOWN
      AudioAttributes.USAGE_VOICE_COMMUNICATION -> AudioUsage.VOICECOMMUNICATION
      AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING -> AudioUsage.VOICECOMMUNICATIONSIGNALLING
      else -> AudioUsage.UNKNOWN
    }

    val contentEnum = when (contentType) {
      AudioAttributes.CONTENT_TYPE_MOVIE -> AudioContentType.MOVIE
      AudioAttributes.CONTENT_TYPE_MUSIC -> AudioContentType.MUSIC
      AudioAttributes.CONTENT_TYPE_SONIFICATION -> AudioContentType.SONIFICATION
      AudioAttributes.CONTENT_TYPE_SPEECH -> AudioContentType.SPEECH
      else -> AudioContentType.UNKNOWN
    }

    return AudioManagerStatus(
      mode = mode,
      ringerMode = ringer,
      focusGain = focusGainEnum,
      usage = usageEnum,
      contentType = contentEnum,
      willPauseWhenDucked = willPauseWhenDucked,
      acceptsDelayedFocusGain = acceptsDelayedFocusGain
    )
  }

  override fun configureAudioSession(
    category: String,
    mode: String,
    policy: String,
    categoryOptions: Array<String>,
    prefersNoInterruptionFromSystemAlerts: Boolean,
    prefersInterruptionOnRouteDisconnect: Boolean,
    allowHapticsAndSystemSoundsDuringRecording: Boolean,
    prefersEchoCancelledInput: Boolean,
    warningCallback: (AudioSessionWarning) -> Unit
  ): Promise<Unit> {
    // no-op on Android
    return Promise.resolved(Unit)
  }

  override fun configureAudioManager(
    focusGain: String,
    usage: String,
    contentType: String,
    willPauseWhenDucked: Boolean,
    acceptsDelayedFocusGain: Boolean
  ) {
    focusGainType = when (focusGain) {
      "Gain", "GAIN" -> SysAudioManager.AUDIOFOCUS_GAIN
      "GainTransient", "GAIN_TRANSIENT" -> SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT
      "GainTransientMayDuck", "GAIN_TRANSIENT_MAY_DUCK" -> SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
      "GainTransientExclusive", "GAIN_TRANSIENT_EXCLUSIVE" -> SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
      "GainTransientAllowPause", "GAIN_TRANSIENT_ALLOW_PAUSE" -> SysAudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
      else -> SysAudioManager.AUDIOFOCUS_GAIN
    }

    this.usage = when (usage) {
      "Alarm", "USAGE_ALARM" -> AudioAttributes.USAGE_ALARM
      "AssistanceAccessibility", "USAGE_ASSISTANCE_ACCESSIBILITY" -> AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
      "AssistanceNavigationGuidance", "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE" -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
      "AssistanceSonification", "USAGE_ASSISTANCE_SONIFICATION" -> AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
      "Assistant", "USAGE_ASSISTANT" -> AudioAttributes.USAGE_ASSISTANT
      "Game", "USAGE_GAME" -> AudioAttributes.USAGE_GAME
      "Notification", "USAGE_NOTIFICATION" -> AudioAttributes.USAGE_NOTIFICATION
      "NotificationCommunicationDelayed", "USAGE_NOTIFICATION_COMMUNICATION_DELAYED" -> AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED
      "NotificationCommunicationInstant", "USAGE_NOTIFICATION_COMMUNICATION_INSTANT" -> AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT
      "NotificationCommunicationRequest", "USAGE_NOTIFICATION_COMMUNICATION_REQUEST" -> AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST
      "NotificationEvent", "USAGE_NOTIFICATION_EVENT" -> AudioAttributes.USAGE_NOTIFICATION_EVENT
      "NotificationRingtone", "USAGE_NOTIFICATION_RINGTONE" -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE
      "Unknown", "USAGE_UNKNOWN" -> AudioAttributes.USAGE_UNKNOWN
      "VoiceCommunication", "USAGE_VOICE_COMMUNICATION" -> AudioAttributes.USAGE_VOICE_COMMUNICATION
      "VoiceCommunicationSignalling", "USAGE_VOICE_COMMUNICATION_SIGNALLING" -> AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
      else -> AudioAttributes.USAGE_MEDIA
    }

    this.contentType = when (contentType) {
      "Speech", "CONTENT_TYPE_SPEECH" -> AudioAttributes.CONTENT_TYPE_SPEECH
      "Movie", "CONTENT_TYPE_MOVIE" -> AudioAttributes.CONTENT_TYPE_MOVIE
      "Sonification", "CONTENT_TYPE_SONIFICATION" -> AudioAttributes.CONTENT_TYPE_SONIFICATION
      "Unknown", "CONTENT_TYPE_UNKNOWN" -> AudioAttributes.CONTENT_TYPE_UNKNOWN
      else -> AudioAttributes.CONTENT_TYPE_MUSIC
    }

    this.willPauseWhenDucked = willPauseWhenDucked
    this.acceptsDelayedFocusGain = acceptsDelayedFocusGain
    // Invalidate any cached AudioFocusRequest so the next activate() applies the new config
    sessionExecutor.execute {
      currentFocusRequest = null
    }
  }
}
