package ai.opencode.core.files

import kotlinx.serialization.Serializable

/** A phone-local folder granted by the user, associated with one server session. */
@Serializable
data class PhoneFolderGrant(
    val uri: String,
    val rootDocumentID: String,
    val displayName: String? = null,
)
