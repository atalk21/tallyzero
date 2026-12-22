package com.tallyzero.app.core.ui

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import com.tallyzero.app.core.model.MoneyFormat

/**
 * Reusable ATM-style dollar input storing strictly Long integer cents.
 *
 * - Typing shifts digits right-to-left: 1 -> 0.01, 12 -> 0.12, 1234 -> 12.34.
 * - Backspace drops the rightmost digit.
 * - Pasting formatted amounts like "45.50" or "$1,234.50" parses cleanly.
 * - When [clearOnFocus] is true, focusing clears the text box so the user does not have
 *   to backspace; if they leave without entering any digits, the previous amount is restored.
 */
@Composable
fun MoneyTextField(
    cents: Long,
    onCentsChange: (Long) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    allowNegative: Boolean = false,
    clearOnFocus: Boolean = false,
    enabled: Boolean = true,
    isError: Boolean = false,
    imeAction: ImeAction = ImeAction.Done,
    onCommit: ((Long) -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
) {
    var isFocused by remember { mutableStateOf(false) }
    var hasTypedSinceFocus by remember { mutableStateOf(false) }
    var snapshotCentsOnFocus by remember { mutableLongStateOf(cents) }

    val formattedExternal = MoneyFormat.formatAtmCents(cents)
    var fieldValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = formattedExternal,
                selection = TextRange(formattedExternal.length),
            )
        )
    }

    // Keep displayed text in sync when external cents changes while not actively cleared
    LaunchedEffect(cents, isFocused) {
        if (!isFocused) {
            val formatted = MoneyFormat.formatAtmCents(cents)
            if (fieldValue.text != formatted) {
                fieldValue = TextFieldValue(
                    text = formatted,
                    selection = TextRange(formatted.length),
                )
            }
        } else if (!clearOnFocus || hasTypedSinceFocus) {
            val formatted = MoneyFormat.formatAtmCents(cents)
            if (fieldValue.text != formatted) {
                fieldValue = TextFieldValue(
                    text = formatted,
                    selection = TextRange(formatted.length),
                )
            }
        }
    }

    OutlinedTextField(
        value = fieldValue,
        onValueChange = { incoming ->
            val raw = incoming.text
            if (clearOnFocus && isFocused && raw.isEmpty()) {
                hasTypedSinceFocus = false
                fieldValue = TextFieldValue("", TextRange(0))
                return@OutlinedTextField
            }
            val nextCents = MoneyFormat.applyAtmInput(
                previousText = fieldValue.text,
                newText = raw,
                allowNegative = allowNegative,
            )
            hasTypedSinceFocus = true
            val formatted = MoneyFormat.formatAtmCents(nextCents)
            fieldValue = TextFieldValue(
                text = formatted,
                selection = TextRange(formatted.length),
            )
            onCentsChange(nextCents)
        },
        label = { Text(label) },
        prefix = { Text("$") },
        placeholder = if (clearOnFocus && isFocused && !hasTypedSinceFocus) {
            { Text(MoneyFormat.formatAtmCents(snapshotCentsOnFocus)) }
        } else {
            null
        },
        singleLine = true,
        enabled = enabled,
        isError = isError,
        supportingText = supportingText,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (allowNegative) KeyboardType.Text else KeyboardType.Number,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(
            onDone = {
                if (clearOnFocus && !hasTypedSinceFocus) {
                    val reverted = MoneyFormat.formatAtmCents(snapshotCentsOnFocus)
                    fieldValue = TextFieldValue(reverted, TextRange(reverted.length))
                } else {
                    onCommit?.invoke(cents)
                }
            },
        ),
        modifier = modifier.onFocusChanged { state ->
            val nowFocused = state.isFocused
            if (nowFocused && !isFocused) {
                isFocused = true
                snapshotCentsOnFocus = cents
                hasTypedSinceFocus = false
                if (clearOnFocus) {
                    fieldValue = TextFieldValue("", TextRange(0))
                } else {
                    val formatted = MoneyFormat.formatAtmCents(cents)
                    fieldValue = TextFieldValue(formatted, TextRange(formatted.length))
                }
            } else if (!nowFocused && isFocused) {
                isFocused = false
                if (clearOnFocus && !hasTypedSinceFocus) {
                    val reverted = MoneyFormat.formatAtmCents(snapshotCentsOnFocus)
                    fieldValue = TextFieldValue(reverted, TextRange(reverted.length))
                    if (cents != snapshotCentsOnFocus) {
                        onCentsChange(snapshotCentsOnFocus)
                    }
                } else {
                    val formatted = MoneyFormat.formatAtmCents(cents)
                    fieldValue = TextFieldValue(formatted, TextRange(formatted.length))
                    if (hasTypedSinceFocus && cents != snapshotCentsOnFocus) {
                        onCommit?.invoke(cents)
                    }
                }
            }
        },
    )
}
