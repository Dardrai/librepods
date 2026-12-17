package me.kavishdevar.librepods.presentation.icons.common

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.presentation.icons.CommonIcons

val CommonIcons.MagnifyingGlass: ImageVector
    get() {
        val current = _magnifyingGlass
        if (current != null) return current

        return ImageVector.Builder(
            name = "MagnifyingGlass",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(17f, 10.5f)
                arcToRelative(6.5f, 6.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, dx1 = -13f, dy1 = 0f)
                arcToRelative(6.5f, 6.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, dx1 = 13f, dy1 = 0f)
                close()
                moveTo(15.3f, 15.3f)
                lineTo(20f, 20f)
            }
        }.build().also { _magnifyingGlass = it }
    }

private var _magnifyingGlass: ImageVector? = null
