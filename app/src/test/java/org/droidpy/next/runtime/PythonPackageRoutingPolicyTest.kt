package org.droidpy.next.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonPackageRoutingPolicyTest {
    @Test
    fun recognizesPipEntryPointsWithoutMatchingOrdinaryPythonScripts() {
        assertTrue(PythonPackageRoutingPolicy.isPipCommand("python -m pip list --outdated --format=json"))
        assertTrue(PythonPackageRoutingPolicy.isPipCommand("/data/user/0/app/files/usr/bin/python3 -m pip install requests"))
        assertTrue(PythonPackageRoutingPolicy.isPipCommand("pip3 uninstall -y requests"))
        assertTrue(PythonPackageRoutingPolicy.isPipCommand("\"/data/user/0/app/files/home/.droidpy_bin/pip\" install requests"))
        assertFalse(PythonPackageRoutingPolicy.isPipCommand("python \"\$HOME/.droidpy_lib/droidpy_native.py\" doctor"))
        assertFalse(PythonPackageRoutingPolicy.isPipCommand("echo python -m pip list"))
    }

    @Test
    fun blocksOnlyPipOperationsForSelectedOfficialRuntime() {
        assertTrue(PythonPackageRoutingPolicy.shouldBlockPipCommand(true, "python -m pip install requests"))
        assertFalse(PythonPackageRoutingPolicy.shouldBlockPipCommand(false, "python -m pip install requests"))
        assertTrue(PythonPackageRoutingPolicy.shouldBlockPipInstallMode(true, "pip"))
        assertTrue(PythonPackageRoutingPolicy.shouldBlockPipInstallMode(true, "pip-upgrade"))
        assertFalse(PythonPackageRoutingPolicy.shouldBlockPipInstallMode(true, "pkg"))
        assertFalse(PythonPackageRoutingPolicy.shouldBlockPipInstallMode(false, "pip"))
    }
}
