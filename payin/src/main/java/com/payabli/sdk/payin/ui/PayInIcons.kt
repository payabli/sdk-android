package com.payabli.sdk.payin.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * The mark the form draws, with Material's own path data.
 *
 * Drawn here to keep `material-icons-extended` off the umbrella for one glyph. Tinted by whatever
 * draws it.
 */
internal object PayInIcons {
    /** A calendar. Opens the month and year picker. */
    val Expiry: ImageVector by lazy {
        materialIcon("CalendarMonth") {
            materialPath {
                moveTo(19f, 3f)
                horizontalLineToRelative(-1f)
                verticalLineTo(1f)
                horizontalLineToRelative(-2f)
                verticalLineToRelative(2f)
                horizontalLineTo(8f)
                verticalLineTo(1f)
                horizontalLineTo(6f)
                verticalLineToRelative(2f)
                horizontalLineTo(5f)
                curveToRelative(-1.11f, 0f, -1.99f, 0.9f, -1.99f, 2f)
                lineTo(3f, 19f)
                curveToRelative(0f, 1.1f, 0.89f, 2f, 2f, 2f)
                horizontalLineToRelative(14f)
                curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
                verticalLineTo(5f)
                curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
                close()
                moveTo(19f, 19f)
                horizontalLineTo(5f)
                verticalLineTo(8f)
                horizontalLineToRelative(14f)
                verticalLineToRelative(11f)
                close()
                moveTo(7f, 10f)
                horizontalLineToRelative(5f)
                verticalLineToRelative(5f)
                horizontalLineTo(7f)
                close()
            }
        }
    }
}

/**
 * Material's own icon geometry: a 24dp square on a 24-unit viewport.
 *
 * @param name the icon's name, for tooling.
 * @param block the icon's paths.
 * @return the built icon.
 */
private fun materialIcon(
    name: String,
    block: ImageVector.Builder.() -> ImageVector.Builder,
): ImageVector =
    ImageVector
        .Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).block()
        .build()

/**
 * Filled with the tint the caller sets, so an icon follows the theme like the text beside it.
 *
 * @param pathBuilder the path's geometry.
 * @return the builder, with the path added.
 */
private inline fun ImageVector.Builder.materialPath(
    pathBuilder: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
): ImageVector.Builder =
    path(
        fill = SolidColor(Color.Black),
        pathBuilder = pathBuilder,
    )
