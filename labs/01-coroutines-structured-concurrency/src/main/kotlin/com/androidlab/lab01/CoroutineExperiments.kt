package com.androidlab.lab01

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

const val TICK_INTERVAL_MS = 100L
private const val CANCEL_AFTER_MS = 150L
private const val CLEANUP_DELAY_MS = 20L

// GlobalScope has no parent Job, so cancelling the screen cannot reach this ticker; callers must cancel the returned Job.
@OptIn(DelicateCoroutinesApi::class)
fun launchLeakyTicker(
    dispatcher: CoroutineDispatcher,
    onTick: (Int) -> Unit,
): Job = GlobalScope.launch(dispatcher) {
    var tick = 0
    while (true) {
        delay(TICK_INTERVAL_MS)
        tick += 1
        onTick(tick)
    }
}

// coroutineScope binds this child to the caller's Job, so parent cancellation propagates automatically.
suspend fun runStructuredTicker(onTick: (Int) -> Unit) {
    coroutineScope {
        launch {
            var tick = 0
            while (true) {
                delay(TICK_INTERVAL_MS)
                tick += 1
                onTick(tick)
            }
        }
    }
}

data class DashboardSnapshot(
    val cards: Map<String, String>,
    val errors: Map<String, String>,
)

private suspend fun recordCard(
    name: String,
    deferred: Deferred<String>,
    cards: MutableMap<String, String>,
    errors: MutableMap<String, String>,
) {
    try {
        cards[name] = deferred.await()
    } catch (e: CancellationException) {
        // await() throws CancellationException for both caller cancellation and a card-local timeout; propagate only the former.
        currentCoroutineContext().ensureActive()
        errors[name] = e.message ?: e::class.simpleName.orEmpty()
    } catch (e: Exception) {
        errors[name] = e.message ?: e::class.simpleName.orEmpty()
    }
}

// coroutineScope fails fast: one failing child cancels every sibling and rethrows the original failure.
suspend fun loadDashboardFailFast(
    loadFeed: suspend () -> String,
    loadWeather: suspend () -> String,
    loadRecommendations: suspend () -> String,
): Map<String, String> = coroutineScope {
    val feed = async { loadFeed() }
    val weather = async { loadWeather() }
    val recommendations = async { loadRecommendations() }

    mapOf(
        "feed" to feed.await(),
        "weather" to weather.await(),
        "recommendations" to recommendations.await(),
    )
}

// supervisorScope installs a SupervisorJob so one failing card cannot cancel its healthy siblings.
suspend fun loadDashboardIsolated(
    loadFeed: suspend () -> String,
    loadWeather: suspend () -> String,
    loadRecommendations: suspend () -> String,
): DashboardSnapshot = supervisorScope {
    val feed = async { loadFeed() }
    val weather = async { loadWeather() }
    val recommendations = async { loadRecommendations() }

    val cards = mutableMapOf<String, String>()
    val errors = mutableMapOf<String, String>()

    recordCard("feed", feed, cards, errors)
    recordCard("weather", weather, cards, errors)
    recordCard("recommendations", recommendations, cards, errors)

    DashboardSnapshot(cards.toMap(), errors.toMap())
}

suspend fun runCancellationSwallowingWorker(events: MutableList<String>) {
    coroutineScope {
        val worker = launch {
            repeat(3) { index ->
                try {
                    delay(TICK_INTERVAL_MS)
                    events += "work-${index + 1}"
                } catch (e: Exception) {
                    // Catching Exception also catches CancellationException, so the loop ignores cancellation and keeps running.
                    events += if (e is CancellationException) {
                        "swallowed:CancellationException"
                    } else {
                        "swallowed:${e::class.simpleName}"
                    }
                }
            }
            events += "zombie-finished"
        }
        delay(CANCEL_AFTER_MS)
        worker.cancelAndJoin()
    }
}

suspend fun runCancellationAwareWorker(events: MutableList<String>) {
    coroutineScope {
        val worker = launch {
            try {
                repeat(3) { index ->
                    delay(TICK_INTERVAL_MS)
                    events += "work-${index + 1}"
                }
            } catch (e: CancellationException) {
                events += "cancellation-rethrown"
                throw e
            } finally {
                withContext(NonCancellable) {
                    // Suspending cleanup must opt out of cancellation or it is skipped as soon as the job is cancelled.
                    delay(CLEANUP_DELAY_MS)
                    events += "cleanup-finished"
                }
            }
        }
        delay(CANCEL_AFTER_MS)
        worker.cancelAndJoin()
    }
}
