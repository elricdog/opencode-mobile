package ai.opencode.feature.settings

import androidx.core.content.FileProvider

/** Serves the downloaded update APK to Android's installer (SMIOpenCode fork). */
class UpdateFileProvider : FileProvider(R.xml.update_file_paths)
