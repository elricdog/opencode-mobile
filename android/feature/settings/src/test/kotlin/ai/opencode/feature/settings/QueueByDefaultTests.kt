package ai.opencode.feature.settings

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** SMIOpenCode fork: the Queue by Default toggle under Settings › Sessions › Composer. */
class QueueByDefaultTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun togglingQueueByDefaultWritesTheSharedKey() = runTest {
        val shared = SettingsTestShared()
        val store = TestStore(HomeSettingsFeature.State(), HomeSettingsFeature(), this) {
            this[SharedStore] = shared.store
        }
        store.exhaustive = false
        assertFalse(shared.get(SharedKeys.queueByDefault))
        store.send(HomeSettingsFeature.Action.QueueByDefaultChanged(true))
        assertTrue(shared.get(SharedKeys.queueByDefault))
        store.send(HomeSettingsFeature.Action.QueueByDefaultChanged(false))
        assertFalse(shared.get(SharedKeys.queueByDefault))
        store.finish()
    }
}
