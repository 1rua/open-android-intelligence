package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun pumpUntil(scheduler: TestCoroutineScheduler, condition: () -> Boolean) = await {
    scheduler.runCurrent()
    condition()
}

private fun faultInjectionField(owner: Any, name: String) = generateSequence<Class<*>>(owner.javaClass) { it.superclass }
    .flatMap { it.declaredFields.asSequence() }.firstOrNull { it.name == name }?.apply { isAccessible = true }
    ?: throw AssertionError("找不到测试故障注入字段：${owner.javaClass.name}.$name")

internal fun privateField(owner: Any, name: String): Any? = faultInjectionField(owner, name).get(owner)
internal fun setPrivateField(owner: Any, name: String, value: Any?) = faultInjectionField(owner, name).set(owner, value)
