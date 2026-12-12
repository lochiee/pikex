package pikex.desktop

import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.EventQueue
import java.awt.Window
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

internal class WindowsMediaSession private constructor(
    private val runtime: MediaWinRt, private val uninitialize: Boolean,
    private val controls: Pointer, private val delegate: MediaButtonDelegate, private val token: Long,
) : AutoCloseable {
    fun update(playing: Boolean, previous: Boolean, next: Boolean) {
        controls.call(7, if (playing) 3 else 4) // PlaybackStatus
        controls.call(25, if (previous) 1 else 0)
        controls.call(27, if (next) 1 else 0)
    }

    override fun close() {
        controls.call(11, 0)
        controls.call(33, token) // remove_ButtonPressed
        controls.call(2)
        delegate.release()
        if (uninitialize) runtime.RoUninitialize()
    }

    companion object {
        fun open(window: Window, command: (Int) -> Unit): WindowsMediaSession? {
            if (!System.getProperty("os.name").startsWith("Windows") || !window.isDisplayable) return null
            return runCatching { connect(window, command) }.onFailure {
                Logger.getLogger(WindowsMediaSession::class.java.name).warning("Windows media session unavailable: ${it.message}")
            }.getOrNull()
        }

        private fun connect(window: Window, command: (Int) -> Unit): WindowsMediaSession {
            val runtime = Native.load("combase", MediaWinRt::class.java)
            val apartment = runtime.RoInitialize(0)
            if (apartment != 0x80010106.toInt()) checkHr(apartment)
            val uninitialize = apartment >= 0
            var controls: Pointer? = null
            var delegate: MediaButtonDelegate? = null
            var registeredToken: Long? = null
            try {
                val className = "Windows.Media.SystemMediaTransportControls"
                val name = PointerByReference()
                checkHr(runtime.WindowsCreateString(WString(className), className.length, name))
                val factory = try {
                    val result = PointerByReference()
                    guid("ddb0472d-c911-4a1f-86d9-dc3d71a95f5a").use {
                        checkHr(runtime.RoGetActivationFactory(name.value, it, result))
                    }
                    requireNotNull(result.value)
                } finally { runtime.WindowsDeleteString(name.value) }
                val session = try {
                    val result = PointerByReference()
                    guid("99fa3ff4-1742-42a6-902e-087d41f965ec").use {
                        checkHr(factory.call(6, Native.getWindowPointer(window), it, result))
                    }
                    requireNotNull(result.value)
                } finally { factory.call(2) }
                controls = session
                val callback = MediaButtonDelegate(command)
                delegate = callback
                val token = LongByReference()
                checkHr(session.call(32, callback.pointer, token))
                registeredToken = token.value
                // Enable play, stop and pause before registering the session with the shell.
                for (slot in listOf(13, 15, 17, 11)) checkHr(session.call(slot, 1))
                return WindowsMediaSession(runtime, uninitialize, session, callback, token.value)
            } catch (error: Throwable) {
                registeredToken?.let { controls?.call(33, it) }
                controls?.call(2)
                delegate?.release()
                if (uninitialize) runtime.RoUninitialize()
                throw error
            }
        }
    }
}

private interface MediaWinRt : StdCallLibrary {
    fun RoInitialize(type: Int): Int
    fun RoUninitialize()
    fun WindowsCreateString(value: WString, length: Int, result: PointerByReference): Int
    fun WindowsDeleteString(value: Pointer): Int
    fun RoGetActivationFactory(name: Pointer, iid: Pointer, factory: PointerByReference): Int
}

private fun Pointer.call(slot: Int, vararg args: Any): Int =
    Function.getFunction(getPointer(0).getPointer(slot.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
        .invokeInt(arrayOf(this, *args))

private fun checkHr(result: Int) {
    check(result >= 0) { "HRESULT 0x${result.toUInt().toString(16)}" }
}

private fun guid(value: String): Memory {
    val uuid = UUID.fromString(value)
    val high = uuid.mostSignificantBits
    return Memory(16).apply {
        setInt(0, (high ushr 32).toInt())
        setShort(4, (high ushr 16).toShort())
        setShort(6, high.toShort())
        for (index in 0..7) setByte(8L + index, (uuid.leastSignificantBits ushr (56 - 8 * index)).toByte())
    }
}

private class MediaButtonDelegate(command: (Int) -> Unit) {
    private fun interface Query : StdCallLibrary.StdCallCallback {
        fun invoke(self: Pointer, iid: Pointer, result: PointerByReference): Int
    }
    private fun interface Ref : StdCallLibrary.StdCallCallback { fun invoke(self: Pointer): Int }
    private fun interface Event : StdCallLibrary.StdCallCallback {
        fun invoke(self: Pointer, sender: Pointer, args: Pointer): Int
    }

    private val refs = AtomicInteger(1)
    private val query = Query { self, iid, result ->
        if (interfaces.any { it.contentEquals(iid.getByteArray(0, 16)) }) {
            result.value = self
            refs.incrementAndGet()
            0
        } else {
            result.value = null
            0x80004002.toInt() // E_NOINTERFACE
        }
    }
    private val add = Ref { refs.incrementAndGet() }
    private val remove = Ref { release() }
    private val event = Event { _, _, args ->
        val button = IntByReference()
        val result = args.call(6, button)
        if (result >= 0) {
            val action = when (button.value) {
                0 -> 46 // Play
                1 -> 47 // Pause
                2 -> 13 // Stop
                6 -> 11 // Next
                7 -> 12 // Previous
                else -> null
            }
            if (action != null) EventQueue.invokeLater { command(action) }
        }
        result
    }
    private val vtable = Memory(4L * Native.POINTER_SIZE).apply {
        listOf(query, add, remove, event).forEachIndexed { index, callback ->
            setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(callback))
        }
    }
    val pointer = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, vtable) }

    init { live[Pointer.nativeValue(pointer)] = this }

    fun release(): Int = refs.decrementAndGet().also {
        if (it == 0) live.remove(Pointer.nativeValue(pointer))
    }

    companion object {
        private val live = ConcurrentHashMap<Long, MediaButtonDelegate>()
        private val interfaces = listOf(
            "00000000-0000-0000-c000-000000000046", // IUnknown
            "94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90", // IAgileObject
            "0557e996-7b23-5bae-aa81-ea0d671143a4", // TypedEventHandler
        ).map { guid(it).use { memory -> memory.getByteArray(0, 16) } }
    }
}
