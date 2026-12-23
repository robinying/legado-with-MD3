package io.legado.app.ui.book.source.manage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.ui.widget.components.importComponents.BaseImportUiState
import io.legado.app.ui.widget.components.importComponents.BatchImportDialog
import io.legado.app.ui.widget.components.importComponents.ImportStatus
import io.legado.app.ui.widget.components.settingItem.SettingItem
import io.legado.app.ui.widget.components.settingItem.SwitchSettingItem
import io.legado.app.utils.toastOnUi
import org.koin.androidx.compose.koinViewModel

/**
 * 透明导入宿主（[io.legado.app.ui.association.OnLineImportActivity]）直接承载的书源批量导入弹窗。
 * 与 `RssSourceImportDialog` 对齐：不再跳回 `MainActivity` 压栈，避免打断订阅源 WebView 等底层页面状态。
 */
@Composable
internal fun BookSourceImportDialog(
    source: String,
    onClose: () -> Unit,
    viewModel: BookSourceViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val close by rememberUpdatedState(onClose)
    var showCustomGroup by remember { mutableStateOf(false) }

    LaunchedEffect(viewModel, source) {
        viewModel.onIntent(BookSourceIntent.Import(source))
    }

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                BookSourceEffect.ImportFinished -> close()
                is BookSourceEffect.ShowSnackbar -> context.toastOnUi(effect.message)
                else -> Unit
            }
        }
    }

    val importSuccess = state.importState as? BaseImportUiState.Success

    BatchImportDialog(
        title = stringResource(R.string.import_book_source),
        importState = state.importState,
        onDismissRequest = {
            viewModel.onIntent(BookSourceIntent.CancelImport)
            close()
        },
        onConfirm = { viewModel.onIntent(BookSourceIntent.SaveImportedSources) },
        onToggleItem = { viewModel.onIntent(BookSourceIntent.ToggleImportItem(it)) },
        onToggleAll = { viewModel.onIntent(BookSourceIntent.ToggleImportAll(it)) },
        onUpdateItem = { index, bookSource ->
            viewModel.onIntent(BookSourceIntent.UpdateImportItem(index, bookSource))
        },
        configContent = {
            SwitchSettingItem(
                title = stringResource(R.string.keep_original_name),
                checked = importSuccess?.keepOriginalName == true,
                onCheckedChange = { viewModel.onIntent(BookSourceIntent.SetImportKeepName(it)) },
            )
            SwitchSettingItem(
                title = stringResource(R.string.keep_group),
                checked = importSuccess?.keepOriginalGroup == true,
                onCheckedChange = { viewModel.onIntent(BookSourceIntent.SetImportKeepGroup(it)) },
            )
            SwitchSettingItem(
                title = stringResource(R.string.keep_enable),
                checked = importSuccess?.keepOriginalEnable == true,
                onCheckedChange = { viewModel.onIntent(BookSourceIntent.SetImportKeepEnable(it)) },
            )
            SettingItem(
                title = stringResource(R.string.diy_source_group),
                option = importSuccess?.customGroup?.takeIf { it.isNotBlank() },
                onClick = { showCustomGroup = true },
            )
            SettingItem(
                title = stringResource(R.string.select_new_source),
                onClick = { viewModel.onIntent(BookSourceIntent.SelectImportStatus(ImportStatus.New)) },
            )
            SettingItem(
                title = stringResource(R.string.select_update_source),
                onClick = {
                    viewModel.onIntent(BookSourceIntent.SelectImportStatus(ImportStatus.Update))
                },
            )
        },
        itemTitle = { it.bookSourceName },
        itemSubtitle = { it.bookSourceUrl },
    )

    BookSourceImportGroupDialog(
        show = showCustomGroup,
        initialGroup = importSuccess?.customGroup.orEmpty(),
        initialAdd = importSuccess?.isAddGroup == true,
        groups = state.groups,
        onDismissRequest = { showCustomGroup = false },
        onConfirm = { group, add ->
            showCustomGroup = false
            viewModel.onIntent(BookSourceIntent.SetImportCustomGroup(group, add))
        },
    )
}
