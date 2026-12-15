package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonRuntimeProcessPolicyTest {
    @Test
    fun pythonProcessNameIsPackageScoped() {
        assertEquals(
            "org.droidpy.next.beta:python",
            PythonRuntimeProcessPolicy.pythonProcessName("org.droidpy.next.beta")
        )
    }

    @Test
    fun onlyPythonProcessIsRecognizedAsRuntimeHost() {
        assertTrue(
            PythonRuntimeProcessPolicy.isPythonProcess(
                "org.droidpy.next.beta",
                "org.droidpy.next.beta:python"
            )
        )
        assertFalse(
            PythonRuntimeProcessPolicy.isPythonProcess(
                "org.droidpy.next.beta",
                "org.droidpy.next.beta"
            )
        )
        assertFalse(
            PythonRuntimeProcessPolicy.isPythonProcess(
                "org.droidpy.next.beta",
                "org.droidpy.next.beta:python:child"
            )
        )
    }

    @Test
    fun uiInitializationIsRestrictedToMainProcess() {
        assertTrue(
            PythonRuntimeProcessPolicy.shouldInitializeUiProcess(
                "org.droidpy.next.beta",
                "org.droidpy.next.beta"
            )
        )
        assertFalse(
            PythonRuntimeProcessPolicy.shouldInitializeUiProcess(
                "org.droidpy.next.beta",
                "org.droidpy.next.beta:python"
            )
        )
    }
}
