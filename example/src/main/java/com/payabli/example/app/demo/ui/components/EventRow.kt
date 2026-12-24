package com.payabli.example.app.demo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.PreviewLightDark
import com.payabli.example.app.demo.ui.theme.Dimens
import com.payabli.example.app.demo.ui.theme.monospaceLabelSmall

/**
 * One line of the Tap to Pay log.
 *
 * Monospace: these are the SDK's state names and catalog codes, and a reader comparing two of them is
 * comparing characters.
 */
@Composable
fun EventRow(
    label: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = label,
        style = monospaceLabelSmall().copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
        modifier =
            modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Dimens.CardCorner))
                .padding(Dimens.RowPadding),
    )
}

@PreviewLightDark
@Composable
private fun EventRowPreview() {
    PreviewSurface {
        EventRow(label = "Ready")
        EventRow(label = "FetchingConfig")
        EventRow(label = "charge failed · code=3020")
    }
}
