package com.mirage.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestIsolationGuardTest {

    @Test
    fun rejectsProductionTargetPackage() {
        val err = runCatching {
            TestIsolationGuard.requireIsolatedTarget(
                targetPackage = "com.mirage.vpn",
                testPackage = "com.mirage.vpn.test",
            )
        }.exceptionOrNull()
        assertTrue(err is SecurityException)
    }

    @Test
    fun rejectsUnexpectedTargetAndSameTestPackage() {
        val wrongTarget = runCatching {
            TestIsolationGuard.requireIsolatedTarget(
                targetPackage = "com.mirage.vpn.other",
                testPackage = "com.mirage.vpn.other.test",
            )
        }.exceptionOrNull()
        assertTrue(wrongTarget is SecurityException)

        val samePkg = runCatching {
            TestIsolationGuard.requireIsolatedTarget(
                targetPackage = TestIsolationGuard.ISOLATED_TEST_PACKAGE,
                testPackage = TestIsolationGuard.ISOLATED_TEST_PACKAGE,
            )
        }.exceptionOrNull()
        assertTrue(samePkg is SecurityException)

        val prodTestPkg = runCatching {
            TestIsolationGuard.requireIsolatedTarget(
                targetPackage = TestIsolationGuard.ISOLATED_TEST_PACKAGE,
                testPackage = TestIsolationGuard.PRODUCTION_PACKAGE,
            )
        }.exceptionOrNull()
        assertTrue(prodTestPkg is SecurityException)
    }

    @Test
    fun acceptsIsolatedTargetAndTestPackage() {
        TestIsolationGuard.requireIsolatedTarget(
            targetPackage = "com.mirage.vpn.isolated",
            testPackage = "com.mirage.vpn.isolated.test",
        )
    }

    @Test
    fun enforcesIsolatedStoragePaths() {
        val prodPathErr = runCatching {
            TestIsolationGuard.requireIsolatedStoragePaths(
                "com.mirage.vpn.isolated",
                "/data/user/0/com.mirage.vpn/files",
            )
        }.exceptionOrNull()
        assertTrue(prodPathErr is SecurityException)

        val wrongPkgErr = runCatching {
            TestIsolationGuard.requireIsolatedStoragePaths(
                "com.mirage.vpn",
                "/data/user/0/com.mirage.vpn.isolated/files",
            )
        }.exceptionOrNull()
        assertTrue(wrongPkgErr is SecurityException)

        TestIsolationGuard.requireIsolatedStoragePaths(
            "com.mirage.vpn.isolated",
            "/data/user/0/com.mirage.vpn.isolated/files",
            "/data/user/0/com.mirage.vpn.isolated/no_backup",
            "/data/user/0/com.mirage.vpn.isolated/cache",
        )
    }

    @Test
    fun fixturePreparationFailureAbortsBeforeWrite() {
        var writeCalled = false
        val err = runCatching {
            TestIsolationGuard.prepareBeforeWrite(
                targetPackage = "com.mirage.vpn.isolated",
                paths = listOf("/data/user/0/com.mirage.vpn.isolated/files"),
                validateFixture = { throw IllegalStateException("fixture init failed") },
                write = { writeCalled = true },
            )
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertFalse(writeCalled)
    }

    @Test
    fun prepareBeforeWriteSucceedsOnlyWhenIsolatedAndValid() {
        var written: String? = null
        val result = TestIsolationGuard.prepareBeforeWrite(
            targetPackage = "com.mirage.vpn.isolated",
            paths = listOf("/data/user/0/com.mirage.vpn.isolated/no_backup"),
            validateFixture = { "synthetic-ok" },
            write = { written = it },
        )
        assertEquals("synthetic-ok", result)
        assertEquals("synthetic-ok", written)
    }
}
