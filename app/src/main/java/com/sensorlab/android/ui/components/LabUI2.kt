@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.sensorlab.android.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sensorlab.android.ui.icons.LabIcon
import com.sensorlab.android.ui.theme.LabTone
import com.sensorlab.android.ui.theme.LabType
import com.sensorlab.android.ui.theme.LocalLabColors
import com.sensorlab.android.ui.theme.Radius
import com.sensorlab.android.ui.theme.Sizes
import com.sensorlab.android.ui.theme.Space
import com.sensorlab.android.ui.theme.labHeroBrush
import com.sensorlab.android.ui.theme.labPrimaryBrush

/**
 * UI V2 "Aurora" component set (additive to [LabComponents]).
 *
 * The V2 components encode the commercial layout language: one idea per card, big numbers
 * first, at most one supporting line, long explanations moved into bottom sheets.
 */

/** Solid app background shared with standalone screens. */
@Composable
fun AuroraBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), content = content)
}

/** Surface-depth card used inside V2 screens (no nested LabCard inside). */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    padding: Dp = Space.xl,
    radius: Dp = Radius.card,
    onClick: (() -> Unit)? = null,
    accent: LabTone? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalLabColors.current
    val border = accent?.let { toneColor(it).copy(alpha = 0.5f) } ?: c.glassBorder.copy(alpha = 0.55f)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.985f else 1f, tween(120), label = "glass-scale")
    Column(
        modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(radius))
            .background(MaterialTheme.colorScheme.surface)
            .border(Sizes.hairline, border, RoundedCornerShape(radius))
            .then(
                if (onClick != null) Modifier.clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ) else Modifier
            )
            .padding(padding),
        content = content,
    )
}

/** Section header: title + optional trailing text action. */
@Composable
fun SectionHeader(
    title: String,
    subtitle: String? = null,
    icon: LabIcon? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            LabIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f), size = 15.dp, strokeWidth = 1.7.dp)
            Spacer(Modifier.width(Space.s))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            Text(
                actionLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(Radius.pill))
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = Space.m, vertical = Space.xs),
            )
        }
    }
}

/**
 * Hero surface: eyebrow + one decisive headline + big-number slot + actions.
 * Long explanations must not be placed here; use [InfoLine] below the hero instead.
 */
@Composable
fun HeroPanel(
    eyebrow: String,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    status: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.hero))
            .background(MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.fillMaxWidth().padding(Space.xl)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    eyebrow.uppercase(),
                    style = LabType.eyebrow,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (status != null) status()
            }
            Spacer(Modifier.height(Space.s))
            Text(
                title,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Spacer(Modifier.height(Space.xxs))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (content != null) {
                Spacer(Modifier.height(Space.l))
                content()
            }
            if (actions != null) {
                Spacer(Modifier.height(Space.l))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
        }
    }
}

/** Circular progress ring with a centered display value. */
@Composable
fun StatRing(
    progress: Float,
    centerValue: String,
    modifier: Modifier = Modifier,
    centerLabel: String? = null,
    tone: LabTone = LabTone.Ok,
    size: Dp = Sizes.ringMedium,
    strokeWidth: Dp = 7.dp,
    trackAlpha: Float = 0.16f,
) {
    val color = toneColor(tone)
    val animated by animateFloatAsState(progress.coerceIn(0f, 1f), tween(600), label = "ring")
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val strokePx = strokeWidth.toPx()
            val inset = strokePx / 2f + 1f
            val arcSize = Size(this.size.width - inset * 2, this.size.height - inset * 2)
            drawArc(
                color = color.copy(alpha = trackAlpha),
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            if (animated > 0.001f) {
                drawArc(
                    brush = Brush.sweepGradient(listOf(color.copy(alpha = 0.55f), color)),
                    startAngle = -90f,
                    sweepAngle = 360f * animated,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(centerValue, style = LabType.monoLarge, color = MaterialTheme.colorScheme.onSurface)
            if (centerLabel != null) {
                Text(centerLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Big-number stat with an optional inline sparkline (the primary V2 data unit). */
@Composable
fun DisplayStat(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    unit: String? = null,
    tone: LabTone = LabTone.Neutral,
    hint: String? = null,
    spark: List<Float>? = null,
    sparkTone: LabTone = tone,
) {
    Column(modifier) {
        Text(
            label.uppercase(),
            style = LabType.eyebrow,
            color = LocalLabColors.current.textTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                style = MaterialTheme.typography.displaySmall,
                color = if (tone == LabTone.Neutral) MaterialTheme.colorScheme.onSurface else toneColor(tone),
                maxLines = 1,
            )
            if (unit != null) {
                Spacer(Modifier.width(3.dp))
                Text(
                    unit,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 5.dp),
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
        if (spark != null && spark.size > 1) {
            Spacer(Modifier.height(Space.s))
            MiniSparkline(values = spark, tone = sparkTone, modifier = Modifier.height(30.dp))
        }
    }
}

/** Compact action entry: icon tile + title + optional one-line caption. */
@Composable
fun ActionTile(
    icon: LabIcon,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    caption: String? = null,
    tone: LabTone = LabTone.Accent,
    enabled: Boolean = true,
) {
    val color = toneColor(tone)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(120), label = "action-scale")
    Column(
        modifier
            .scale(scale)
            .clip(RoundedCornerShape(Radius.tile))
            .background(LocalLabColors.current.surfaceAlt)
            .border(Sizes.hairline, LocalLabColors.current.glassBorder.copy(alpha = 0.5f), RoundedCornerShape(Radius.tile))
            .then(
                if (enabled) Modifier.clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ) else Modifier
            )
            .padding(Space.l),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(Radius.s))
                    .background(color.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                LabIcon(
                    icon,
                    tint = color.copy(alpha = if (enabled) 1f else 0.4f),
                    size = 20.dp,
                    strokeWidth = 1.8.dp,
                )
            }
            Spacer(Modifier.weight(1f))
            LabIcon(LabIcon.ChevronRight, tint = LocalLabColors.current.textTertiary, size = 16.dp)
        }
        Spacer(Modifier.height(Space.m))
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (caption != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                caption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Small area sparkline without axes: one glance trend, no chart chrome. */
@Composable
fun MiniSparkline(
    values: List<Float>,
    modifier: Modifier = Modifier,
    tone: LabTone = LabTone.Ok,
    lineWidth: Dp = 1.6.dp,
    showFill: Boolean = true,
) {
    val color = toneColor(tone)
    Canvas(modifier.fillMaxWidth()) {
        if (values.size < 2) return@Canvas
        val minV = values.min()
        val maxV = values.max()
        val span = (maxV - minV).takeIf { it > 1e-9f } ?: 1f
        val w = size.width
        val h = size.height
        val pad = lineWidth.toPx() / 2f + 1f
        val usable = (h - pad * 2).coerceAtLeast(1f)
        fun x(i: Int) = w * i / (values.size - 1).toFloat()
        fun y(v: Float) = pad + usable * (1f - (v - minV) / span)
        val path = Path()
        path.moveTo(x(0), y(values[0]))
        for (i in 1 until values.size) path.lineTo(x(i), y(values[i]))
        if (showFill) {
            val fill = Path().apply {
                addPath(path)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(
                fill,
                Brush.verticalGradient(
                    listOf(color.copy(alpha = 0.22f), color.copy(alpha = 0f)),
                    startY = 0f,
                    endY = h,
                ),
            )
        }
        drawPath(
            path,
            Brush.horizontalGradient(listOf(color.copy(alpha = 0.7f), color)),
            style = Stroke(width = lineWidth.toPx(), cap = StrokeCap.Round),
        )
    }
}

/** One-line informational hint; long detail is shown in a bottom sheet on tap. */
@Composable
fun InfoLine(
    text: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    detailTitle: String = "详细说明",
    tone: LabTone = LabTone.Info,
    icon: LabIcon = LabIcon.Info,
) {
    val color = toneColor(tone)
    var sheetOpen by remember { mutableStateOf(false) }
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.s))
            .background(color.copy(alpha = 0.08f))
            .then(
                if (detail != null) Modifier.clickable(role = Role.Button) { sheetOpen = true } else Modifier
            )
            .padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LabIcon(icon, tint = color, size = 15.dp, strokeWidth = 1.7.dp)
        Spacer(Modifier.width(Space.s))
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (detail == null) 2 else 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (detail != null) {
            Spacer(Modifier.width(Space.xs))
            LabIcon(LabIcon.ChevronRight, tint = color, size = 14.dp)
        }
    }
    if (sheetOpen && detail != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { sheetOpen = false },
            sheetState = sheetState,
            containerColor = LocalLabColors.current.surfaceHigh,
            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = Space.xl, vertical = Space.l)) {
                Text(detailTitle, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(Space.m))
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Space.xxl))
            }
        }
    }
}

/** Small semantic tag. Keep at most two per card. */
@Composable
fun TagChip(
    text: String,
    tone: LabTone = LabTone.Neutral,
    modifier: Modifier = Modifier,
) {
    val color = toneColor(tone)
    Row(
        modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(color.copy(alpha = 0.12f))
            .border(Sizes.hairline, color.copy(alpha = 0.28f), RoundedCornerShape(Radius.pill))
            .padding(horizontal = Space.m, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
) {
        Box(Modifier.size(5.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}

/** Row of [TagChip]s that wraps on narrow screens. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ChipRow(items: List<Pair<String, LabTone>>, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Space.s),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        items.forEach { (text, tone) -> TagChip(text, tone) }
    }
}

/** Equal-width row helper for stat grids. */
@Composable
fun MetricRow(
    items: List<@Composable (Modifier) -> Unit>,
    modifier: Modifier = Modifier,
    spacing: Dp = Space.s,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing)) {
        items.forEach { item ->
            Box(Modifier.weight(1f)) { item(Modifier.fillMaxWidth()) }
        }
    }
}

/** Delta badge used by trend cards, e.g. "INFO ↑ 2.3". */
@Composable
fun TrendBadge(text: String, tone: LabTone, modifier: Modifier = Modifier) {
    val color = toneColor(tone)
    Text(
        text,
        style = LabType.monoMicro,
        color = color,
        modifier = modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = Space.s, vertical = 3.dp),
        maxLines = 1,
    )
}

/** Thin divider that respects the V2 spacing rhythm. */
@Composable
fun GlassDivider(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(Sizes.hairline)
            .background(LocalLabColors.current.hairline.copy(alpha = 0.6f)),
    )
}

/** Simple pill button used inside hero actions (primary gradient or ghost). */
@Composable
fun PillAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    icon: LabIcon? = null,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(120), label = "pill-scale")
    val fg = if (primary) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Row(
        modifier
            .scale(scale)
            .clip(RoundedCornerShape(Radius.pill))
            .then(
                if (primary) Modifier.background(labPrimaryBrush())
                else Modifier
                    .background(LocalLabColors.current.surfaceHigh.copy(alpha = 0.55f))
                    .border(Sizes.hairline, LocalLabColors.current.glassBorder, RoundedCornerShape(Radius.pill))
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = Space.xl, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            LabIcon(icon, tint = fg.copy(alpha = if (enabled) 1f else 0.4f), size = 16.dp, strokeWidth = 1.9.dp)
            Spacer(Modifier.width(Space.xs))
        }
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = fg.copy(alpha = if (enabled) 1f else 0.4f),
            maxLines = 1,
        )
    }
}
