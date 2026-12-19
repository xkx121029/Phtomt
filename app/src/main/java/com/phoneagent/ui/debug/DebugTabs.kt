package com.phoneagent.ui.debug

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.phoneagent.ui.theme.AppRadii
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.DurationFast
import com.phoneagent.ui.theme.EaseOut
import com.phoneagent.ui.theme.appBorderStroke

@Composable
internal fun SegmentedTabs(
    selected: DebugTab,
    onSelect: (DebugTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 六个 Tab 等分宽度在窄屏 / 大字号下会把「时间线」这类三字标签挤断，
    // 改为「最小宽度 + 可横向滚动」的胶囊组：正常屏幕一屏放得下，极端情况下可滑动。
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Sm),
    ) {
        DebugTab.entries.forEach { t ->
            val isSelected = selected == t
            // 选中态跟随底部导航的语言：主色容器胶囊 + 主色文字
            val container by animateColorAsState(
                targetValue = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                animationSpec = tween(DurationFast, easing = EaseOut),
                label = "tab-container",
            )
            val content by animateColorAsState(
                targetValue = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                animationSpec = tween(DurationFast, easing = EaseOut),
                label = "tab-content",
            )
            Surface(
                onClick = { onSelect(t) },
                shape = RoundedCornerShape(AppRadii.Tile),
                color = container,
                border = if (isSelected) null
                else appBorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                modifier = Modifier.widthIn(min = 56.dp),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = AppSpacing.Sm, vertical = AppSpacing.Sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        t.label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = content,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}