package loop.runner.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import loop.runner.process.ProcessEnding
import loop.runner.process.ProcessEvent

/**
 * Collects [launch] in this scope into [events], an unlimited queue closed at its end, with the failure when the launch
 * failed, after [ending] heard each event. The process so outlives the turn that started it, until [ending] ends it.
 */
internal fun CoroutineScope.collectInto(
    launch: Flow<ProcessEvent>,
    ending: ProcessEnding,
    events: SendChannel<ProcessEvent>,
) {
    ending.job =
        launch {
            try {
                launch.collect {
                    ending.observe(it)
                    events.send(it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                events.close(e)
            } finally {
                events.close()
            }
        }
}
