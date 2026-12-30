package com.sensorlab.android.ui.theme

import androidx.compose.ui.unit.dp

/**
 * UI V2 spacing / shape / size tokens ("Aurora" design language).
 * 4dp base rhythm; generous outer rhythm for a commercial, breathable layout.
 */
object Space {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 8.dp
    val sm = 10.dp
    val m = 12.dp
    val ml = 14.dp
    val l = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
    val xxxl = 32.dp
    val huge = 40.dp
    /** Section-to-section rhythm used by V2 screens. */
    val section = 26.dp
    /** Composable page horizontal gutter. */
    val gutter = 20.dp
}

object Radius {
    val xs = 8.dp
    val s = 12.dp
    val m = 18.dp
    val l = 22.dp
    val xl = 28.dp
    val pill = 999.dp
    val tile = 16.dp
    val card = 22.dp
    val hero = 28.dp
}

object Sizes {
    /** Minimum comfortable touch target (Material guidance). */
    val touch = 46.dp
    val iconS = 16.dp
    val iconM = 20.dp
    val iconL = 24.dp
    val hairline = 1.dp
    val chartHeight = 150.dp
    val chartHeightLarge = 200.dp
    val navBar = 66.dp
    val railWidth = 88.dp
    val contentMaxWidth = 1080.dp
    val chipHeight = 30.dp
    val ringSmall = 64.dp
    val ringMedium = 96.dp
    val ringLarge = 140.dp
    val heroNumber = 46.dp
}

/** Semantic tone used by badges, metrics, borders and charts. */
enum class LabTone { Neutral, Ok, Warn, Bad, Info, Accent, Violet }
