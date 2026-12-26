package ai.opencode.feature.settings

import ai.opencode.core.store.TestStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SMIOpenCode fork: the in-app updater's parsing, comparison and row state. */
class AppUpdateTests {
    @Test fun versionsCompareComponentWise() {
        assertTrue(compareVersions("1.1.9", "1.1.8") > 0)
        assertTrue(compareVersions("1.2.0", "1.10.0") < 0)
        assertEquals(0, compareVersions("1.1.8", "1.1.8"))
        assertEquals(0, compareVersions("nightly", "1.1.8"))
    }

    @Test fun theLatestReleaseOffersOnlyNewerApkReleases() {
        val newer = """{"tag_name":"smio-android-v1.1.9","assets":[{"name":"smio-pencode-1.1.9.apk","browser_download_url":"https://example.test/1.1.9.apk"},{"name":"notes.txt","browser_download_url":"https://example.test/notes.txt"}]}"""
        assertEquals(AppUpdate("1.1.9", "https://example.test/1.1.9.apk"), parseLatestRelease(newer, "1.1.8"))
        assertNull(parseLatestRelease(newer, "1.1.9"))
        assertNull(parseLatestRelease(newer, "1.2.0"))
        val noApk = """{"tag_name":"smio-android-v1.1.9","assets":[{"name":"notes.txt","browser_download_url":"https://example.test/notes.txt"}]}"""
        assertNull(parseLatestRelease(noApk, "1.1.8"))
        assertNull(parseLatestRelease("not json", "1.1.8"))
    }

    @Test fun theRowAppearsOnlyWhenAReleaseIsNewer() = runTest {
        val store = TestStore(SettingsFeature.State(), SettingsFeature(), this) { }
        store.exhaustive = false
        store.send(SettingsFeature.Action.AppUpdateCheckFinished(null))
        assertNull(store.state.appUpdate)
        store.send(SettingsFeature.Action.AppUpdateCheckFinished(AppUpdate("1.1.9", "https://example.test/1.1.9.apk")))
        assertEquals(AppUpdateState.Phase.Available, store.state.appUpdate?.phase)
        store.finish()
    }

    @Test fun aDownloadWithoutInstallPermissionFailsTheRow() = runTest {
        val store = TestStore(
            SettingsFeature.State(appUpdate = AppUpdateState(AppUpdate("1.1.9", "https://example.test/1.1.9.apk"), AppUpdateState.Phase.Available)),
            SettingsFeature(),
            this,
        ) {
            this[AppUpdaterClient] = AppUpdaterClient(
                check = { throw AppUpdateError.Failed(null) },
                ensureInstallPermission = { false },
                downloadAndInstall = { _, _ -> },
            )
        }
        store.exhaustive = false
        store.send(SettingsFeature.Action.AppUpdateDownloadTapped)
        store.receive({ it is SettingsFeature.Action.AppUpdateFailed }, "AppUpdateFailed")
        assertTrue(store.state.appUpdate?.phase is AppUpdateState.Phase.Failed)
        store.finish()
    }

    @Test fun downloadingReportsProgressUntilTheInstallerTakesOver() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = TestStore(
            SettingsFeature.State(appUpdate = AppUpdateState(AppUpdate("1.1.9", "https://example.test/1.1.9.apk"), AppUpdateState.Phase.Available)),
            SettingsFeature(),
            this,
        ) {
            this[AppUpdaterClient] = AppUpdaterClient(
                check = { throw AppUpdateError.Failed(null) },
                ensureInstallPermission = { true },
                downloadAndInstall = { _, onProgress -> onProgress(0.42f); gate.await(); onProgress(1f) },
            )
        }
        store.exhaustive = false
        store.send(SettingsFeature.Action.AppUpdateDownloadTapped)
        store.receive({ it is SettingsFeature.Action.AppUpdateProgress }, "AppUpdateProgress")
        val phase = store.state.appUpdate?.phase
        assertTrue(phase is AppUpdateState.Phase.Downloading)
        assertEquals(0.42f, (phase as AppUpdateState.Phase.Downloading).fraction, 0.001f)
        gate.complete(Unit)
        store.finish()
    }
}
