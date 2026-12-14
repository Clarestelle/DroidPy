package org.droidpy.next.runtime

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonRequiresPythonEvaluatorTest {
    @Test
    fun buildsEvaluatorUsingPipsVendoredPep440Implementation() {
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { "3.15.3" },
            executeCode = { 0 },
            interruptRuntime = {}
        )
        val evaluator = PythonRequiresPythonEvaluator(session, File("."))
        val payload = JSONObject()
            .put("specifier", ">=3.10,<3.15")
            .put("versions", org.json.JSONArray(listOf("3.14.2", "3.15.0")))
            .toString()

        val source = evaluator.buildSource(payload)

        assertTrue(source.contains("from pip._vendor.packaging.specifiers import SpecifierSet"))
        assertTrue(source.contains("from pip._vendor.packaging.version import Version"))
        assertTrue(source.contains("prereleases=True"))
        assertTrue(source.contains("DROIDPY_REQUIRES_PYTHON_RESULT="))
        assertFalse(source.contains("eval("))
        session.close()
    }

    @Test
    fun payloadIsEmbeddedAsAQuotedStringRatherThanPythonCode() {
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { "3.15.3" },
            executeCode = { 0 },
            interruptRuntime = {}
        )
        val evaluator = PythonRequiresPythonEvaluator(session, File("."))
        val payload = JSONObject()
            .put("specifier", ">=3.10; print('unexpected')")
            .put("versions", org.json.JSONArray(listOf("3.14.2")))
            .toString()

        val source = evaluator.buildSource(payload)

        assertTrue(source.contains("json.loads("))
        assertTrue(source.contains(JSONObject.quote(payload)))
        session.close()
    }
}
