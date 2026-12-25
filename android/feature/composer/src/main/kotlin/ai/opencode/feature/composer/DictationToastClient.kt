package ai.opencode.feature.composer

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Short system toasts saying what dictation is doing while ServerIA processes the voice. */
class DictationToastClient(
    private val onShow: suspend (message: String) -> Unit = {},
) {
    suspend fun show(message: String) = onShow(message)

    companion object Key : DependencyKey<DictationToastClient> {
        override val liveValue: DictationToastClient by lazy {
            DictationToastClient(onShow = { message ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(dependency(AppContext), message, Toast.LENGTH_SHORT).show()
                }
            })
        }
        override val testValue: DictationToastClient = DictationToastClient()
    }
}
