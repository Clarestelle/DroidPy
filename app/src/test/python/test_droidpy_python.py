"""Unit tests for the terminal-to-official-CPython command bridge."""

from pathlib import Path
import types
import unittest

APP_ROOT = Path(__file__).resolve().parents[3]
ASSET = APP_ROOT / "src" / "main" / "assets" / "python" / "droidpy_python.py"
HELPER = types.ModuleType("droidpy_python_test")
exec(compile(ASSET.read_text(encoding="utf-8"), str(ASSET), "exec"), HELPER.__dict__)


class DroidPyPythonCommandTests(unittest.TestCase):
    def test_generated_python_commands_are_valid_source(self):
        commands = (
            [],
            ["--version"],
            ["-c", "print('hello')", "argument"],
            ["-m", "json.tool"],
            ["script.py", "argument"],
        )
        for arguments in commands:
            with self.subTest(arguments=arguments):
                compile(HELPER._python_source(list(arguments)), "<droidpy-generated>", "exec")

    def test_python_m_pip_install_uses_structured_package_transaction(self):
        calls = []

        def capture(path, payload, forward_input=False):
            calls.append((path, payload, forward_input))
            return 0

        HELPER._consume_stream = capture
        result = HELPER._run_pip(["install", "--upgrade", "httpx", "idna"])

        self.assertEqual(0, result)
        self.assertEqual(2, len(calls))
        self.assertEqual("/official-pip-stream", calls[0][0])
        self.assertEqual("upgrade", calls[0][1]["operation"])
        self.assertEqual("httpx", calls[0][1]["package"])
        self.assertEqual("idna", calls[1][1]["package"])

    def test_python_m_pip_uninstall_uses_structured_package_transaction(self):
        calls = []
        HELPER._consume_stream = lambda path, payload, forward_input=False: (
            calls.append((path, payload)) or 0
        )

        result = HELPER._run_pip(["uninstall", "-y", "httpx"])

        self.assertEqual(0, result)
        self.assertEqual("/official-pip-stream", calls[0][0])
        self.assertEqual("uninstall", calls[0][1]["operation"])
        self.assertEqual("httpx", calls[0][1]["package"])


if __name__ == "__main__":
    unittest.main()
