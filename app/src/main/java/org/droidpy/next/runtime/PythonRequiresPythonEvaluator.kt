package org.droidpy.next.runtime

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Evaluates PEP 440 Requires-Python constraints using the same packaging implementation
 * bundled with the selected runtime's pip. Unknown or invalid results fail closed.
 */
internal class PythonRequiresPythonEvaluator(
    private val session: OfficialPythonRuntimeSession,
    private val workingDirectory: File
) {
    fun evaluate(specifier: String, pythonVersions: Set<String>): Map<String, Boolean> {
        require(pythonVersions.isNotEmpty()) { "At least one Python runtime version is required" }
        require(pythonVersions.all { it.isNotBlank() }) { "Python runtime versions cannot be blank" }

        val payload = JSONObject()
            .put("specifier", specifier)
            .put("versions", JSONArray(pythonVersions.toList()))
            .toString()
        val output = StringBuilder()
        val exitCode = session.executeSource(buildSource(payload), workingDirectory) {
            output.append(it)
        }
        check(exitCode == 0) {
            "PEP 440 Requires-Python evaluation failed (exit=$exitCode)"
        }

        val resultLine = output.lineSequence()
            .lastOrNull { it.startsWith(RESULT_PREFIX) }
            ?: throw IllegalStateException("PEP 440 Requires-Python evaluator returned no result")
        val results = JSONObject(resultLine.removePrefix(RESULT_PREFIX))
        return pythonVersions.associateWith { version ->
            require(results.has(version)) {
                "PEP 440 Requires-Python evaluator omitted a runtime version"
            }
            results.optBoolean(version, false)
        }
    }

    internal fun buildSource(payload: String): String = """
        import json
        from pip._vendor.packaging.specifiers import SpecifierSet
        from pip._vendor.packaging.version import Version

        _droidpy_payload = json.loads(${JSONObject.quote(payload)})
        _droidpy_specifier = SpecifierSet(_droidpy_payload["specifier"])
        _droidpy_results = {}
        for _droidpy_version in _droidpy_payload["versions"]:
            try:
                _droidpy_results[_droidpy_version] = _droidpy_specifier.contains(
                    Version(_droidpy_version),
                    prereleases=True
                )
            except Exception:
                _droidpy_results[_droidpy_version] = False
        print(${JSONObject.quote(RESULT_PREFIX)} + json.dumps(
            _droidpy_results,
            separators=(",", ":")
        ))
    """.trimIndent()

    private companion object {
        const val RESULT_PREFIX = "DROIDPY_REQUIRES_PYTHON_RESULT="
    }
}
