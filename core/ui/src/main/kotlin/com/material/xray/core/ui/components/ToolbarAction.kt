package com.material.xray.core.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

data class ToolbarAction(
    val id: String,
    @param:DrawableRes val icon: Int,
    val label: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit = {},
    val menu: (@Composable ColumnScope.(dismiss: () -> Unit) -> Unit)? = null,
)

/** Keep empty slots as null; each slot transitions only when its visible symbol changes. */
@Composable
fun AnimatedToolbarActions(actions: List<ToolbarAction?>, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        actions.forEachIndexed { index, action ->
            AnimatedToolbarActionSlot(index = index, action = action)
        }
    }
}

@Composable
private fun AnimatedToolbarActionSlot(index: Int, action: ToolbarAction?) {
    val current by rememberUpdatedState(action)
    var lastAction by remember { mutableStateOf(action) }
    if (action != null) lastAction = action
    var menuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(action?.id) { menuExpanded = false }

    val slotAlpha = animateFloatAsState(
        targetValue = if (action != null) 1f else 0f,
        animationSpec = tween(TOOLBAR_FADE_MS),
        label = "toolbarActionAlpha$index",
    )
    val displayed = action ?: lastAction
    val normalContentColor = LocalContentColor.current

    Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        if (displayed != null) {
            val visible = action != null
            val slotModifier = Modifier
                .graphicsLayer { alpha = slotAlpha.value }
                .focusProperties { canFocus = visible }
                .then(if (visible) Modifier else Modifier.clearAndSetSemantics {})
            TooltipIconButton(
                tooltip = displayed.label,
                enabled = visible && displayed.enabled,
                modifier = slotModifier,
                onClick = {
                    current?.let { latest ->
                        if (latest.menu != null) menuExpanded = true else latest.onClick()
                    }
                },
            ) {
                val iconTint = if (visible) LocalContentColor.current else normalContentColor
                AnimatedContent(
                    targetState = displayed,
                    contentKey = { it.icon },
                    transitionSpec = { fadeIn(tween(TOOLBAR_FADE_MS)) togetherWith fadeOut(tween(TOOLBAR_FADE_MS)) using null },
                    contentAlignment = Alignment.Center,
                    label = "toolbarActionIcon$index",
                ) { shown ->
                    Icon(
                        painter = painterResource(shown.icon),
                        contentDescription = if (visible) shown.label else null,
                        tint = iconTint,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
        action?.menu?.let { menu ->
            AnimatedDropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                menu { menuExpanded = false }
            }
        }
    }
}

private const val TOOLBAR_FADE_MS = 220
