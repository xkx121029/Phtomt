package com.phoneagent.ui.agent

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.phoneagent.domain.model.AgentState
import com.phoneagent.ui.components.PressableScale
import com.phoneagent.ui.components.StatusPill
import com.phoneagent.ui.components.rememberHapticClick
import com.phoneagent.ui.theme.AppSpacing
import com.phoneagent.ui.theme.AppTheme
import com.phoneagent.ui.theme.DurationPulse
import com.phoneagent.ui.theme.EaseInOut
import com.phoneagent.ui.theme.appBorder
import com.phoneagent.ui.theme.motionSettings
import kotlinx.coroutines.delay

/** 用时人话化：小于 1 分钟只报秒，超过则报分秒 */
private fun formatElapsed(ms: Long): String {
    val totalSec = ms / 1000
    return if (totalSec < 60) {
        "${totalSec} 秒"
    } else {
        "${totalSec / 60}:${"%02d".format(totalSec % 60)}"
    }
}

/**
 * 运行状态条：相位灯 + 步数 / 阶段 + 用时 + 把握。
 *
 * 它是**运行状态的唯一口径**（步数 / 相位 / 用时只在这里报一次），
 * 任务流里的实时行只负责"AI 此刻在说什么"，两边不再逐字重复。
 *
 * 这里**不放停止键**：停止是输入行上的唯一出口（手指本来就在输入框上）。
 * 同一张卡里再挂一个「停止」，等于同一个动作两个入口，还容易只改到其中一处。
 * 需要协助时整条切成 errorContainer 配色；不再另设「去回复」按钮。
 */
@Composable
internal fun AgentRunStatusStrip(
    state: AgentState,
    plannedSteps: Int,
    confidence: Double?,
    needsUser: Boolean,
    previewVisible: Boolean,
    onTogglePreview: () -> Unit,
    /** 暂停 / 继续（运行中才有意义）：引擎在下一轮开头挂起，不消耗步数 */
    paused: Boolean = false,
    onTogglePause: () -> Unit = {},
    /** 规划期：状态条照常出现，只说明"正在规划" */
    planning: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val reduceMotion = motionSettings().reduceMotion

    // 用时以引擎的 startedAtMillis 为基准计算，而不是本地从零计数：
    // 重组 / 离开页面再回来不会把计时清零重走。运行中每秒 tick 刷新；
    // 非 running 时按同式算出最终用时（没有起点则记 0）
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.isRunning, state.startedAtMillis) {
        if (state.isRunning) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1000)
            }
        } else {
            nowMs = System.currentTimeMillis()
        }
    }
    val elapsedMs = if (state.startedAtMillis > 0L) {
        (nowMs - state.startedAtMillis).coerceAtLeast(0L)
    } else {
        0L
    }

    val container = if (needsUser) colors.errorContainer else colors.surfaceRaised
    val onContainer = if (needsUser) colors.onErrorContainer else colors.onSurfaceRaised

    val dotColor = when {
        needsUser -> colors.error
        planning -> colors.brand
        state.phase == AgentState.Phase.OBSERVING -> colors.accentCool
        state.phase == AgentState.Phase.THINKING || state.phase == AgentState.Phase.ACTING -> colors.brand
        state.phase == AgentState.Phase.ERROR -> colors.error
        else -> colors.railIdle
    }
    val dotAlpha = if (reduceMotion || (!state.isRunning && !planning)) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "strip-pulse")
        val animated by transition.animateFloat(
            initialValue = 0.3f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(DurationPulse, easing = EaseInOut),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "strip-pulse-alpha",
        )
        animated
    }

    val total = maxOf(plannedSteps, state.stepCount)
    val stepText = when {
        // 规划期执行还没开始：agent 的相位仍是 IDLE，直接照搬会显示"空闲"，改为明说在规划
        planning -> "AI 正在规划任务"
        // 漫游没有总步数：「共 N 步」会误导用户以为跑完就停，改报已产出回合数
        state.roaming -> "漫游中 · 已产出 ${state.roamTurns} 轮 · 第 ${state.stepCount} 步 · ${agentPhaseWord(state.phase)}"
        total > 0 -> "第 ${state.stepCount.coerceAtMost(total)} 步 / 共 $total 步 · ${agentPhaseWord(state.phase)}"
        else -> agentPhaseWord(state.phase)
    }
    // 重试提示优先于常规步数文案：任务并没有「停住」，只是在等下一次重试，
    // 不说明的话用户看到的就是进度条不动
    val headline = state.retryingNote.takeIf { it.isNotBlank() } ?: stepText

    Column(
        modifier = modifier
            .fillMaxWidth()
            // 外层留白只负责"离玻璃板边缘多远"：玻璃板自己已经退到屏幕里一段，
            // 这里补上那段距离，状态条在屏幕上仍在原来的位置。
            // 只留上缘：下缘让给输入区自己的上留白，否则两段留白叠成 20dp 的断层
            .padding(start = AgentGlassInnerPad, end = AgentGlassInnerPad, top = AppSpacing.Sm)
            .clip(RoundedCornerShape(AppTheme.metrics.itemRadius))
            .background(container)
            // 中性态靠一圈发丝线定边界；切到 errorContainer 后底色自己就划出了边界，
            // 再套一圈灰绿描边只会让这块警示面显得脏
            .then(
                if (needsUser) {
                    Modifier
                } else {
                    Modifier.appBorder(1.dp, colors.outlineSoft, RoundedCornerShape(AppTheme.metrics.itemRadius))
                },
            )
            .padding(horizontal = AppSpacing.Lg, vertical = AppSpacing.Md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor.copy(alpha = dotAlpha)),
            )
            Spacer(Modifier.width(AppSpacing.Sm))
            Text(
                text = headline,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = if (needsUser) colors.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                // 重试说明可能较长（含原因与秒数），允许折行，避免被省略号截断成看不懂的半句
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.isRunning) {
                Text(
                    text = "用时 ${formatElapsed(elapsedMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = onContainer,
                )
            }
        }

        Spacer(Modifier.height(AppSpacing.Sm))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.Md),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (confidence != null) {
                StatusPill(
                    text = "把握 ${(confidence * 100).toInt()}%",
                    color = confidenceColor(confidence),
                )
            }
            Spacer(Modifier.weight(1f))
            // 画面与暂停都收成安静文字链：状态卡只报告状态，
            // 主操作（停止 / 取消规划）统一留在输入行，不再这里重复一遍。
            QuietLink(
                text = if (previewVisible) "收起画面" else "看画面",
                onClick = onTogglePreview,
            )
            if (state.isRunning && !planning) {
                QuietLink(
                    text = if (paused) "继续" else "暂停",
                    onClick = onTogglePause,
                )
            }
        }
    }
}

/** 状态条里的安静入口：纯文字，无边框无底色，受按时只做轻微回弹 */
@Composable
private fun QuietLink(text: String, onClick: () -> Unit) {
    val buzz = rememberHapticClick()
    PressableScale(
        onPress = buzz,
        onClick = onClick,
        modifier = Modifier.padding(vertical = 8.dp, horizontal = AppSpacing.Xs),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = AppTheme.colors.onSurfaceRaised,
        )
    }
}