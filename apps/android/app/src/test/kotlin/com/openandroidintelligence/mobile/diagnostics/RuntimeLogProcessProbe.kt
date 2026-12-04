package com.openandroidintelligence.mobile.diagnostics

import com.openandroidintelligence.gateway.schema.Json
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope

internal object RuntimeLogProcessProbe {
    const val BATCH_SIZE = 80

    @JvmStatic
    fun main(args: Array<String>) {
        val directory = File(args[1])
        when (args[0]) {
            "lock" -> RandomAccessFile(directory.resolve("runtime-log.lock"), "rw").use { file ->
                file.channel.lock().use { waitForParent() }
            }
            "write" -> {
                waitForParent()
                val store = RuntimeLogStore(directory, RuntimeLogProcess.ASSISTANT_KEEPER)
                repeat(BATCH_SIZE) { store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED) }
            }
            else -> error("未知测试模式")
        }
    }

    fun <T> withChild(mode: String, directory: File, test: (Process) -> T): T {
        val child = startChild(mode, directory)
        try {
            val ready = CompletableFuture.supplyAsync { child.inputStream.bufferedReader().readLine() }
            check(ready.get(5, TimeUnit.SECONDS) == "ready") { "子进程未就绪" }
            return test(child)
        } finally {
            child.destroyForcibly()
            child.waitFor(5, TimeUnit.SECONDS)
        }
    }

    fun releaseChild(child: Process) {
        child.outputStream.use { it.write(1) }
    }

    fun assertChildFinished(child: Process) {
        check(child.waitFor(10, TimeUnit.SECONDS)) { "子进程未退出" }
        check(child.exitValue() == 0) { child.inputStream.bufferedReader().readText() }
    }

    private fun startChild(mode: String, directory: File): Process {
        val java = File(System.getProperty("java.home"), "bin/java")
        val locations = listOf(javaClass, RuntimeLogStore::class.java, Json::class.java, Unit::class.java, CoroutineScope::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }
            .distinct().joinToString(File.pathSeparator)
        return ProcessBuilder(java.path, "-XX:-UsePerfData", "-cp", locations, javaClass.name, mode, directory.path)
            .redirectErrorStream(true)
            .start()
    }

    private fun waitForParent() {
        println("ready")
        System.out.flush()
        check(System.`in`.read() == 1) { "父进程未发送开始信号" }
    }
}
