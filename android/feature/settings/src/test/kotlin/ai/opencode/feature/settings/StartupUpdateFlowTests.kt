package ai.opencode.feature.settings

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SMIOpenCode fork: the startup update prompt's flow, with a fake updater client. */
class StartupUpdateFlowTests {
    private val update = AppUpdate("1.2.0", "https://example.test/1.2.0.apk")

    private fun flow(
        check: suspend () -> AppUpdate?,
        permission: suspend () -> Boolean = { true },
        download: suspend (AppUpdate, suspend (Float) -> Unit) -> Unit = { _, _ -> },
        states: MutableList<StartupUpdateState> = mutableListOf(),
    ) = StartupUpdateFlow(
        AppUpdaterClient(check = check, ensureInstallPermission = permission, downloadAndInstall = download),
    ) { states += it }

    @Test fun aNewerReleaseOpensThePromptAtStartup() = runTest {
        val states = mutableListOf<StartupUpdateState>()
        val flow = flow(check = { update }, states = states)
        flow.checkAtStartup()
        assertEquals(StartupUpdateState.Offer(update), flow.state)
        assertEquals(listOf<StartupUpdateState>(StartupUpdateState.Offer(update)), states)
    }

    @Test fun aFailedCheckOrNoNewerReleaseStaysSilent() = runTest {
        val checks = listOf<suspend () -> AppUpdate?>(
            { null },
            { throw AppUpdateError.NoRelease },
            { throw AppUpdateError.Failed("offline") },
        )
        for (check in checks) {
            val states = mutableListOf<StartupUpdateState>()
            val flow = flow(check = check, states = states)
            flow.checkAtStartup()
            assertEquals(StartupUpdateState.Hidden, flow.state)
            assertTrue("a silent check emits no state", states.isEmpty())
        }
    }

    @Test fun notNowDismissesThePrompt() = runTest {
        val flow = flow(check = { update })
        flow.checkAtStartup()
        flow.dismiss()
        assertEquals(StartupUpdateState.Hidden, flow.state)
    }

    @Test fun confirmingWithoutInstallPermissionAsksForIt() = runTest {
        val flow = flow(check = { update }, permission = { false })
        flow.checkAtStartup()
        flow.confirm()
        val failed = flow.state as StartupUpdateState.Failed
        assertEquals(update, failed.update)
        flow.dismiss()
        assertEquals(StartupUpdateState.Hidden, flow.state)
    }

    @Test fun confirmingDownloadsAndHidesWhenTheInstallerTakesOver() = runTest {
        val flow = flow(
            check = { update },
            download = { _, onProgress -> onProgress(0.5f); onProgress(1f) },
        )
        flow.checkAtStartup()
        flow.confirm()
        assertEquals(StartupUpdateState.Hidden, flow.state)
    }

    @Test fun aFailedDownloadOffersRetry() = runTest {
        var attempts = 0
        val flow = flow(
            check = { update },
            download = { _, _ ->
                attempts += 1
                if (attempts == 1) throw AppUpdateError.Failed("HTTP 500")
            },
        )
        flow.checkAtStartup()
        flow.confirm()
        assertEquals(update, (flow.state as StartupUpdateState.Failed).update)
        flow.confirm()
        assertEquals(StartupUpdateState.Hidden, flow.state)
        assertEquals(2, attempts)
    }
}
