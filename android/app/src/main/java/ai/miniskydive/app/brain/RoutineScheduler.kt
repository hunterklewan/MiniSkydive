package ai.miniskydive.app.brain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs a RoutineSpec on a local coroutine timer. Each tick only dispatches an Accessibility/Shizuku
 * gesture, so a "scroll every second" routine costs zero LLM tokens.
 */
class RoutineScheduler(
    private val scope: CoroutineScope,
    private val executeAction: suspend (ActionCommand) -> Boolean,
    private val isScreenOn: () -> Boolean = { true },
    private val onEvent: (String) -> Unit = {},
    private val onError: (String) -> Unit = {},
) {
    private var job: Job? = null
    @Volatile
    private var current: RoutineSpec? = null

    val spec: RoutineSpec?
        get() = current

    fun start(spec: RoutineSpec) {
        job?.cancel()
        job = null
        current = spec
        onEvent("start ${spec.displayLabel} interval=${spec.intervalMs}ms app=${spec.appName ?: "-"}")
        job = scope.launch {
            try {
                spec.appName?.let { app ->
                    val opened = runCatching {
                        executeAction(ActionCommand(verb = "open_app", raw = "routine_open_app", text = app))
                    }.getOrDefault(false)
                    if (!opened) onError("เปิดแอป $app ไม่สำเร็จ")
                    delay(400L)
                }
                var consecutiveFailures = 0
                while (isActive) {
                    delay(spec.intervalMs)
                    if (!isScreenOn()) {
                        consecutiveFailures = 0
                        continue
                    }
                    val ok = runCatching { executeAction(spec.scrollCommand()) }.getOrDefault(false)
                    if (ok) {
                        consecutiveFailures = 0
                    } else {
                        consecutiveFailures++
                        if (consecutiveFailures == 1 || consecutiveFailures % 60 == 0) {
                            onError("เลื่อนจอไม่สำเร็จ ($consecutiveFailures ครั้งติด)")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError("Routine หยุดเพราะข้อผิดพลาด: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (current === spec) {
                    current = null
                    onEvent("finished")
                }
            }
        }
    }

    fun stop() {
        val had = current != null
        job?.cancel()
        job = null
        current = null
        if (had) onEvent("stopped")
    }

    /** Cancel without emitting a "stopped" event (service shutdown). */
    fun cancelSilently() {
        job?.cancel()
        job = null
        current = null
    }
}
