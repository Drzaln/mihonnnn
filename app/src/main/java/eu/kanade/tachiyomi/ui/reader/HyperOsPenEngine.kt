package eu.kanade.tachiyomi.ui.reader

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent

/**
 * Receives slide gestures from the Xiaomi Focus Pen Pro through HyperOS's pen engine.
 *
 * HyperOS only routes the pen's touch gestures to packages that register with the engine, and sends them as key
 * events. The engine is a hidden system service, so this follows its Binder interface rather than a public API and
 * may need adjusting on a future HyperOS release.
 */
class HyperOsPenEngine(private val context: Context) : ServiceConnection {

    private var bound = false
    private var service: IBinder? = null
    private var registered = false

    fun start() {
        if (bound || !isSupported()) return
        val intent = Intent().setClassName(SERVICE_PACKAGE, "$SERVICE_PACKAGE.pencilengine.PencilEngineManagerService")
        bound = runCatching {
            context.bindService(intent, this, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) {
            // A failed bindService can still leave a pending connection behind.
            try {
                context.unbindService(this)
            } catch (_: IllegalArgumentException) {
                // There was no connection to release.
            }
        }
    }

    fun stop() {
        if (!bound) return
        service?.let {
            try {
                check(
                    call(it, ENABLE_GESTURES) {
                        writeInt(TOUCH_FILM)
                        writeInt(0)
                    } == 0,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to disable pen gestures", e)
            }
            try {
                check(call(it, UNREGISTER) {} == 0)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister from the pen engine", e)
            }
        }
        try {
            context.unbindService(this)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Pen engine was already unbound", e)
        }
        bound = false
        service = null
        registered = false
    }

    /** The slide this key event represents, if it came from the pen rather than another input device. */
    fun slideOf(event: KeyEvent): Slide? {
        if (!registered) return null
        val device = InputDevice.getDevice(event.deviceId)
        Log.d(TAG, "Key ${event.keyCode} from ${device?.name}, source ${event.source}")
        if (!isFromPen(device)) return null
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_9 -> Slide.UP
            KeyEvent.KEYCODE_BUTTON_10 -> Slide.DOWN
            else -> null
        }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!bound) return
        service = binder
        val version = Settings.System.getString(context.contentResolver, VERSION_SETTING)
        Log.i(TAG, "Connected to the pen engine, version $version")
        registered = runCatching {
            if (version == ENGINE_VERSION_WITH_PACKAGE) {
                check(
                    call(binder, REGISTER_PACKAGE) {
                        writeStrongBinder(callback)
                        writeString(context.packageName)
                    } == 0,
                )
            } else {
                check(call(binder, REGISTER) { writeStrongBinder(callback) } == 0)
            }
            call(binder, ENABLE_GESTURES) {
                writeInt(TOUCH_FILM)
                writeInt(1)
            } == 0
        }.onFailure {
            Log.w(TAG, "Pen engine registration failed", it)
        }.getOrDefault(false)
        Log.i(TAG, "Pen gestures enabled: $registered")
    }

    override fun onServiceDisconnected(name: ComponentName) {
        service = null
        registered = false
    }

    /**
     * The pen's own input devices also report gamepad capabilities, so name them rather than trust that flag, and
     * let through events injected without a device.
     */
    private fun isFromPen(device: InputDevice?): Boolean {
        if (device == null) return true
        val name = device.name.lowercase()
        return "pen" in name || "stylus" in name || !device.supportsSource(InputDevice.SOURCE_GAMEPAD)
    }

    private fun call(binder: IBinder, code: Int, args: Parcel.() -> Unit): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("$SERVICE_PACKAGE.pencilengine.IPencilEngine")
            data.args()
            check(binder.transact(code, data, reply, 0)) { "Pen engine rejected call $code" }
            reply.readException()
            if (code == ENABLE_GESTURES) reply.readInt() else 0
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun isSupported(): Boolean {
        return Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) &&
            Settings.System.getString(context.contentResolver, VERSION_SETTING) != null
    }

    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            reply?.writeNoException()
            return true
        }
    }.apply { attachInterface(null, "$SERVICE_PACKAGE.pencilengine.IPencilEngineCallback") }

    enum class Slide { UP, DOWN }

    private companion object {
        const val TAG = "HyperOsPenEngine"
        const val SERVICE_PACKAGE = "com.xiaomi.touchservice"
        const val VERSION_SETTING = "stylus_pencil_engine_version"
        const val ENGINE_VERSION_WITH_PACKAGE = "0.3.2"
        const val REGISTER = 1
        const val UNREGISTER = 2
        const val ENABLE_GESTURES = 3
        const val REGISTER_PACKAGE = 4
        const val TOUCH_FILM = 2
    }
}
