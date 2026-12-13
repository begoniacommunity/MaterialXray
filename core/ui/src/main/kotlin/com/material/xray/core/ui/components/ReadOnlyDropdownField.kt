package com.material.xray.core.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp

/**
 * A text field that opens a menu instead of a keyboard, for picking one of a fixed set of values.
 *
 * The field never holds its own text. [selectedText] is what it displays, which is deliberately
 * independent of [options]: a stored value can fall outside the set currently offered, and the
 * field still has to render it. The menu's open state is internal, so a caller that needs it to
 * close when the subject changes should wrap this in a `key`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> ReadOnlyDropdownField(
    label: String,
    selectedText: String,
    options: List<DropdownOption<T>>,
    onSelected: (T) -> Unit,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    supportingAction: (@Composable () -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier,
    ) {
        Column {
            OutlinedTextField(
                state = remember(selectedText) { TextFieldState(selectedText) },
                readOnly = true,
                label = { Text(label) },
                supportingText = if (supportingAction == null) supportingText?.let { { Text(it) } } else null,
                trailingIcon = { ExpansionArrow(expanded = expanded, contentDescription = null) },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )
            if (supportingAction != null && supportingText != null) {
                // Keep the action outside menuAnchor, so tapping help does not open the dropdown.
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        supportingText,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    supportingAction()
                }
            }
        }
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            val selectedOptionFocus = selectedOptionFocusModifier()
            options.forEach { option ->
                DropdownMenuItem(
                    text = {
                        if (option.description == null) {
                            Text(option.label)
                        } else {
                            Column(modifier = Modifier.padding(vertical = 8.dp)) {
                                Text(option.label)
                                Text(
                                    option.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelected(option.value)
                    },
                    modifier = if (option.label == selectedText) selectedOptionFocus else Modifier,
                    enabled = option.enabled,
                )
            }
        }
    }
}

/**
 * Focuses the menu option it is applied to as the menu opens, so a remote starts on the current
 * value rather than at the top. Call it inside the menu's content. Touch mode refuses the request,
 * so phones are unaffected.
 */
@Composable
fun selectedOptionFocusModifier(): Modifier {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(focusRequester) { focusRequester.requestFocus() }
    return Modifier.focusRequester(focusRequester)
}

/**
 * One choice offered by a [ReadOnlyDropdownField].
 *
 * @property value what the caller gets back when this choice is picked.
 * @property label the single line shown in the menu.
 * @property description an optional second line explaining the choice.
 */
data class DropdownOption<out T>(
    val value: T,
    val label: String,
    val description: String? = null,
    val enabled: Boolean = true,
)
