package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.MapRuntimeConfig
import dev.rubentxu.pipeline.v2.domain.RuntimeConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/**
 * The binding between a runtime config and the scopes that read it.
 *
 * ## The guarantee under trial
 *
 * A config bound for the thread is the config every scoped context reads
 * until it is cleared: nesting restores the outer config, absence answers
 * the stub, and the public scope and the binding are one stack and not two
 * copies. A build that fails inside the block leaves the stack as it found
 * it, so the next build — bound and cleared by its own caller — reads its
 * own config and nothing of the failed one.
 *
 * ## Why the instrument is this cheap
 *
 * The binding is a thread-confined stack over [RuntimeConfig] values, so the
 * rows bind real configs, build real pipelines through the plain `pipeline`
 * entry point and read the answers back. The interleaved rows synchronize
 * with a barrier instead of a sleep, so the overlap they prove is the
 * overlap the barrier forced.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RuntimeBindingTest {

    @AfterEach
    fun unbindEverything() {
        while (RuntimeBinding.current() !== StubRuntimeConfig) {
            RuntimeBinding.clear()
        }
    }

    @Test
    fun `absence answers the stub and a bound config answers until cleared`() {
        assertSame(StubRuntimeConfig, RuntimeBinding.current())
        assertNull(RuntimeBinding.current().env("TARGET"))
        assertEquals("", RuntimeBinding.current().osName())

        val bound = host("bound", "Linux")
        RuntimeBinding.set(bound)
        try {
            assertSame(bound, RuntimeBinding.current())
            assertEquals("bound", RuntimeBinding.current().env("TARGET"))
        } finally {
            RuntimeBinding.clear()
        }

        assertSame(StubRuntimeConfig, RuntimeBinding.current())
    }

    @Test
    fun `nesting restores the outer config on clear`() {
        val outer = host("outer", "Linux")
        val inner = host("inner", "Windows 11")
        RuntimeBinding.set(outer)
        RuntimeBinding.set(inner)
        try {
            assertSame(inner, RuntimeBinding.current())
        } finally {
            RuntimeBinding.clear()
        }

        assertSame(outer, RuntimeBinding.current())
        RuntimeBinding.clear()
        assertSame(StubRuntimeConfig, RuntimeBinding.current())
    }

    @Test
    fun `the public scope and the binding share one stack`() {
        val bound = host("bound", "Linux")
        DslRuntimeConfigScope.set(bound)
        try {
            assertSame(bound, RuntimeBinding.current())
            assertSame(bound, DslRuntimeConfigScope.current())
            assertSame(bound, currentRuntimeConfig())
        } finally {
            DslRuntimeConfigScope.clear()
        }

        assertSame(StubRuntimeConfig, RuntimeBinding.current())
    }

    @Test
    fun `a plain pipeline reads the config bound for the thread`() {
        RuntimeBinding.set(host("bound", "Linux"))
        val boundReading = try {
            answeredByPlainPipeline()
        } finally {
            RuntimeBinding.clear()
        }

        assertEquals("bound", boundReading.target)
        assertEquals(true, boundReading.unix)

        val unboundReading = answeredByPlainPipeline()

        assertNull(unboundReading.target)
        assertEquals(false, unboundReading.unix)
    }

    @Test
    fun `a build that fails leaves no binding for the next build`() {
        val failed = host("failed", "Linux")
        RuntimeBinding.set(failed)
        try {
            assertThrows(IllegalStateException::class.java) {
                pipeline {
                    throw IllegalStateException("build failed")
                }
            }
        } finally {
            RuntimeBinding.clear()
        }

        assertSame(StubRuntimeConfig, RuntimeBinding.current())

        val next = host("next", "Windows 11")
        RuntimeBinding.set(next)
        val nextReading = try {
            answeredByPlainPipeline()
        } finally {
            RuntimeBinding.clear()
        }

        assertEquals("next", nextReading.target)
        assertEquals(false, nextReading.unix)
    }

    @Test
    fun `a failure inside a nested build restores the outer binding`() {
        val outer = host("outer", "Linux")
        val inner = host("inner", "Linux")
        RuntimeBinding.set(outer)
        RuntimeBinding.set(inner)
        assertThrows(IllegalStateException::class.java) {
            pipeline {
                throw IllegalStateException("build failed")
            }
        }
        RuntimeBinding.clear()

        assertSame(outer, RuntimeBinding.current())
        assertEquals("outer", answeredByPlainPipeline().target)
    }

    @Test
    fun `two threads bound at once each read their own config`() {
        val barrier = CyclicBarrier(2)
        val failures = CopyOnWriteArrayList<Throwable>()
        val readings = CopyOnWriteArrayList<Pair<String?, Boolean?>>()

        fun worker(name: String): Thread = Thread {
            val own = host(name, "Linux")
            RuntimeBinding.set(own)
            try {
                barrier.await(10, TimeUnit.SECONDS)
                assertSame(own, RuntimeBinding.current())
                readings.add(answeredByPlainPipeline().let { it.target to it.unix })
                barrier.await(10, TimeUnit.SECONDS)
                assertSame(own, RuntimeBinding.current())
            } catch (failure: Throwable) {
                failures.add(failure)
            } finally {
                RuntimeBinding.clear()
            }
        }

        val first = worker("first")
        val second = worker("second")
        first.start()
        second.start()
        first.join(30_000)
        second.join(30_000)

        assertFalse(first.isAlive, "the first thread did not finish")
        assertFalse(second.isAlive, "the second thread did not finish")
        assertTrue(failures.isEmpty(), "a bound thread read another thread's config: $failures")
        assertEquals(setOf("first", "second"), readings.map { it.first }.toSet())
        assertTrue(readings.all { it.second == true }, "both builds read the Unix platform: $readings")
    }

    /** What a plain `pipeline { }` build reads from the bound config. */
    private data class Reading(val target: String?, val unix: Boolean?)

    private fun answeredByPlainPipeline(): Reading {
        var target: String? = "not-read"
        var unix: Boolean? = null
        pipeline {
            target = env("TARGET")
            stages {
                stage("build") {
                    unix = isUnix()
                }
            }
        }
        assertTrue(target != "not-read", "the build did not read the variable")
        assertNotNull(unix, "the build did not read the platform")
        return Reading(target, unix)
    }

    private fun host(target: String, osName: String): RuntimeConfig =
        MapRuntimeConfig(
            env = mapOf("TARGET" to target),
            properties = mapOf("os.name" to osName),
        )
}
