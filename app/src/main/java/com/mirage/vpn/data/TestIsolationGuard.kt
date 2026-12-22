package com.mirage.vpn.data

/**
 * Enforces that state-mutating Android instrumentation tests never run against
 * the production client package ([PRODUCTION_PACKAGE]).
 */
internal object TestIsolationGuard {

    const val PRODUCTION_PACKAGE = "com.mirage.vpn"
    const val ISOLATED_TEST_PACKAGE = "com.mirage.vpn.isolated"

    fun requireIsolatedTarget(targetPackage: String?, testPackage: String?) {
        val target = targetPackage?.trim().orEmpty()
        val test = testPackage?.trim().orEmpty()
        if (target.isEmpty() || target == PRODUCTION_PACKAGE || target != ISOLATED_TEST_PACKAGE) {
            throw SecurityException(
                "Refusing to run instrumented tests against targetPackage='$target'; " +
                    "expected '$ISOLATED_TEST_PACKAGE' (never '$PRODUCTION_PACKAGE').",
            )
        }
        if (test.isEmpty() || test == PRODUCTION_PACKAGE || test == target) {
            throw SecurityException(
                "Refusing to run instrumented tests with testPackage='$test' against targetPackage='$target'.",
            )
        }
    }

    fun requireIsolatedStoragePaths(targetPackage: String?, vararg paths: String) {
        val target = targetPackage?.trim().orEmpty()
        if (target != ISOLATED_TEST_PACKAGE) {
            throw SecurityException(
                "Refusing storage write for targetPackage='$target'; expected '$ISOLATED_TEST_PACKAGE'.",
            )
        }
        if (paths.isEmpty()) {
            throw SecurityException("Storage path verification requires at least one path.")
        }
        for (raw in paths) {
            val normalized = raw.replace('\\', '/').trimEnd('/')
            val pointsToProduction = normalized.contains("/$PRODUCTION_PACKAGE/") ||
                normalized.endsWith("/$PRODUCTION_PACKAGE")
            val pointsToIsolated = normalized.contains("/$ISOLATED_TEST_PACKAGE/") ||
                normalized.endsWith("/$ISOLATED_TEST_PACKAGE")
            if (normalized.isEmpty() || pointsToProduction || !pointsToIsolated) {
                throw SecurityException(
                    "Refusing storage write outside isolated package '$ISOLATED_TEST_PACKAGE': '$raw'.",
                )
            }
        }
    }

    fun <T> prepareBeforeWrite(
        targetPackage: String?,
        paths: List<String>,
        validateFixture: () -> T,
        write: (T) -> Unit,
    ): T {
        requireIsolatedStoragePaths(targetPackage, *paths.toTypedArray())
        val prepared = validateFixture()
        write(prepared)
        return prepared
    }
}
