package dev.isachivka.agtermremote.agterm

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/** One voice-input request per recording. Android handles the Bluetooth link only.
 * Speech is still transcribed by the paired Mac. */
internal interface VoiceInput : AutoCloseable {
    suspend fun start(output: AudioDeviceInfo, onEnd: () -> Unit)
    fun audioConnected(): Boolean
    fun headsetConnected(): Boolean
}

// The service checks BLUETOOTH_CONNECT before each request and handles revocation.
@SuppressLint("MissingPermission")
internal class BluetoothVoiceInput(private val context: Context) : VoiceInput {
    private val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private val ready = CompletableDeferred<BluetoothHeadset>()
    private var headset: BluetoothHeadset? = null
    private var device: BluetoothDevice? = null
    private var end: (() -> Unit)? = null
    private var closed = false
    private var registered = false
    private var requested = false
    private var lost = false

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(type: Int, proxy: BluetoothProfile) {
            if (closed) {
                adapter.closeProfileProxy(type, proxy)
                return
            }
            headset = proxy as BluetoothHeadset
            ready.complete(proxy)
        }

        override fun onServiceDisconnected(type: Int) {
            lost = true
            end?.invoke()
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val source = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            if (closed || source == null || source != device) return
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            when (intent.action) {
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> if (state != BluetoothProfile.STATE_CONNECTED) {
                    lost = true
                    end?.invoke()
                }
                BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED ->
                    if (state == BluetoothHeadset.STATE_AUDIO_DISCONNECTED) end?.invoke()
            }
        }
    }

    override suspend fun start(output: AudioDeviceInfo, onEnd: () -> Unit) {
        check(output.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        check(adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET))
        val h = withTimeout(3000) { ready.await() }
        val connected = h.connectedDevices
        val target = checkNotNull(connected.singleOrNull { it.address == output.address }
            ?: connected.singleOrNull()?.takeIf { output.address.isBlank() || output.productName.toString() == it.name })
        device = target
        check(!lost && h.isVoiceRecognitionSupported(target) && !h.isAudioConnected(target))
        end = onEnd
        val filter = IntentFilter(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED).apply {
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        // Both are protected system broadcasts delivered by the Bluetooth process.
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        registered = true
        requested = h.startVoiceRecognition(target)
        check(requested)
    }

    override fun audioConnected() = !lost && headset?.isAudioConnected(checkNotNull(device)) == true

    override fun headsetConnected() = !lost &&
        headset?.getConnectionState(checkNotNull(device)) == BluetoothProfile.STATE_CONNECTED

    override fun close() {
        if (closed) return
        closed = true
        end = null
        if (registered) context.unregisterReceiver(receiver)
        headset?.let { h ->
            if (requested) runCatching { h.stopVoiceRecognition(checkNotNull(device)) }
            adapter.closeProfileProxy(BluetoothProfile.HEADSET, h)
        }
    }
}
