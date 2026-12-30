@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.sensorlab.android.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.labCardBrush
import com.sensorlab.android.ui.theme.labHeroBrush
import com.sensorlab.android.ui.theme.labPrimaryBrush
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space

// ---------------------------------------------------------------------------------------------
// Tone helpers
// ---------------------------------------------------------------------------------------------

@Composable
fun toneColor(tone: LabTone): Color {
    val c = LocalLabColors.current
    return when (tone) {
        LabTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
        LabTone.Ok -> c.ok
        LabTone.Warn -> c.warn
        LabTone.Bad -> c.bad
        LabTone.Info -> c.info
        LabTone.Accent -> c.accent
        LabTone.Violet -> c.violet
    }
}

@Composable
fun toneContainer(tone: LabTone): Color = toneColor(tone).copy(alpha = 0.12f)

// ---------------------------------------------------------------------------------------------
// Surfaces
// ---------------------------------------------------------------------------------------------

/**
 * The canonical instrument card: flat surface, hairline border, generous padding.
 * No drop shadows — the research look comes from 1dp hairlines and spacing rhythm.
 */
@Composable
fun LabCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    padding: Dp = Space.l,
    accent: LabTone? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalLabColors.current
    val borderColor = if (accent != null) toneColor(accent).copy(alpha = 0.50f) else c.glassBorder.copy(alpha = 0.55f)
    val base = modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(Radius.card))
        .background(labCardBrush())
        .border(Sizes.hairline, borderColor, RoundedCornerShape(Radius.card))
    Column(
        modifier = if (onClick != null) base.clickable(role = Role.Button) { onClick() } else base,
    ) {
        Column(Modifier.padding(padding), content = content)
    }
}

/** Hero surface with a subtle two stop gradient, used for the live status summary. */
@Composable
fun HeroCard(
    modifier: Modifier = Modifier,
    tone: LabTone = LabTone.Ok,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalLabColors.current
    val accent = toneColor(tone)
    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.hero))
            .background(Brush.linearGradient(listOf(c.heroStart, c.heroEnd)))
            .border(Sizes.hairline, accent.copy(alpha = 0.30f), RoundedCornerShape(Radius.hero)),
    ) {
        Box(
            Modifier
                .matchParentSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(c.heroGlow.copy(alpha = 0.18f), Color.Transparent),
                    ),
                ),
        )
        Column(Modifier.padding(Space.xl)) { content() }
    }
}

// ---------------------------------------------------------------------------------------------
// Headers
// ---------------------------------------------------------------------------------------------

@Composable
fun ScreenIntro(
    title: String,
    subtitle: String? = null,
    icon: LabIcon? = null,
    eyebrow: String? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Box(
                Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(Radius.m))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                LabIcon(icon, tint = MaterialTheme.colorScheme.primary, size = 22.dp)
            }
            Spacer(Modifier.width(Space.m))
        }
        Column(Modifier.weight(1f)) {
            if (eyebrow != null) {
                Text(
                    eyebrow.uppercase(),
                    style = LabType.eyebrow,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(2.dp))
            }
            Text(title, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onBackground)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        if (actions != null) Row(verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

@Composable
fun SectionTitle(
    title: String,
    subtitle: String? = null,
    icon: LabIcon? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            LabIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 16.dp)
            Spacer(Modifier.width(Space.s))
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun LabDivider(label: String? = null) {
    if (label == null) {
        Box(Modifier.fillMaxWidth().height(Sizes.hairline).background(LocalLabColors.current.hairline))
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = Space.xs), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).height(Sizes.hairline).background(LocalLabColors.current.hairline))
            Text(
                label.uppercase(),
                style = LabType.monoLabel,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Space.s),
            )
            Box(Modifier.weight(1f).height(Sizes.hairline).background(LocalLabColors.current.hairline))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Status / live indicators
// ---------------------------------------------------------------------------------------------

@Composable
fun LiveDot(tone: LabTone = LabTone.Ok, pulsing: Boolean = false, size: Dp = 8.dp) {
    val color = toneColor(tone)
    val alpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "livedot")
        val a by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
            label = "alpha",
        )
        a
    } else 1f
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha)),
    )
}

@Composable
fun StatusPill(
    text: String,
    tone: LabTone = LabTone.Neutral,
    icon: LabIcon? = null,
    pulsing: Boolean = false,
    compact: Boolean = false,
) {
    val color = toneColor(tone)
    Row(
        Modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(color.copy(alpha = 0.12f))
            .border(Sizes.hairline, color.copy(alpha = 0.35f), RoundedCornerShape(Radius.pill))
            .padding(horizontal = if (compact) Space.s else Space.m, vertical = if (compact) 3.dp else 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            LabIcon(icon, tint = color, size = 12.dp, strokeWidth = 1.6.dp)
            Spacer(Modifier.width(5.dp))
        } else if (pulsing || tone == LabTone.Ok) {
            LiveDot(tone = tone, pulsing = pulsing, size = 6.dp)
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text,
            style = LabType.monoSmall,
            color = color,
            maxLines = 1,
        )
    }
}

/** Small tone tag used inside dense tables. */
@Composable
fun ToneTag(text: String, tone: LabTone = LabTone.Neutral) {
    val color = toneColor(tone)
    Text(
        text,
        style = LabType.monoMicro,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.xs))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 5.dp, vertical = 2.dp),
        maxLines = 1,
    )
}

// ---------------------------------------------------------------------------------------------
// Selection controls
// ---------------------------------------------------------------------------------------------

@Composable
fun PillChip(
    text: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    leading: LabTone? = null,
    trailingText: String? = null,
) {
    val accent = MaterialTheme.colorScheme.primary
    val bg = when {
        selected -> accent.copy(alpha = 0.16f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    }
    val borderColor = when {
        selected -> accent.copy(alpha = 0.7f)
        else -> LocalLabColors.current.hairline
    }
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        selected -> accent
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        Modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(bg)
            .border(Sizes.hairline, borderColor, RoundedCornerShape(Radius.pill))
            .then(if (onClick != null && enabled) Modifier.clickable(role = Role.Checkbox) { onClick() } else Modifier)
            .padding(horizontal = Space.m, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            LiveDot(tone = leading, size = 6.dp)
            Spacer(Modifier.width(6.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, color = contentColor, maxLines = 1)
        if (trailingText != null) {
            Spacer(Modifier.width(5.dp))
            Text(trailingText, style = LabType.monoMicro, color = contentColor.copy(alpha = 0.7f))
        }
    }
}

/**
 * Custom segmented control (keeps visual language stable, no experimental API).
 *
 * [scrollable] = true 时选项按内容宽度排布并支持横向滚动（页签较多时避免文字被压缩成单字）；
 * 默认 false 保持等分宽度。
 */
@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    scrollable: Boolean = false,
) {
    // Adaptive layout: measure the labels once; if all options fit the available width,
    // render an evenly divided pill bar; otherwise fall back to a horizontally scrollable bar.
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val style = MaterialTheme.typography.labelLarge.copy(
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
    )
    val itemPadding = Space.sm
    val spacing = 2.dp
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
    ) {
        val available = maxWidth - 8.dp
        val labelWidths = options.map { label: String ->
            with(density) {
                measurer.measure(
                    text = androidx.compose.ui.text.AnnotatedString(label),
                    style = style,
                    maxLines = 1,
                ).size.width.toDp()
            }
        }
        val totalWidth = labelWidths.fold(0.dp) { acc, w -> acc + w } +
            itemPadding * 2f * options.size.toFloat() +
            spacing * (options.size - 1).coerceAtLeast(0).toFloat()
        val fits = totalWidth <= available
        if (fits) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.pill))
                    .background(LocalLabColors.current.surfaceAlt.copy(alpha = 0.72f))
                    .border(
                        Sizes.hairline,
                        LocalLabColors.current.glassBorder.copy(alpha = 0.6f),
                        RoundedCornerShape(Radius.pill),
                    )
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                options.forEachIndexed { index, label ->
                    SegmentItem(
                        label = label,
                        selected = index == selectedIndex,
                        enabled = enabled,
                        fill = true,
                        onClick = { onSelect(index) },
                    )
                }
            }
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.pill))
                    .background(LocalLabColors.current.surfaceAlt.copy(alpha = 0.72f))
                    .border(
                        Sizes.hairline,
                        LocalLabColors.current.glassBorder.copy(alpha = 0.6f),
                        RoundedCornerShape(Radius.pill),
                    )
                    .horizontalScroll(rememberScrollState())
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                options.forEachIndexed { index, label ->
                    SegmentItem(
                        label = label,
                        selected = index == selectedIndex,
                        enabled = enabled,
                        onClick = { onSelect(index) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RowScope.SegmentItem(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    fill: Boolean = false,
    onClick: () -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    val bg by animateColorAsState(
        targetValue = if (selected) primary.copy(alpha = 0.16f) else Color.Transparent,
        animationSpec = tween(180),
        label = "seg-bg",
    )
    val fg = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        selected -> primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        Modifier
            .then(if (fill) Modifier.weight(1f, fill = false) else Modifier)
            .clip(RoundedCornerShape(Radius.pill))
            .background(bg)
            .then(
                if (enabled) Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ) else Modifier
            )
            .padding(horizontal = Space.sm, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                letterSpacing = 0.sp,
            ),
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Metrics
// ---------------------------------------------------------------------------------------------

@Composable
fun MetricTile(
    label: String,
    value: String,
    unit: String = "",
    tone: LabTone = LabTone.Neutral,
    hint: String? = null,
    icon: LabIcon? = null,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
) {
    val color = toneColor(tone)
    val tileBg = androidx.compose.ui.graphics.Brush.linearGradient(
        listOf(
            LocalLabColors.current.surfaceAlt,
            LocalLabColors.current.surfaceAlt.copy(alpha = 0.55f),
        ),
    )
    Column(
        modifier
            .clip(RoundedCornerShape(Radius.tile))
            .background(tileBg)
            .border(Sizes.hairline, LocalLabColors.current.glassBorder.copy(alpha = 0.45f), RoundedCornerShape(Radius.tile))
            .padding(horizontal = Space.ml, vertical = Space.m),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                LabIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 12.dp, strokeWidth = 1.5.dp)
                Spacer(Modifier.width(4.dp))
            }
            Text(
                label.uppercase(),
                style = LabType.eyebrow,
                color = LocalLabColors.current.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                style = when {
                    // Long readings (e.g. "-31.535") shrink to the compact mono style instead of
                    // being truncated inside a 3-up metric row.
                    emphasized && value.length > 6 -> LabType.mono
                    emphasized -> LabType.monoLarge
                    else -> LabType.monoBig
                },
                color = if (tone == LabTone.Neutral) MaterialTheme.colorScheme.onSurface else color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (unit.isNotEmpty()) {
                Spacer(Modifier.width(3.dp))
                Text(
                    unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (hint != null) {
            Text(
                hint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun KeyValueRow(
    label: String,
    value: String,
    mono: Boolean = true,
    tone: LabTone = LabTone.Neutral,
    emphasis: Boolean = false,
    valueMaxLines: Int = 2,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = LocalLabColors.current.textTertiary,
            modifier = Modifier.weight(1.0f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(Space.m))
        Text(
            value,
            style = when {
                mono && emphasis -> LabType.mono.copy(fontWeight = FontWeight.SemiBold)
                mono -> LabType.mono
                else -> MaterialTheme.typography.bodyMedium
            },
            color = if (tone == LabTone.Neutral) MaterialTheme.colorScheme.onSurface else toneColor(tone),
            textAlign = TextAlign.End,
            maxLines = valueMaxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1.5f),
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Notices & states
// ---------------------------------------------------------------------------------------------

@Composable
fun InfoNote(
    text: String,
    tone: LabTone = LabTone.Info,
    icon: LabIcon = LabIcon.Info,
    action: (@Composable () -> Unit)? = null,
) {
    val color = toneColor(tone)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.s))
            .background(color.copy(alpha = 0.07f))
            .padding(horizontal = Space.m, vertical = Space.sm),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .width(2.dp)
                .height(16.dp)
                .clip(RoundedCornerShape(Radius.pill))
                .background(color.copy(alpha = 0.8f)),
        )
        Spacer(Modifier.width(Space.s))
        LabIcon(icon, tint = color, size = 14.dp, strokeWidth = 1.6.dp)
        Spacer(Modifier.width(Space.s))
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (action != null) { Spacer(Modifier.width(Space.s)); action() }
    }
}

@Composable
fun EmptyState(
    title: String,
    message: String,
    icon: LabIcon = LabIcon.Info,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = Space.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center,
        ) {
            LabIcon(icon, tint = MaterialTheme.colorScheme.primary, size = 28.dp)
        }
        Spacer(Modifier.height(Space.l))
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(Space.xs))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp),
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(Space.l))
            LabButton(actionLabel, onAction, variant = LabButtonVariant.Primary, icon = LabIcon.Refresh)
        }
    }
}

@Composable
fun LoadingState(text: String = "读取中…") {
    Row(
        Modifier.fillMaxWidth().padding(Space.xl),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(Space.m))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun ErrorState(message: String, onRetry: (() -> Unit)? = null) {
    InfoNote(
        text = message,
        tone = LabTone.Bad,
        icon = LabIcon.Warning,
        action = if (onRetry != null) {
            { IconButtonLab(LabIcon.Refresh, "重试", onRetry, tint = toneColor(LabTone.Bad)) }
        } else null,
    )
}

// ---------------------------------------------------------------------------------------------
// Buttons
// ---------------------------------------------------------------------------------------------

enum class LabButtonVariant { Primary, Secondary, Ghost, Danger }

@Composable
fun LabButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: LabButtonVariant = LabButtonVariant.Primary,
    icon: LabIcon? = null,
    enabled: Boolean = true,
    fill: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val bg = when (variant) {
        LabButtonVariant.Primary -> cs.primary
        LabButtonVariant.Secondary -> cs.surfaceVariant.copy(alpha = 0.7f)
        LabButtonVariant.Ghost -> Color.Transparent
        LabButtonVariant.Danger -> cs.error.copy(alpha = 0.14f)
    }
    val fg = when (variant) {
        LabButtonVariant.Primary -> cs.onPrimary
        LabButtonVariant.Secondary -> cs.onSurface
        LabButtonVariant.Ghost -> cs.primary
        LabButtonVariant.Danger -> cs.error
    }
    val borderColor = when (variant) {
        LabButtonVariant.Secondary -> LocalLabColors.current.hairline
        LabButtonVariant.Danger -> cs.error.copy(alpha = 0.5f)
        else -> Color.Transparent
    }
    val contentAlpha = if (enabled) 1f else 0.4f
    Row(
        modifier
            .then(if (fill) Modifier.fillMaxWidth() else Modifier)
            .height(Sizes.touch)
            .clip(RoundedCornerShape(Radius.pill))
            .then(
                if (variant == LabButtonVariant.Primary) {
                    Modifier.background(labPrimaryBrush())
                } else {
                    Modifier.background(bg.copy(alpha = bg.alpha * contentAlpha))
                },
            )
            .border(
                Sizes.hairline,
                borderColor.copy(alpha = borderColor.alpha * contentAlpha),
                RoundedCornerShape(Radius.pill),
            )
            .then(
                if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick)
                else Modifier
            )
            .padding(horizontal = Space.xxl),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            LabIcon(icon, tint = fg.copy(alpha = contentAlpha), size = 16.dp, strokeWidth = 1.9.dp)
            Spacer(Modifier.width(Space.s))
        }
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            color = fg.copy(alpha = contentAlpha),
            maxLines = 1,
        )
    }
}

@Composable
fun IconButtonLab(
    icon: LabIcon,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color? = null,
    active: Boolean = false,
    size: Dp = 36.dp,
) {
    val color = tint ?: if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(Radius.s))
            .then(
                if (active) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)) else Modifier
            )
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            },
        contentAlignment = Alignment.Center,
    ) {
        LabIcon(icon, tint = color, size = 19.dp, strokeWidth = 1.8.dp)
    }
}

// ---------------------------------------------------------------------------------------------
// Layout helpers
// ---------------------------------------------------------------------------------------------

@Composable
fun StickyActionBar(content: @Composable RowScope.() -> Unit) {
    Column {
        Box(Modifier.fillMaxWidth().height(Sizes.hairline).background(LocalLabColors.current.hairline))
        Row(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = Space.l, vertical = Space.m),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
fun CollapsibleCard(
    title: String,
    subtitle: String? = null,
    icon: LabIcon? = null,
    initiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(initiallyExpanded) }
    LabCard {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                LabIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 16.dp)
                Spacer(Modifier.width(Space.s))
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            LabIcon(
                if (expanded) LabIcon.ChevronDown else LabIcon.ChevronRight,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                size = 16.dp,
            )
        }
        if (expanded) {
            Spacer(Modifier.height(Space.m))
            content()
        }
    }
}

@Composable
fun ProgressBar(
    value: Float,
    tone: LabTone = LabTone.Accent,
    label: String? = null,
    trailing: String? = null,
) {
    val color = toneColor(tone)
    Column(Modifier.fillMaxWidth()) {
        if (label != null || trailing != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(trailing ?: "", style = LabType.monoMicro, color = color)
            }
            Spacer(Modifier.height(4.dp))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(Radius.pill))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(value.coerceIn(0f, 1f))
                    .height(6.dp)
                    .clip(RoundedCornerShape(Radius.pill))
                    .background(color),
            )
        }
    }
}

/** Dense monospaced table used by satellite lists and file listings. */
@Composable
fun DataTable(
    headers: List<String>,
    rows: List<List<String>>,
    weights: List<Float>? = null,
    headerTones: List<LabTone>? = null,
    maxRows: Int = 60,
) {
    val shown = if (maxRows > 0) rows.take(maxRows) else rows
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
            headers.forEachIndexed { i, h ->
                Text(
                    h.uppercase(),
                    style = LabType.eyebrow,
                    color = LocalLabColors.current.textTertiary,
                    modifier = Modifier.weight(weights?.getOrNull(i) ?: 1f),
                    maxLines = 1,
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(Sizes.hairline).background(LocalLabColors.current.hairline))
        shown.forEachIndexed { rowIndex, row ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.xs))
                    .padding(horizontal = Space.xs, vertical = 6.dp)
                    .then(
                        if (rowIndex % 2 == 1) Modifier
                            .background(LocalLabColors.current.surfaceAlt.copy(alpha = 0.55f)) else Modifier
                    ),
            ) {
                row.forEachIndexed { i, cell ->
                    val tone = headerTones?.getOrNull(i) ?: LabTone.Neutral
                    Text(
                        cell,
                        style = LabType.monoSmall,
                        color = if (tone == LabTone.Neutral) LocalLabColors.current.monoText else toneColor(tone),
                        modifier = Modifier.weight(weights?.getOrNull(i) ?: 1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (rows.size > shown.size) {
            Text(
                "… 其余 ${rows.size - shown.size} 行已折叠",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** Toggle row with title + explanation + switch, used for recording options. */
@Composable
fun LabSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
    icon: LabIcon? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            LabIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 16.dp)
            Spacer(Modifier.width(Space.s))
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(Space.m))
        androidx.compose.material3.Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.height(24.dp),
        )
    }
}

/** Compact inline banner used at the very top of a screen for persistent facts. */
@Composable
fun FactStrip(items: List<Pair<LabIcon, String>>) {
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Space.s),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        items.forEach { (icon, text) ->
            Row(
                Modifier
                    .clip(RoundedCornerShape(Radius.xs))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LabIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 11.dp, strokeWidth = 1.6.dp)
                Spacer(Modifier.width(4.dp))
                Text(text, style = LabType.monoMicro, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

/** Text helper for in-card hints, keeps typography consistent. */
@Composable
fun Caption(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Small monospaced numeric with optional unit. */
@Composable
fun MonoText(text: String, tone: LabTone = LabTone.Neutral, big: Boolean = false) {
    Text(
        text,
        style = if (big) LabType.monoBig else LabType.mono,
        color = if (tone == LabTone.Neutral) LocalLabColors.current.monoText else toneColor(tone),
    )
}

/** Placeholder shimmer bar shown while a background probe is running. */
@Composable
fun SkeletonLine(widthFraction: Float = 1f, height: Dp = 12.dp) {
    val transition = rememberInfiniteTransition(label = "skeleton")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.7f,
        animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
        label = "skeleton-alpha",
    )
    Box(
        Modifier
            .fillMaxWidth(widthFraction)
            .height(height)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = alpha)),
    )
}

/** Skeleton block used by loading states of cards. */
@Composable
fun SkeletonCard(lines: Int = 3) {
    LabCard {
        SkeletonLine(0.45f, 14.dp)
        Spacer(Modifier.height(Space.s))
        repeat(lines) {
            SkeletonLine(if (it % 2 == 0) 1f else 0.8f, 10.dp)
            Spacer(Modifier.height(6.dp))
        }
    }
}
