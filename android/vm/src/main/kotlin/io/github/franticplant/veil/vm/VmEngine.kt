package io.github.franticplant.veil.vm

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * Starts the fixed Microdroid engine payload and returns the connected vsock stream. The AVF
 * classes are system APIs, so this stays reflection-based until we decide how the final package
 * handles that boundary.
 */
object VmEngine {
    private const val NAME = "veil-engine"
    // Microdroid's GuestAgent uses port 5000 on current Android builds.
    private const val PORT = 40500L
    private val lock = Any()

    @Volatile private var lastLog = ""
    @Volatile private var notes = ""
    @Volatile private var phase = "idle"
    @Volatile private var lastEvent = ""
    @Volatile private var lastFailure = ""
    @Volatile private var outputCaptured = false
    private val generation = AtomicLong()

    fun diagnostics(): JSONObject =
        JSONObject()
            .put("phase", phase)
            .put("lastEvent", lastEvent)
            .put("lastFailure", lastFailure)
            .put("outputCaptureRequested", outputCaptured)

    private fun event(text: String, newPhase: String? = null, failure: Boolean = false) {
        lastEvent = text
        if (newPhase != null) phase = newPhase
        if (failure) lastFailure = text
        record(text)
    }

    fun logText(): String = notes + "\n" + lastLog

    @Synchronized
    fun note(text: String) {
        notes = (notes + text + "\n").takeLast(4_000)
        Log.i("VeilVmProbe", text)
    }

    @Synchronized
    private fun record(text: String) {
        lastLog = (lastLog + text + "\n").takeLast(64_000)
        Log.i("VeilVmProbe", text)
    }

    fun startFailed(e: Exception) {
        event("engine start failed: ${e.javaClass.simpleName}: ${e.message}", "failed", true)
    }

    data class Handle(
        val vm: Any,
        val pfd: ParcelFileDescriptor,
        val manager: Any,
        val managerClass: Class<*>,
    )

    fun start(
        context: Context,
        protected: Boolean,
        memoryMiB: Int,
        diagnostics: Boolean,
        layout: String = "monolith",
    ): Handle =
        synchronized(lock) {
            val run = generation.incrementAndGet()
            lastFailure = ""
            outputCaptured = diagnostics
            event(
                "starting VM: layout=$layout protected=$protected memoryMiB=$memoryMiB diagnostics=$diagnostics",
                "starting",
            )
            val managerClass = Class.forName("android.system.virtualmachine.VirtualMachineManager")
            val manager =
                context.getSystemService(managerClass) ?: error("VirtualMachineManager unavailable")
            delete(managerClass, manager)

            val builderClass =
                Class.forName("android.system.virtualmachine.VirtualMachineConfig\$Builder")
            val builder = builderClass.getConstructor(Context::class.java).newInstance(context)
            builderClass
                .getMethod("setProtectedVm", Boolean::class.javaPrimitiveType)
                .invoke(builder, protected)
            builderClass
                .getMethod("setPayloadBinaryName", String::class.java)
                .invoke(builder, payloadFor(layout))
            optionalLong(
                builderClass,
                builder,
                "setMemoryBytes",
                memoryMiB.toLong() * 1024 * 1024,
            )
            optionalInt(builderClass, builder, "setCpuTopology", 0)
            optional(builderClass, builder, "setShouldUseHugepages", true)
            optionalInt(builderClass, builder, "setDebugLevel", if (diagnostics) 1 else 0)
            optional(builderClass, builder, "setVmOutputCaptured", diagnostics)
            val configClass = Class.forName("android.system.virtualmachine.VirtualMachineConfig")
            val config =
                builderClass.getMethod("build").invoke(builder)
                    ?: error("VirtualMachineConfig.build returned null")
            val vm =
                managerClass
                    .getMethod("getOrCreate", String::class.java, configClass)
                    .invoke(manager, NAME, config) ?: error("getOrCreate returned null")
            val vmClass = Class.forName("android.system.virtualmachine.VirtualMachine")
            setCallback(vmClass, vm, run)
            vmClass.getMethod("run").invoke(vm)
            drain(vmClass, vm, "getLogOutput", "log")
            drain(vmClass, vm, "getConsoleOutput", "console")

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var last: Throwable? = null
            while (System.nanoTime() < deadline) {
                try {
                    val pfd =
                        vmClass
                            .getMethod("connectVsock", Long::class.javaPrimitiveType)
                            .invoke(vm, PORT) as ParcelFileDescriptor
                    event("engine vsock connected on port $PORT", "connected")
                    return@synchronized Handle(vm, pfd, manager, managerClass)
                } catch (e: Throwable) {
                    last = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                    Thread.sleep(200)
                }
            }
            val failure =
                last?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "no attempt completed"
            event("engine vsock did not appear: $failure", "failed", true)
            stop(vmClass, vm)
            delete(managerClass, manager)
            throw IllegalStateException("engine vsock did not appear: $failure", last)
        }

    private fun payloadFor(layout: String): String =
        when (layout) {
            "monolith" -> "libveil_vm_engine.so"
            "workers" -> "libveil_vm_engine_workers.so"
            "tenants" -> "libveil_vm_engine_tenants.so"
            else -> throw IllegalArgumentException("unknown VM layout: $layout")
        }

    private fun drain(vmClass: Class<*>, vm: Any, method: String, label: String) {
        Thread {
            runCatching {
                val stream =
                    vmClass.getMethod(method).invoke(vm) as? InputStream ?: return@runCatching
                stream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) record("[VM $label] $line")
                }
            }
                .onFailure { record("[VM $label] ${it.javaClass.simpleName}: ${it.message}") }
        }
            .apply { isDaemon = true }
            .start()
    }

    private fun setCallback(vmClass: Class<*>, vm: Any, run: Long) {
        runCatching {
            val callbackClass =
                Class.forName("android.system.virtualmachine.VirtualMachineCallback")
            val executor = Executor { it.run() }
            val callback =
                Proxy.newProxyInstance(
                    callbackClass.classLoader,
                    arrayOf(callbackClass),
                ) { _, method, args ->
                    if (generation.get() != run) return@newProxyInstance null
                    when (method.name) {
                        "onPayloadStarted" -> event("payload started", "payload_started")
                        "onPayloadReady" -> event("payload ready", "payload_ready")
                        "onError" ->
                            event(
                                "payload error: ${args?.drop(1)?.joinToString(" ")}",
                                "failed",
                                true,
                            )
                        "onPayloadFinished" -> {
                            val code = args?.getOrNull(1)
                            event("payload finished: $code", "finished", code != 0)
                        }
                        "onStopped" -> {
                            event("VM stopped: ${args?.drop(1)?.joinToString(" ")}", "stopped")
                        }
                    }
                    null
                }
            vmClass
                .getMethod("setCallback", Executor::class.java, callbackClass)
                .invoke(vm, executor, callback)
        }
            .onFailure { record("setCallback failed: ${it.javaClass.simpleName}: ${it.message}") }
    }

    fun stop(handle: Handle) {
        synchronized(lock) {
            generation.incrementAndGet()
            event("VM stopped by host", "stopped")
            runCatching { handle.pfd.close() }
            stop(Class.forName("android.system.virtualmachine.VirtualMachine"), handle.vm)
            delete(handle.managerClass, handle.manager)
        }
    }

    private fun stop(vmClass: Class<*>, vm: Any) {
        runCatching { vmClass.getMethod("stop").invoke(vm) }
        runCatching { vmClass.getMethod("close").invoke(vm) }
    }

    private fun delete(managerClass: Class<*>, manager: Any) {
        runCatching { managerClass.getMethod("delete", String::class.java).invoke(manager, NAME) }
    }

    private fun optionalLong(
        builderClass: Class<*>,
        builder: Any,
        name: String,
        value: Long,
    ) {
        runCatching {
            builderClass.getMethod(name, Long::class.javaPrimitiveType).invoke(builder, value)
        }
    }

    private fun optionalInt(builderClass: Class<*>, builder: Any, name: String, value: Int) {
        runCatching {
            builderClass.getMethod(name, Int::class.javaPrimitiveType).invoke(builder, value)
        }
    }

    private fun optional(builderClass: Class<*>, builder: Any, name: String, value: Boolean) {
        runCatching {
            builderClass.getMethod(name, Boolean::class.javaPrimitiveType).invoke(builder, value)
        }
    }
}
