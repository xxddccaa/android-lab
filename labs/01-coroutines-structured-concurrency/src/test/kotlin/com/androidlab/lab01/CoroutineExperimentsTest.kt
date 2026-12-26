package com.androidlab.lab01

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoroutineExperimentsTest {

    @Test
    fun `leak - GlobalScope ticker keeps running after parent scope is cancelled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val parentScope = CoroutineScope(SupervisorJob() + dispatcher)
        val ticks = mutableListOf<Int>()
        var leakedJob: Job? = null

        val pageJob = parentScope.launch {
            leakedJob = launchLeakyTicker(dispatcher, ticks::add)
            awaitCancellation()
        }

        try {
            runCurrent()
            advanceTimeBy(TICK_INTERVAL_MS + 50)
            runCurrent()
            assertEquals(listOf(1), ticks)

            parentScope.cancel()
            runCurrent()
            assertTrue(pageJob.isCancelled)

            advanceTimeBy(TICK_INTERVAL_MS * 2)
            runCurrent()
            assertEquals(listOf(1, 2, 3), ticks)
            val activeLeak = requireNotNull(leakedJob)
            assertTrue(activeLeak.isActive)

            activeLeak.cancelAndJoin()
            assertTrue(activeLeak.isCancelled)

            advanceTimeBy(TICK_INTERVAL_MS * 2)
            runCurrent()
            assertEquals(listOf(1, 2, 3), ticks)
        } finally {
            leakedJob?.cancelAndJoin()
            parentScope.cancel()
        }
    }

    @Test
    fun `leak - coroutineScope ticker stops when parent scope is cancelled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val parentScope = CoroutineScope(SupervisorJob() + dispatcher)
        val ticks = mutableListOf<Int>()

        try {
            val pageJob = parentScope.launch {
                runStructuredTicker(ticks::add)
            }

            runCurrent()
            advanceTimeBy(TICK_INTERVAL_MS + 50)
            runCurrent()
            assertEquals(listOf(1), ticks)

            parentScope.cancel()
            advanceUntilIdle()
            assertTrue(pageJob.isCancelled)

            advanceTimeBy(TICK_INTERVAL_MS * 2)
            runCurrent()
            assertEquals(listOf(1), ticks)
        } finally {
            parentScope.cancel()
        }
    }

    @Test
    fun `fault isolation - coroutineScope cancels sibling cards when one card fails`() = runTest {
        val events = mutableListOf<String>()
        val failure = expectFailure {
            loadDashboardFailFast(
                loadFeed = trackingLoader("feed", 100, "feed", events),
                loadWeather = {
                    delay(50)
                    throw IllegalStateException("weather unavailable")
                },
                loadRecommendations = trackingLoader("recommendations", 100, "recommendations", events),
            )
        }

        assertTrue(failure is IllegalStateException)
        assertEquals("weather unavailable", failure.message)
        assertTrue("feed:cancelled" in events)
        assertTrue("recommendations:cancelled" in events)
        assertFalse(events.any { it.endsWith(":success") })
    }

    @Test
    fun `fault isolation - supervisorScope keeps healthy cards when one card fails`() = runTest {
        val snapshot = loadDashboardIsolated(
            loadFeed = {
                delay(100)
                "feed"
            },
            loadWeather = {
                delay(50)
                throw IllegalStateException("weather unavailable")
            },
            loadRecommendations = {
                delay(100)
                "recommendations"
            },
        )

        assertEquals(mapOf("feed" to "feed", "recommendations" to "recommendations"), snapshot.cards)
        assertEquals(mapOf("weather" to "weather unavailable"), snapshot.errors)
    }

    @Test
    fun `fault isolation - single card timeout is recorded while caller stays active`() = runTest {
        val snapshot = loadDashboardIsolated(
            loadFeed = {
                withTimeout(25) {
                    delay(100)
                    "feed"
                }
            },
            loadWeather = {
                delay(50)
                "weather"
            },
            loadRecommendations = {
                delay(100)
                "recommendations"
            },
        )

        assertEquals(mapOf("weather" to "weather", "recommendations" to "recommendations"), snapshot.cards)
        assertEquals(setOf("feed"), snapshot.errors.keys)
        assertTrue(snapshot.errors.getValue("feed").contains("Timed out", ignoreCase = true))
    }

    @Test
    fun `fault isolation - caller cancellation propagates through loadDashboardIsolated`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val callerScope = CoroutineScope(SupervisorJob() + dispatcher)
        val events = mutableListOf<String>()
        val job = callerScope.launch {
            loadDashboardIsolated(
                loadFeed = trackingLoader("feed", 100, "feed", events),
                loadWeather = trackingLoader("weather", 100, "weather", events),
                loadRecommendations = trackingLoader("recommendations", 100, "recommendations", events),
            )
        }

        try {
            runCurrent()
            advanceTimeBy(50)
            runCurrent()
            callerScope.cancel()
            advanceUntilIdle()

            assertTrue(job.isCancelled)
            assertEquals(
                setOf("feed:cancelled", "weather:cancelled", "recommendations:cancelled"),
                events.toSet(),
            )
        } finally {
            callerScope.cancel()
        }
    }

    @Test
    fun `fault isolation - SupervisorJob keeps siblings alive and routes failures to handler`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val handledFailures = mutableListOf<String>()
        val handler = CoroutineExceptionHandler { _, throwable ->
            handledFailures += throwable.message.orEmpty()
        }
        val supervisedScope = CoroutineScope(SupervisorJob() + dispatcher + handler)
        var siblingCompleted = false

        try {
            supervisedScope.launch {
                delay(50)
                throw IllegalStateException("weather unavailable")
            }
            supervisedScope.launch {
                delay(100)
                siblingCompleted = true
            }

            advanceUntilIdle()

            assertEquals(listOf("weather unavailable"), handledFailures)
            assertTrue(siblingCompleted)
            assertTrue(supervisedScope.isActive)
        } finally {
            supervisedScope.cancel()
        }
    }

    @Test
    fun `cancellation - catch Exception swallows CancellationException and keeps running`() = runTest {
        val events = mutableListOf<String>()

        runCancellationSwallowingWorker(events)

        assertEquals(
            listOf(
                "work-1",
                "swallowed:CancellationException",
                "swallowed:CancellationException",
                "zombie-finished",
            ),
            events,
        )
    }

    @Test
    fun `cancellation - rethrowing and NonCancellable cleanup stops work and finishes cleanup`() = runTest {
        val events = mutableListOf<String>()

        runCancellationAwareWorker(events)

        assertEquals(
            listOf(
                "work-1",
                "cancellation-rethrown",
                "cleanup-finished",
            ),
            events,
        )
    }

    private fun trackingLoader(
        name: String,
        delayMs: Long,
        result: String,
        events: MutableList<String>,
    ): suspend () -> String = {
        try {
            delay(delayMs)
            events += "$name:success"
            result
        } catch (e: CancellationException) {
            events += "$name:cancelled"
            throw e
        }
    }

    private suspend fun expectFailure(block: suspend () -> Unit): Throwable {
        try {
            block()
        } catch (e: Throwable) {
            return e
        }
        throw AssertionError("Expected the block to fail, but it completed normally")
    }
}
