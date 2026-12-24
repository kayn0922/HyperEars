package dev.hyperears.hook

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothSocket
import android.content.Context
import dev.hyperears.settings.ModuleSettingsRuntime
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.IdentityHashMap

/** Passively records only the OnClip ONE SPP byte stream inside the official SIMGOT app. */
internal class SimgotControlAppSocketHook : HookContext() {
    @SuppressLint("DiscouragedPrivateApi") // Match the existing process-lifecycle boundary used by controller hooks.
    override fun install() {
        val attach = Application::class.java.getDeclaredMethod(
            "attach",
            Context::class.java,
        ).apply { isAccessible = true }
        hookAfter(attach) {
            val context = args.singleOrNull() as? Context ?: return@hookAfter
            SimgotSocketIoTrace.install(this@SimgotControlAppSocketHook, context)
        }
    }
}

private object SimgotSocketIoTrace {
    private const val COMPONENT = "SimgotSpp"
    private const val MAX_LOGGED_BYTES = 512
    private val inputStreams = Collections.synchronizedMap(IdentityHashMap<InputStream, String>())
    private val outputStreams = Collections.synchronizedMap(IdentityHashMap<OutputStream, String>())
    private val inputClasses = mutableSetOf<Class<*>>()
    private val outputClasses = mutableSetOf<Class<*>>()
    private val hookLock = Any()

    fun install(hook: HookContext, context: Context) {
        if (context.packageName != SIMGOT_PACKAGE) return
        runCatching {
            hook.hookAfter(BluetoothSocket::class.java.getMethod("getInputStream")) {
                val socket = instance as? BluetoothSocket ?: return@hookAfter
                val label = socket.targetLabel() ?: return@hookAfter
                val stream = result as? InputStream ?: return@hookAfter
                inputStreams[stream] = label
                installInputHooks(hook, stream.javaClass)
            }
        }.onFailure { ModuleLog.warn(COMPONENT, "BluetoothSocket input hook unavailable", it) }

        runCatching {
            hook.hookAfter(BluetoothSocket::class.java.getMethod("getOutputStream")) {
                val socket = instance as? BluetoothSocket ?: return@hookAfter
                val label = socket.targetLabel() ?: return@hookAfter
                val stream = result as? OutputStream ?: return@hookAfter
                outputStreams[stream] = label
                installOutputHooks(hook, stream.javaClass)
            }
        }.onFailure { ModuleLog.warn(COMPONENT, "BluetoothSocket output hook unavailable", it) }
    }

    @SuppressLint("MissingPermission") // The SIMGOT app already holds Bluetooth permissions for this connected socket.
    private fun BluetoothSocket.targetLabel(): String? {
        val device = runCatching { remoteDevice }.getOrNull() ?: return null
        val normalizedName = runCatching { device.name }
            .getOrNull()
            ?.filter(Char::isLetterOrDigit)
            ?.lowercase()
            ?: return null
        if (normalizedName !in TARGET_NAMES) return null
        return "name=$normalizedName address=${maskBluetoothAddress(runCatching { device.address }.getOrNull())}"
    }

    private fun installInputHooks(hook: HookContext, streamClass: Class<*>) {
        synchronized(hookLock) {
            if (streamClass in inputClasses) return
            runCatching {
                hook.hookAfter(
                    streamClass.getMethod(
                        "read",
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ),
                ) {
                    if (!ModuleSettingsRuntime.current.diagnosticLogging) return@hookAfter
                    val label = inputStreams[instance as? InputStream] ?: return@hookAfter
                    val bytes = args.getOrNull(0) as? ByteArray ?: return@hookAfter
                    val offset = args.getOrNull(1) as? Int ?: return@hookAfter
                    val count = result as? Int ?: return@hookAfter
                    if (count <= 0 || offset < 0 || offset + count > bytes.size) return@hookAfter
                    logBytes("rx", label, bytes.copyOfRange(offset, offset + count))
                }
            }.onFailure { ModuleLog.warn(COMPONENT, "InputStream read hook unavailable", it) }
            runCatching {
                hook.hookAfter(streamClass.getMethod("read")) {
                    if (!ModuleSettingsRuntime.current.diagnosticLogging) return@hookAfter
                    val label = inputStreams[instance as? InputStream] ?: return@hookAfter
                    val value = result as? Int ?: return@hookAfter
                    if (value !in 0..0xFF) return@hookAfter
                    logBytes("rx", label, byteArrayOf(value.toByte()))
                }
            }.onFailure { ModuleLog.warn(COMPONENT, "single-byte input hook unavailable", it) }
            inputClasses.add(streamClass)
        }
    }

    private fun installOutputHooks(hook: HookContext, streamClass: Class<*>) {
        synchronized(hookLock) {
            if (streamClass in outputClasses) return
            runCatching {
                hook.hookBefore(
                    streamClass.getMethod(
                        "write",
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ),
                ) {
                    if (!ModuleSettingsRuntime.current.diagnosticLogging) return@hookBefore
                    val label = outputStreams[instance as? OutputStream] ?: return@hookBefore
                    val bytes = args.getOrNull(0) as? ByteArray ?: return@hookBefore
                    val offset = args.getOrNull(1) as? Int ?: return@hookBefore
                    val count = args.getOrNull(2) as? Int ?: return@hookBefore
                    if (count <= 0 || offset < 0 || offset + count > bytes.size) return@hookBefore
                    logBytes("tx", label, bytes.copyOfRange(offset, offset + count))
                }
            }.onFailure { ModuleLog.warn(COMPONENT, "OutputStream write hook unavailable", it) }
            outputClasses.add(streamClass)
        }
    }

    private fun logBytes(direction: String, label: String, bytes: ByteArray) {
        ModuleLog.debug(COMPONENT) {
            val logged = bytes.take(MAX_LOGGED_BYTES).toByteArray()
            val suffix = if (bytes.size > logged.size) "..." else ""
            "$direction $label bytes=${bytes.size} data=${logged.toHex()}$suffix"
        }
    }

    private fun ByteArray.toHex(): String =
        joinToString(separator = "") { byte -> "%02X".format(byte) }

    private const val SIMGOT_PACKAGE = "com.simgotcontrol.audio"
    private val TARGET_NAMES = setOf("simgotonclipone", "simgotoneclipone")
}
