package com.sasch.cameragps.sharednew.ui.remote

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import cameragps.sharednew.generated.resources.*
import com.sasch.cameragps.sharednew.remote.selfTimerDurationSeconds
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SelfTimerDurationField(delay: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = delay,
        onValueChange = { if (it.length <= 3 && it.all(Char::isDigit)) onChange(it) },
        label = { Text(stringResource(Res.string.self_timer_duration)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        isError = delay.toIntOrNull() !in 0..selfTimerDurationSeconds.last,
        modifier = Modifier.fillMaxWidth(),
    )
}
