package io.github.bluntvoice.androidgamepad

import android.content.SharedPreferences
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityTest {
    @Test fun injectorMustReturnABooleanBeforeUse() {
        val valid = String::class.java.getMethod("isEmpty")
        assertSame(valid, valid.checkedInjector())
        val wrong = String::class.java.getMethod("length")
        val failure = assertThrows(IllegalStateException::class.java) { wrong.checkedInjector() }
        assertTrue(touchError(failure).contains("返回类型不兼容"))
    }

    @Test fun incompatibleFrameworkAndPermissionDenialGiveDifferentDiagnostics() {
        for (failure in listOf(ClassNotFoundException(), NoSuchFieldException(), NoSuchMethodError())) {
            assertTrue(touchError(failure).contains("缺少兼容"))
        }
        val denied = InvocationTargetException(SecurityException("denied"))
        assertTrue(touchError(denied).contains("Shizuku 权限"))
        assertEquals("目标游戏已经离开前台", touchError(IllegalStateException("目标游戏已经离开前台")))
    }

    @Test fun groupedSettingsCommitOnceAndReportWriteFailure() {
        for (succeeds in listOf(true, false)) {
            val calls = mutableListOf<String>()
            val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) {
                    instance, method, args ->
                when (method.name) {
                    "putFloat" -> { calls.add(args[0] as String); instance }
                    "commit" -> { calls.add("commit"); succeeds }
                    else -> error("Unexpected settings operation: ${method.name}")
                }
            }
            val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) {
                    _, method, _ ->
                check(method.name == "edit")
                editor
            } as SharedPreferences
            fun save() = prefs.commitChecked("保存失败") {
                putFloat("hintOpacity", .7f)
                putFloat("panelOpacity", .9f)
            }
            if (succeeds) save() else {
                val failure = assertThrows(IllegalStateException::class.java) { save() }
                assertEquals("保存失败", failure.message)
            }
            assertEquals(listOf("hintOpacity", "panelOpacity", "commit"), calls)
        }
    }
}
