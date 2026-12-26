package com.material.xray.feature.configviewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.material.xray.core.model.Protocol
import com.material.xray.core.ui.R
import com.material.xray.core.ui.components.AnimatedOptionContent
import com.material.xray.core.ui.components.AppAlertDialog
import com.material.xray.core.ui.components.ExpansionArrow
import com.material.xray.core.ui.components.FadingOutlinedTextField
import com.material.xray.core.ui.components.MaskOutputTransformation
import com.material.xray.core.ui.components.ScrolledTopAppBar
import com.material.xray.core.ui.components.SettingsFieldSpacing
import com.material.xray.core.ui.components.TooltipIconButton
import com.material.xray.core.ui.components.rememberPinnedTopAppBarScrollBehavior
import com.material.xray.core.ui.components.selectedOptionFocusModifier
import com.material.xray.core.ui.configviewer.JsonToken
import com.material.xray.core.ui.configviewer.JsonTokenKind
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigViewerScreen(
    request: ConfigViewerRequest,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ConfigViewerViewModel = koinViewModel(),
) {
    LaunchedEffect(request) { viewModel.load(request) }

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val guarded by viewModel.guarded.collectAsStateWithLifecycle()
    val saveModePrompt by viewModel.saveModePrompt.collectAsStateWithLifecycle()
    val localServer by viewModel.localServer.collectAsStateWithLifecycle()
    var confirmDelete by remember { mutableStateOf(false) }
    val title = request.title()
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val resources = LocalResources.current
    val copiedMessage = stringResource(R.string.config_viewer_copied)
    val clipboardLabel = stringResource(R.string.config_viewer_clipboard_label)
    val editing = uiState.isEditing()

    // Typing stays inside the composition. Routing every keystroke through a StateFlow makes the
    // text arrive a frame late, which is what makes the cursor jump under fast or predictive input,
    // and it would push the whole JSON document through the flow on every character.
    val jsonSeed = (uiState as? ConfigViewerUiState.JsonEditor)?.initialText
    val paramsSeed = (uiState as? ConfigViewerUiState.ParamsEditor)?.initialSections
    val jsonDraft = remember(jsonSeed) { TextFieldState(jsonSeed.orEmpty()) }
    val paramsDraft = remember(paramsSeed) {
        paramsSeed.orEmpty().flatMap { it.fields }.associate { it.key to TextFieldState(it.value) }
    }
    val onSave = {
        when (uiState) {
            is ConfigViewerUiState.JsonEditor -> viewModel.save(EditDraft.Json(jsonDraft.text.toString()))
            is ConfigViewerUiState.ParamsEditor -> viewModel.save(EditDraft.Params(paramsSeed.orEmpty().withDrafts(paramsDraft)))
            else -> Unit
        }
    }

    // Without this, system back closes the whole viewer and silently throws the edit away, while
    // the toolbar's X only leaves edit mode.
    BackHandler(enabled = editing, onBack = viewModel::cancelEdit)

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, resources, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.events.collect { textRes ->
                Toast.makeText(context, resources.getString(textRes), Toast.LENGTH_SHORT).show()
            }
        }
    }
    val currentOnBack by rememberUpdatedState(onBack)
    LaunchedEffect(viewModel) { viewModel.closed.collect { currentOnBack() } }

    val editorScrollState = rememberTopAppBarState()
    val previewScrollState = rememberTopAppBarState()
    AnimatedContent(
        modifier = modifier,
        targetState = ConfigViewerContent(uiState, jsonDraft, paramsDraft),
        contentKey = { it.state.isEditing() },
        transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(300)) using null },
        label = "configEditor",
    ) { content ->
        val editing = content.state.isEditing()
        val copyable = content.state.copyableText()
        val fixedEditorTopBar = editing
        val scrollBehavior = rememberPinnedTopAppBarScrollBehavior(
            state = if (fixedEditorTopBar) editorScrollState else previewScrollState,
            canScroll = { !fixedEditorTopBar },
        )

        Scaffold(
            modifier = if (fixedEditorTopBar) Modifier else Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            // Keep the bottom inset; previews include it in their scrollable padding so content can
            // pass behind the transparent system navigation bar without hiding the last line.
            contentWindowInsets = WindowInsets.navigationBars,
            topBar = {
                ScrolledTopAppBar(
                    title = title,
                    scrollBehavior = scrollBehavior,
                    showLogo = false,
                    navigationIcon = {
                        TooltipIconButton(tooltip = stringResource(if (editing) R.string.config_viewer_cancel_edit else R.string.config_viewer_back), onClick = if (editing) viewModel::cancelEdit else onBack) {
                            Icon(
                                imageVector = if (editing) Icons.Default.Close else Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(
                                    if (editing) R.string.config_viewer_cancel_edit else R.string.config_viewer_back,
                                ),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    },
                    actions = {
                        if (editing) {
                            TooltipIconButton(tooltip = stringResource(R.string.config_viewer_save), onClick = onSave) {
                                Icon(painterResource(R.drawable.save_24px), contentDescription = stringResource(R.string.config_viewer_save), modifier = Modifier.size(24.dp))
                            }
                        } else {
                            if (copyable != null) {
                                TooltipIconButton(
                                    tooltip = stringResource(R.string.config_viewer_copy),
                                    onClick = {
                                        context.copyToClipboard(clipboardLabel, copyable)
                                        Toast.makeText(context, copiedMessage, Toast.LENGTH_SHORT).show()
                                    },
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.content_copy_24px),
                                        contentDescription = stringResource(R.string.config_viewer_copy),
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                            guarded?.let { isGuarded ->
                                TooltipIconButton(tooltip = stringResource(if (isGuarded) R.string.config_viewer_unguard else R.string.config_viewer_guard), onClick = viewModel::toggleGuard) {
                                    Icon(
                                        painter = painterResource(if (isGuarded) R.drawable.lock_24px else R.drawable.lock_open_24px),
                                        contentDescription = stringResource(
                                            if (isGuarded) R.string.config_viewer_unguard else R.string.config_viewer_guard,
                                        ),
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                            if (localServer) {
                                TooltipIconButton(tooltip = stringResource(R.string.config_viewer_delete_server), onClick = { confirmDelete = true }) {
                                    Icon(painterResource(R.drawable.delete_24px), contentDescription = stringResource(R.string.config_viewer_delete_server), modifier = Modifier.size(24.dp))
                                }
                            }
                            if (content.state.isEditable()) {
                                TooltipIconButton(tooltip = stringResource(R.string.config_viewer_edit), onClick = viewModel::beginEdit) {
                                    Icon(painterResource(R.drawable.edit_24px), contentDescription = stringResource(R.string.config_viewer_edit), modifier = Modifier.size(24.dp))
                                }
                            }
                        }
                    },
                )
            },
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        PaddingValues(
                            start = padding.calculateStartPadding(layoutDirection),
                            top = padding.calculateTopPadding(),
                            end = padding.calculateEndPadding(layoutDirection),
                            bottom = if (editing) padding.calculateBottomPadding() else 0.dp,
                        ),
                    ),
            ) {
                when (val state = content.state) {
                    // Reading a local row or file is quick enough that a spinner would only ever be a
                    // flash of noise between the fade-in and the content.
                    ConfigViewerUiState.Loading -> Unit

                    is ConfigViewerUiState.Message -> Text(
                        text = stringResource(state.textRes),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(32.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    is ConfigViewerUiState.JsonDocument -> JsonDocumentContent(state, padding.calculateBottomPadding(), locked = guarded == true)

                    is ConfigViewerUiState.JsonEditor -> JsonEditorContent(state = state, text = content.jsonDraft)

                    is ConfigViewerUiState.Params -> ParamsList(state, padding.calculateBottomPadding(), locked = guarded == true)

                    is ConfigViewerUiState.ParamsEditor -> ParamsEditorList(
                        state = state,
                        drafts = content.paramsDraft,
                    )
                }
            }
        }
    }

    if (saveModePrompt) {
        SaveModeDialog(
            onDismiss = viewModel::dismissSaveModePrompt,
            onConfirm = viewModel::confirmSave,
        )
    }
    if (confirmDelete) {
        AppAlertDialog(
            icon = { Icon(painterResource(R.drawable.delete_24px), contentDescription = null) },
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.config_viewer_delete_server_title)) },
            text = { Text(stringResource(R.string.config_viewer_delete_server_message, title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        viewModel.deleteServer()
                    },
                ) { Text(stringResource(R.string.config_viewer_delete_server)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

// Keep each outgoing editor's draft alive until its fade completes, even after edit mode ends.
private data class ConfigViewerContent(
    val state: ConfigViewerUiState,
    val jsonDraft: TextFieldState,
    val paramsDraft: Map<EditKey, TextFieldState>,
)

@Composable
private fun ConfigViewerRequest.title(): String = when (this) {
    is ConfigViewerRequest.Server -> name
    ConfigViewerRequest.Running -> stringResource(R.string.home_active_xray_config_title)
}

private fun ConfigViewerUiState.copyableText(): String? = when (this) {
    is ConfigViewerUiState.JsonDocument -> prettyJson
    is ConfigViewerUiState.Params -> rawLink.takeIf { it.isNotBlank() }
    else -> null
}

private fun ConfigViewerUiState.isEditing(): Boolean = this is ConfigViewerUiState.JsonEditor || this is ConfigViewerUiState.ParamsEditor

private fun ConfigViewerUiState.isEditable(): Boolean = this is ConfigViewerUiState.JsonDocument || this is ConfigViewerUiState.Params

@Composable
private fun JsonDocumentContent(state: ConfigViewerUiState.JsonDocument, bottomInset: Dp, locked: Boolean) {
    val colors = rememberJsonSyntaxColors()
    val codeBackground = MaterialTheme.colorScheme.surfaceContainerLow

    // One Text per line inside a lazy list. The generated config runs to a couple of thousand
    // lines, and laying that out as a single paragraph costs enough on the first frame to eat the
    // fade-in animation and to make every selection drag stutter. The trade is that a selection
    // only reaches the lines currently composed; the copy action covers the whole document.
    SelectionContainer {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 24.dp + bottomInset),
        ) {
            item(key = "lockedBanner", contentType = "lockedBanner") {
                AnimatedOptionContent(visible = locked) {
                    LockedConfigBanner()
                    Spacer(modifier = Modifier.height(14.dp))
                }
            }
            if (state.showDisclaimer) {
                item(contentType = "banner") {
                    NoticeBanner(
                        titleRes = R.string.config_viewer_banner_title,
                        bodyRes = R.string.config_viewer_banner_body,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                }
            }
            if (state.overrideActive) {
                item(contentType = "banner") {
                    NoticeBanner(
                        titleRes = R.string.config_viewer_override_banner_title,
                        bodyRes = R.string.config_viewer_override_banner_body,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                }
            }
            item(contentType = "codeEdge") {
                CodeBlockEdge(codeBackground, RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
            }
            items(state.lines, contentType = { "line" }) { tokens ->
                JsonLine(tokens, colors, codeBackground)
            }
            item(contentType = "codeEdge") {
                CodeBlockEdge(codeBackground, RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp))
            }
        }
    }
}

@Composable
private fun JsonEditorContent(
    state: ConfigViewerUiState.JsonEditor,
    text: TextFieldState,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        state.errorRes?.let { EditErrorText(it) }
        FadingOutlinedTextField(
            state = text,
            modifier = Modifier.fillMaxSize(),
            textStyle = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            ),
            isError = state.errorRes != null,
            scrollableContentPadding = PaddingValues(14.dp),
        )
    }
}

@Composable
private fun EditErrorText(@StringRes textRes: Int) {
    Text(
        text = stringResource(textRes),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun JsonLine(tokens: List<JsonToken>, colors: JsonSyntaxColors, background: Color) {
    val line = remember(tokens, colors) {
        buildAnnotatedString {
            tokens.forEach { token ->
                // Indentation is most of the token count. Leaving it on the base colour keeps
                // pointless spans out of the text layout.
                val style = colors.spanOf(token.kind)
                if (style == null) append(token.text) else withStyle(style) { append(token.text) }
            }
        }
    }

    Text(
        text = line,
        modifier = Modifier
            .fillMaxWidth()
            .background(background)
            .padding(horizontal = 12.dp),
        color = colors.plain,
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    )
}

@Composable
private fun CodeBlockEdge(color: Color, shape: RoundedCornerShape) {
    Spacer(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp)
            .background(color, shape),
    )
}

@Composable
private fun NoticeBanner(
    @StringRes titleRes: Int,
    @StringRes bodyRes: Int,
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    icon: @Composable () -> Unit = { Icon(Icons.Default.Info, contentDescription = null) },
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon()
            Column {
                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(bodyRes),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun LockedConfigBanner() {
    NoticeBanner(
        titleRes = R.string.config_viewer_locked_banner_title,
        bodyRes = R.string.config_viewer_save_mode_guard_body,
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        icon = { Icon(painterResource(R.drawable.lock_filled_24px), contentDescription = null) },
    )
}

@Composable
private fun ParamsList(state: ConfigViewerUiState.Params, bottomInset: Dp, locked: Boolean) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 24.dp + bottomInset),
    ) {
        item(key = "lockedBanner", contentType = "lockedBanner") {
            AnimatedOptionContent(visible = locked) {
                LockedConfigBanner()
                Spacer(modifier = Modifier.height(14.dp))
            }
        }
        itemsIndexed(state.sections, contentType = { _, _ -> "section" }) { index, section ->
            Column {
                if (index > 0) Spacer(modifier = Modifier.height(14.dp))
                ParamSectionCard(section)
            }
        }
        if (state.rawLink.isNotBlank()) {
            item(contentType = "rawLink") {
                Column {
                    if (state.sections.isNotEmpty()) Spacer(modifier = Modifier.height(14.dp))
                    RawLinkCard(state.rawLink, stale = state.edited)
                }
            }
        }
    }
}

@Composable
private fun ParamsEditorList(
    state: ConfigViewerUiState.ParamsEditor,
    drafts: Map<EditKey, TextFieldState>,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        contentPadding = PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        state.errorRes?.let { errorRes ->
            item(contentType = "error") { EditErrorText(errorRes) }
        }
        items(state.initialSections, key = { it.titleRes }, contentType = { "editSection" }) { section ->
            EditSectionCard(section, drafts)
        }
    }
}

private fun List<EditSection>.withDrafts(drafts: Map<EditKey, TextFieldState>): List<EditSection> = map { section ->
    section.copy(fields = section.fields.map { it.copy(value = drafts.getValue(it.key).text.toString()) })
}

@Composable
private fun EditSectionCard(section: EditSection, drafts: Map<EditKey, TextFieldState>) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(SettingsFieldSpacing),
        ) {
            Text(
                text = stringResource(section.titleRes),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            section.fields.forEach { field ->
                key(field.key) {
                    if (field.key == EditKey.SecurityCertificatePin) {
                        TlsCertificateField(drafts)
                    } else if (field.key == EditKey.Protocol) {
                        ProtocolDropdown(field, drafts.getValue(field.key))
                    } else {
                        EditFieldItem(field, drafts.getValue(field.key))
                    }
                }
            }
        }
    }
}

@Composable
private fun EditFieldItem(field: EditField, draft: TextFieldState) {
    var revealed by rememberSaveable(field.key) { mutableStateOf(false) }
    val masked = field.isSecret && !revealed

    FadingOutlinedTextField(
        state = draft,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(field.label.resolve()) },
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(
            keyboardType = if (field.key == EditKey.Port) KeyboardType.Number else KeyboardType.Text,
        ),
        outputTransformation = if (masked) MaskOutputTransformation else null,
        trailingIcon = if (!field.isSecret) {
            null
        } else {
            {
                TooltipIconButton(tooltip = stringResource(if (revealed) R.string.config_viewer_hide_secret else R.string.config_viewer_reveal_secret), onClick = { revealed = !revealed }) {
                    Icon(
                        painter = painterResource(if (revealed) R.drawable.visibility_off_24px else R.drawable.visibility_24px),
                        contentDescription = stringResource(
                            if (revealed) R.string.config_viewer_hide_secret else R.string.config_viewer_reveal_secret,
                        ),
                    )
                }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProtocolDropdown(field: EditField, draft: TextFieldState) {
    var expanded by remember { mutableStateOf(false) }
    val value = draft.text.toString()
    val selected = Protocol.entries.find { it.name == value }
    val selectedText = selected?.displayName ?: value

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            state = remember(selectedText) { TextFieldState(selectedText) },
            readOnly = true,
            label = { Text(field.label.resolve()) },
            trailingIcon = { ExpansionArrow(expanded = expanded, contentDescription = null) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val selectedOptionFocus = selectedOptionFocusModifier()
            Protocol.entries.forEach { protocol ->
                DropdownMenuItem(
                    text = { Text(protocol.displayName) },
                    modifier = if (protocol == selected) selectedOptionFocus else Modifier,
                    onClick = {
                        draft.setTextAndPlaceCursorAtEnd(protocol.name)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SaveModeDialog(onDismiss: () -> Unit, onConfirm: (ServerSaveMode) -> Unit) {
    var selected by rememberSaveable { mutableStateOf(ServerSaveMode.KEEP) }

    AppAlertDialog(
        icon = { Icon(painterResource(R.drawable.save_24px), contentDescription = null) },
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.config_viewer_save_mode_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SaveModeOption(
                    selected = selected == ServerSaveMode.KEEP,
                    titleRes = R.string.config_viewer_save_mode_keep,
                    bodyRes = R.string.config_viewer_save_mode_keep_body,
                    onSelect = { selected = ServerSaveMode.KEEP },
                )
                SaveModeOption(
                    selected = selected == ServerSaveMode.DISABLE_AUTO_UPDATE,
                    titleRes = R.string.config_viewer_save_mode_disable_autoupdate,
                    bodyRes = R.string.config_viewer_save_mode_disable_autoupdate_body,
                    onSelect = { selected = ServerSaveMode.DISABLE_AUTO_UPDATE },
                )
                SaveModeOption(
                    selected = selected == ServerSaveMode.GUARD,
                    titleRes = R.string.config_viewer_save_mode_guard,
                    bodyRes = R.string.config_viewer_save_mode_guard_body,
                    onSelect = { selected = ServerSaveMode.GUARD },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) {
                Text(stringResource(R.string.config_viewer_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.config_viewer_cancel_edit))
            }
        },
    )
}

@Composable
private fun SaveModeOption(
    selected: Boolean,
    @StringRes titleRes: Int,
    @StringRes bodyRes: Int,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column {
            Text(text = stringResource(titleRes), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = stringResource(bodyRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ParamSectionCard(section: ParamSection) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(section.titleRes),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            section.rows.forEach { row -> ParamRowItem(row) }
        }
    }
}

@Composable
private fun ParamRowItem(row: ParamRow) {
    var revealed by rememberSaveable(row.label, row.value) { mutableStateOf(false) }
    val showValue = !row.isSecret || revealed

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = row.label.resolve(),
            modifier = Modifier.width(112.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer(modifier = Modifier.weight(1f)) {
            Text(
                text = if (showValue) row.value else MASKED_VALUE,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (row.isSecret) {
            TooltipIconButton(tooltip = stringResource(if (revealed) R.string.config_viewer_hide_secret else R.string.config_viewer_reveal_secret), onClick = { revealed = !revealed }, modifier = Modifier.size(36.dp)) {
                Icon(
                    painter = painterResource(if (revealed) R.drawable.visibility_off_24px else R.drawable.visibility_24px),
                    contentDescription = stringResource(
                        if (revealed) R.string.config_viewer_hide_secret else R.string.config_viewer_reveal_secret,
                    ),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ParamLabel.resolve(): String = when (this) {
    is ParamLabel.Resource -> stringResource(id)
    is ParamLabel.Key -> text
}

@Composable
private fun RawLinkCard(rawLink: String, stale: Boolean) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.config_viewer_section_raw_link),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            if (stale) {
                Text(
                    text = stringResource(R.string.config_viewer_raw_link_stale),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SelectionContainer {
                Text(
                    text = rawLink,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

/**
 * Fixed palettes rather than theme colours. The app uses Android dynamic colour on API 31+, and a
 * monochrome wallpaper palette would collapse keys, strings and numbers into a single hue.
 */
@Composable
private fun rememberJsonSyntaxColors(): JsonSyntaxColors {
    val dark = isSystemInDarkTheme()
    return remember(dark) { if (dark) DarkJsonSyntaxColors else LightJsonSyntaxColors }
}

private data class JsonSyntaxColors(
    val key: Color,
    val stringValue: Color,
    val number: Color,
    val literal: Color,
    val punctuation: Color,
    val plain: Color,
) {
    private val spans = mapOf(
        JsonTokenKind.Key to SpanStyle(color = key),
        JsonTokenKind.StringValue to SpanStyle(color = stringValue),
        JsonTokenKind.Number to SpanStyle(color = number),
        JsonTokenKind.Literal to SpanStyle(color = literal),
        JsonTokenKind.Punctuation to SpanStyle(color = punctuation),
    )

    /** Null for tokens already covered by the base text colour. */
    fun spanOf(kind: JsonTokenKind): SpanStyle? = spans[kind]
}

private val LightJsonSyntaxColors = JsonSyntaxColors(
    key = Color(0xFF0B57D0),
    stringValue = Color(0xFF1B7F3B),
    number = Color(0xFFA6412A),
    literal = Color(0xFF7A3E9D),
    punctuation = Color(0xFF6B6B6B),
    plain = Color(0xFF1F1F1F),
)

private val DarkJsonSyntaxColors = JsonSyntaxColors(
    key = Color(0xFF8AB4F8),
    stringValue = Color(0xFF7EC699),
    number = Color(0xFFE8A87C),
    literal = Color(0xFFC792EA),
    punctuation = Color(0xFF9AA0A6),
    plain = Color(0xFFE3E3E3),
)

private fun Context.copyToClipboard(label: String, text: String) {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}

private const val MASKED_VALUE = "••••••••"
