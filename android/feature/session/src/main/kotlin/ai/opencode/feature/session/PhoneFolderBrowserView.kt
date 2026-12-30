package ai.opencode.feature.session

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.Normalizer

/** The contents of the session Files sheet for one user-granted phone folder. */
@Composable
fun PhoneFolderBrowserView(
    store: StoreOf<PhoneFolderBrowserFeature.State, PhoneFolderBrowserFeature.Action>,
    onCancel: () -> Unit,
    onChoosePhoneFolder: () -> Unit,
) {
    val state by store.collectState()
    val route = state.currentRoute ?: PhoneFolderBrowserFeature.Route.Root
    val listing = state.currentListing
    var filter by rememberSaveable(route, state.grant) { mutableStateOf("") }
    LaunchedEffect(route, state.grant) { store.send(PhoneFolderBrowserFeature.Action.FolderAppeared(route)) }

    val entries = listing?.entries.orEmpty().filter { folded(it.displayName).contains(folded(filter)) }
    val folders = entries.filter { it.isDirectory }
    val files = entries.filter { !it.isDirectory }

    Column(Modifier.fillMaxWidth()) {
        SheetTitleBar(
            title = listing?.displayName ?: state.grant.displayName ?: stringResource(R.string.session_files_phone),
            leading = {
                if (state.routes.size > 1) {
                    TextButton(onClick = { store.send(PhoneFolderBrowserFeature.Action.Back) }) {
                        Text(stringResource(CoreR.string.common_back))
                    }
                } else {
                    TextButton(onClick = onCancel) { Text(stringResource(CoreR.string.common_cancel)) }
                }
            },
        )
        SearchField(filter, { filter = it })
        Text(
            if (route.path.isEmpty()) "/" else "/${route.path}",
            style = OpenCodeTextStyles.footnote,
            color = OpenCodeTheme.colors.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.StartEllipsis,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        Box(Modifier.fillMaxWidth().heightIn(min = 240.dp).weight(1f, fill = false)) {
            when {
                state.isLoading || listing == null && state.currentError == null ->
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                state.currentError != null -> OpenCodeContentUnavailable(
                    symbol = SFSymbol.ExclamationmarkTriangle,
                    title = stringResource(R.string.session_files_phone_unavailable_title),
                    modifier = Modifier.fillMaxSize(),
                    description = stringResource(R.string.session_files_phone_unavailable_message),
                    action = stringResource(R.string.session_files_choose_phone_folder),
                    onAction = onChoosePhoneFolder,
                )
                entries.isEmpty() -> if (filter.isEmpty()) {
                    OpenCodeContentUnavailable(
                        SFSymbol.DocText,
                        stringResource(R.string.session_files_empty_title),
                        Modifier.fillMaxSize(),
                    )
                } else SearchUnavailable(filter)
                else -> LazyColumn(Modifier.fillMaxWidth()) {
                    items(folders, key = { "folder:${it.path}" }) { folder ->
                        PhoneFileRow(
                            entry = folder,
                            onClick = { store.send(PhoneFolderBrowserFeature.Action.DirectoryTapped(folder.path)) },
                            directory = true,
                        )
                    }
                    items(files, key = { "file:${it.path}" }) { file ->
                        PhoneFileRow(
                            entry = file,
                            onClick = { store.send(PhoneFolderBrowserFeature.Action.FileTapped(file.path)) },
                            directory = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PhoneFileRow(
    entry: PhoneFileEntry,
    onClick: () -> Unit,
    directory: Boolean,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OpenCodeIcon(
            if (directory) SFSymbol.Folder else SFSymbol.DocText,
            contentDescription = null,
            size = 22.dp,
            tint = if (directory) OpenCodeTheme.colors.accent else OpenCodeTheme.colors.secondaryText,
        )
        Text(
            entry.displayName,
            style = OpenCodeTextStyles.body,
            color = OpenCodeTheme.colors.text,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (directory) {
            OpenCodeIcon(
                SFSymbol.ChevronRight,
                contentDescription = null,
                size = 16.dp,
                tint = OpenCodeTheme.colors.tertiaryText,
            )
        }
    }
}

private val combiningMarks = Regex("\\p{Mn}+")

private fun folded(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFD).replace(combiningMarks, "").lowercase()
