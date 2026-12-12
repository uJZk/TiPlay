package com.shilapi.xcertplay

import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.compose.ui.A2uiMessageProcessor
import androidx.a2ui.model.processor.A2uiMessageProcessor as Processor
import androidx.a2ui.model.processor.A2uiActionInterceptor
import androidx.compose.runtime.State
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/** Failure-only, read-only diagnostics. Never report component payloads or device values. */
internal class IphonePickerDiagnostic {
    private val processors = CopyOnWriteArrayList<Processor>()

    fun create(catalog: A2uiCatalog, interceptor: A2uiActionInterceptor): Processor =
        A2uiMessageProcessor(catalogs = listOf(catalog), interceptors = listOf(interceptor)).also { processors.add(it) }

    fun snapshot(): String {
        val processStates = processors.map { processor ->
            val surfaces = processor.activeSurfaces.value.toList()
            val surfaceStates = surfaces.map { surface ->
                val rootState = runCatching {
                    val registry = surface.javaClass.getMethod("getComponentRegistry").invoke(surface)
                    val records = registry.javaClass.getDeclaredField("records").apply { isAccessible = true }.get(registry)
                    val states = registry.javaClass.getDeclaredField("states").apply { isAccessible = true }.get(registry)
                    val lock = registry.javaClass.getDeclaredField("registryLock").apply { isAccessible = true }.get(registry) as ReentrantLock
                    if (!lock.tryLock()) null else try {
                        val record = records.javaClass.getMethod("get", Any::class.java).invoke(records, "root")
                        val state = states.javaClass.getMethod("get", Any::class.java).invoke(states, "root") as? State<*>
                        val observed = state?.value
                        val kind = when (record?.javaClass?.name) {
                            null -> "missing"
                            "androidx.a2ui.compose.runtime.A2uiComponentRecord\$Valid" -> "valid"
                            "androidx.a2ui.compose.runtime.A2uiComponentRecord\$Error" -> "error"
                            else -> "other"
                        }
                        "record=$kind/statePresent=${state != null}/stateValid=${observed?.javaClass?.simpleName == "Valid"}/sameRecord=${state != null && observed === record}"
                    } finally { lock.unlock() }
                }.getOrNull()
                "root=$rootState"
            }
            val pending = runCatching {
                val actors = processor.javaClass.getDeclaredField("activeActors").apply { isAccessible = true }.get(processor) as Map<*, *>
                actors.values.map { actor ->
                    val field = requireNotNull(actor).javaClass.getDeclaredField("pendingMessageCount").apply { isAccessible = true }
                    (field.get(actor) as AtomicInteger).get()
                }
            }.getOrNull()
            "surfaces=${surfaces.size}/surfaceStates=$surfaceStates/pending=$pending"
        }
        return "processors=${processors.size}/states=$processStates"
    }

    fun sessionSnapshot(page: Any): String = runCatching {
        val picker = page.javaClass.getDeclaredField("iphonePicker").apply { isAccessible = true }.get(page)
        val state = picker.javaClass.getDeclaredField("session\$delegate").apply { isAccessible = true }.get(picker) as State<*>
        val session = state.value
        if (session == null) "sessionPresent=false" else {
            fun read(name: String): Any? = session.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(session)
            val items = (read("getItems") as? Collection<*>)?.size
            val pending = read("getPending") as? Boolean
            val focused = read("getFocused") as? Boolean
            "sessionPresent=true/items=$items/pending=$pending/focused=$focused"
        }
    }.getOrDefault("sessionUnavailable")
}
