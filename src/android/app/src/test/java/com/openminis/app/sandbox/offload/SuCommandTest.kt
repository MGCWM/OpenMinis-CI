package com.openminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SuCommandTest {

    @Test
    fun emptyArgvIsHelp() {
        val p = SuCommand.parse(listOf("su"))
        assertEquals(SuCommand.Kind.HELP, p.kind)
        assertNull(p.command)
    }

    @Test
    fun dashCCapturesSingleCommandToken() {
        val p = SuCommand.parse(listOf("su", "-c", "id"))
        assertEquals(SuCommand.Kind.EXEC, p.kind)
        assertEquals("id", p.command)
        assertEquals(SuCommand.DEFAULT_TIMEOUT_MS, p.timeoutMs)
    }

    @Test
    fun dashCWithQuotedPayloadStaysOneArgvSlot() {
        val p = SuCommand.parse(listOf("android-su", "-c", "ls /data"))
        assertEquals(SuCommand.Kind.EXEC, p.kind)
        assertEquals("ls /data", p.command)
    }

    @Test
    fun execJoinsRemainingTokens() {
        val p = SuCommand.parse(listOf("android-su", "exec", "getprop", "ro.build.version.release"))
        assertEquals(SuCommand.Kind.EXEC, p.kind)
        assertEquals("getprop ro.build.version.release", p.command)
    }

    @Test
    fun timeoutFlagIsParsedBeforeCommand() {
        val p = SuCommand.parse(listOf("su", "--timeout", "15", "-c", "id"))
        assertEquals(SuCommand.Kind.EXEC, p.kind)
        assertEquals("id", p.command)
        assertEquals(15_000L, p.timeoutMs)
    }

    @Test
    fun statusAndPingSkipExec() {
        assertEquals(SuCommand.Kind.STATUS, SuCommand.parse(listOf("su", "status")).kind)
        assertEquals(SuCommand.Kind.STATUS, SuCommand.parse(listOf("android-su", "ping")).kind)
    }

    @Test
    fun missingDashCValueIsInvalid() {
        assertEquals(SuCommand.Kind.INVALID, SuCommand.parse(listOf("su", "-c")).kind)
        assertEquals(SuCommand.Kind.INVALID, SuCommand.parse(listOf("android-su", "exec")).kind)
    }

    @Test
    fun candidateListCoversMagiskAndKernelSU() {
        assertTrue(SuCommand.SU_CANDIDATES.contains("/system/bin/su"))
        assertTrue(SuCommand.SU_CANDIDATES.contains("/system/bin/ksu"))
        assertTrue(SuCommand.SU_CANDIDATES.contains("/debug_ramdisk/su"))
    }

    @Test
    fun probeRequiresUidZero() {
        assertTrue(SuCommand.probeSucceeded(0, "uid=0(root) gid=0(root) groups=0(root)\n"))
        org.junit.Assert.assertFalse(SuCommand.probeSucceeded(1, "Permission denied\n"))
        org.junit.Assert.assertFalse(SuCommand.probeSucceeded(1, ""))
        org.junit.Assert.assertFalse(SuCommand.probeSucceeded(124, "android-su: timed out after 60000ms\n"))
        // A fake su that drops to the shell uid must not count as elevation.
        org.junit.Assert.assertFalse(SuCommand.probeSucceeded(0, "uid=2000(shell) gid=2000(shell)\n"))
        // uid=0 must be a whole field, not a substring of another uid.
        org.junit.Assert.assertFalse(SuCommand.probeSucceeded(0, "uid=10000(u0_a100)\n"))
    }

    @Test
    fun runHostCapsRetainedOutput() {
        val (code, output) = SuCommand.runHost(
            listOf("sh", "-c", "yes | head -c 1100000"),
            30_000,
        )
        assertEquals(0, code)
        assertTrue(output.length <= SuCommand.MAX_OUTPUT_BYTES + 128)
        assertTrue(output.contains("output truncated"))
        assertTrue(output.contains("1100000 bytes total"))
    }
}
