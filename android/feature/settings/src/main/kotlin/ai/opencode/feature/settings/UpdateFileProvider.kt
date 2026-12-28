package ai.opencode.feature.settings

import androidx.core.content.FileProvider

/** Serves the downloaded update APK to Android's installer (SMIOpenCode fork). The paths come from the provider's `FILE_PROVIDER_PATHS` meta-data. */
class UpdateFileProvider : FileProvider()
