package com.v2ray.ang.util

import android.util.Log
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq

class LogUtilTest {

    @Test
    fun `throwable diagnostics are printed through Log println so R8 keeps them`() {
        val mocked = Mockito.mockStatic(Log::class.java)
        try {
            mocked.`when`<String> { Log.getStackTraceString(any()) }.thenAnswer { invocation ->
                "stack:" + (invocation.arguments[0] as Throwable).message
            }
            mocked.`when`<Int> { Log.println(anyInt(), any(), any()) }.thenReturn(0)

            LogUtil.e("HotaruTest", "StartCore-Manager: boom", IllegalStateException("boom"))

            val messageCaptor = argumentCaptor<String>()
            mocked.verify { Log.println(eq(Log.ERROR), eq("HotaruTest"), messageCaptor.capture()) }
            val printed = messageCaptor.firstValue
            assertTrue(printed.contains("StartCore-Manager: boom"), "message missing: $printed")
            assertTrue(printed.contains("stack:boom"), "throwable details missing: $printed")
        } finally {
            mocked.close()
        }
    }
}
