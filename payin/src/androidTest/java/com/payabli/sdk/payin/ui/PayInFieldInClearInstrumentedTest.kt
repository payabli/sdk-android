package com.payabli.sdk.payin.ui

import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.sdk.payin.form.PayInField
import com.payabli.sdk.payin.form.PayInFieldInput
import com.payabli.sdk.payin.form.PayInFormConfiguration
import com.payabli.sdk.payin.form.PayInFormLabels
import com.payabli.sdk.payin.form.PayInLabelLayout
import com.payabli.sdk.payin.model.ExpiryValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What a filled field shows, what it is marked as, and how a screen reader names it. */
@RunWith(AndroidJUnit4::class)
class PayInFieldInClearInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val values =
        mapOf(
            PayInField.CardholderName to "Sample Tester",
            PayInField.CardNumber to "4111111111111111",
            PayInField.CardExpiration to "07/30",
            PayInField.CardSecurityCode to "999",
            PayInField.CardPostalCode to "22039",
            PayInField.AccountHolder to "Sample Tester",
            PayInField.RoutingNumber to "121000248",
            PayInField.AccountNumber to "1234567890",
            PayInField.AccountType to "Checking",
            PayInField.AccountHolderType to "personal",
            PayInField.FirstName to "Sample",
            PayInField.LastName to "Tester",
            PayInField.CustomerNumber to "C-1001",
            PayInField.BillingEmail to "sample.tester@example.com",
            PayInField.BillingPostalCode to "22039",
        )

    private val secretFields = PayInField.entries.filter { it.input == PayInFieldInput.Secret }

    @Test
    fun aSecretFieldDrawsTheDigitsAndNoButton() {
        show(PayInFormConfiguration())

        secretFields.forEach { field ->
            assertEquals("$field", values.getValue(field), semanticsOf(field)[SemanticsProperties.EditableText].text)
            rule
                .onAllNodes(hasAnyAncestor(hasTestTag(field.name)) and hasClickAction() and !hasSetTextAction())
                .assertCountEquals(0)
        }
    }

    @Test
    fun noFieldIsMarkedAsAPassword() {
        show(PayInFormConfiguration())

        values.keys.forEach { field ->
            val semantics = semanticsOf(field)
            assertFalse("$field is a password", SemanticsProperties.Password in semantics)
            assertNotSame("$field", ContentType.Password, semantics.getOrNull(SemanticsProperties.ContentType))
        }
        secretFields.forEach { field ->
            assertSame("$field", NotFillable, semanticsOf(field).getOrNull(SemanticsProperties.ContentType))
        }
    }

    @Test
    fun aSecretFieldKeepsTheNumberPasswordKeyboard() {
        show(PayInFormConfiguration())

        secretFields.forEach { field ->
            rule.onNode(box(field)).performScrollTo().performClick()
            rule.waitForIdle()

            val editor = EditorInfo()
            val connection =
                rule.runOnIdle {
                    rule.activity.window.decorView
                        .connect(editor)
                }

            assertNotNull("$field took no input", connection)
            assertEquals(
                "$field",
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                editor.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION),
            )
        }
    }

    @Test
    fun aFilledFieldIsNamedOnceUnderItsOwnLabel() = assertEveryFilledFieldIsNamedOnce(PayInFormConfiguration())

    @Test
    fun aFilledFieldIsNamedOnceUnderAFloatingLabel() =
        assertEveryFilledFieldIsNamedOnce(PayInFormConfiguration(labelLayout = PayInLabelLayout.Placeholder))

    @Test
    fun aFilledFieldIsNamedOnceWithItsLabelHidden() =
        assertEveryFilledFieldIsNamedOnce(PayInFormConfiguration(hiddenFieldLabels = values.keys))

    /** The name is a content description or the text of Material's label, and nothing repeats it. */
    private fun assertEveryFilledFieldIsNamedOnce(configuration: PayInFormConfiguration) {
        show(configuration)

        values.keys.forEach { field ->
            val semantics = semanticsOf(field)
            val spoken =
                semantics.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                    semantics.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    listOfNotNull(semantics.getOrNull(SemanticsProperties.StateDescription))
            assertEquals("$field in $spoken", 1, spoken.count { it == labels.getValue(field) })
            assertFalse("$field shows nothing", semantics[SemanticsProperties.EditableText].text.isEmpty())
        }
    }

    private val labels = mutableMapOf<PayInField, String>()

    private fun show(configuration: PayInFormConfiguration) {
        rule.setContent {
            MaterialTheme {
                val context =
                    PayInFormContext(
                        configuration = configuration,
                        labels = PayInFormLabels(),
                        style = PayabliPayInFormDefaults.style(),
                        today = ExpiryValue(month = 1, year = 2026),
                        enabled = true,
                        rejectedFields = emptyMap(),
                        refreshClock = {},
                    )
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    values.forEach { (field, value) ->
                        labels[field] = PayInStrings.label(field, context.labels)
                        PayInFieldBox(
                            field = field,
                            value = value,
                            context = context,
                            onValueChange = {},
                            modifier = Modifier.testTag(field.name),
                        )
                    }
                }
            }
        }
    }

    private fun box(field: PayInField) =
        hasAnyAncestor(hasTestTag(field.name)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)

    private fun semanticsOf(field: PayInField): SemanticsConfiguration =
        rule.onNode(box(field)).fetchSemanticsNode().config

    /** The view holding the composition is the one that answers for the focused field. */
    private fun View.connect(editor: EditorInfo): Any? =
        onCreateInputConnection(editor)
            ?: (this as? ViewGroup)?.let { group ->
                (0 until group.childCount).firstNotNullOfOrNull { group.getChildAt(it).connect(editor) }
            }
}
