package com.openandroidintelligence.mobile.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeLogSanitizerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun retainsOnlyVerifiedCrashSymbolsAndNoSensitiveBytes() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.ASSISTANT_SESSION)
        val message = "Authorization: Bearer synthetic-auth; Cookie: synthetic-session; ssh-private-key synthetic-private-key"
        val error = IllegalStateException(message, IllegalArgumentException("synthetic-chat-message"))
        error.addSuppressed(IllegalArgumentException("synthetic-sms-and-notification"))
        error.stackTrace = (listOf(
            StackTraceElement(javaClass.name, "retainsOnlyVerifiedCrashSymbolsAndNoSensitiveBytes", "/tmp/synthetic-file.kt", 146),
            StackTraceElement("untrusted.synthetic.PrivateClass", "read", null, 123),
            StackTraceElement("com.openandroidintelligence.synthetic.PretendApp", "read", null, 124),
            StackTraceElement(javaClass.name, "syntheticValidLookingMethod", null, 125),
        ) + List(15) { StackTraceElement("java.lang.Thread", "run", "Thread.java", 22) }).toTypedArray()

        store.recordCrash(error)

        val record = RuntimeLogStore(directory, RuntimeLogProcess.MAIN).snapshot().records.single()
        assertEquals(RuntimeLogEvent.UNCAUGHT_EXCEPTION, record.event)
        assertEquals(RuntimeLogLevel.ERROR, record.level)
        assertEquals(RuntimeLogProcess.ASSISTANT_SESSION, record.process)
        val crash = requireNotNull(record.crash)
        assertEquals("java.lang.IllegalStateException", crash.exceptionClass)
        assertEquals(12, crash.frames.size)
        assertEquals(RuntimeStackFrame(javaClass.name, "retainsOnlyVerifiedCrashSymbolsAndNoSensitiveBytes", 146), crash.frames[0])
        assertEquals(RuntimeStackFrame("redacted", "redacted", null), crash.frames[1])
        assertEquals(RuntimeStackFrame("redacted", "redacted", null), crash.frames[2])
        assertEquals(RuntimeStackFrame(javaClass.name, "redacted", null), crash.frames[3])
        assertEquals(RuntimeStackFrame("java.lang.Thread", "run", 22), crash.frames[11])
        val persisted = directory.resolve("runtime-log-v1.jsonl").readBytes().decodeToString()
        assertTrue(persisted.contains("java.lang.IllegalStateException"))
        assertFalse(persisted.contains("synthetic", ignoreCase = true))
        assertFalse(persisted.contains("Thread.java"))
        assertFalse(persisted.contains("Authorization"))
        assertFalse(persisted.contains("Cookie"))
    }

    @Test
    fun readingACrashRechecksExceptionAndFrameSymbolsFromDisk() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        val cause = IllegalStateException().also {
            it.stackTrace = arrayOf(StackTraceElement("java.lang.Thread", "run", null, -2))
        }
        store.recordCrash(cause)
        val file = directory.resolve("runtime-log-v1.jsonl")
        file.writeText(file.readText().replace("java.lang.IllegalStateException", "java.lang.Thread")
            .replace("\"methodName\":\"run\"", "\"methodName\":\"fakeSensitiveValue\""))

        val record = store.snapshot().records.single()
        val crash = requireNotNull(record.crash)
        assertEquals("redacted", crash.exceptionClass)
        assertEquals("redacted", crash.frames.single().methodName)
        assertNull(crash.frames.single().lineNumber)
    }
}
