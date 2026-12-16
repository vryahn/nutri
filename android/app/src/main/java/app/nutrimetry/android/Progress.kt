package app.nutrimetry.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONArray
import java.time.LocalDate
import java.util.UUID

internal fun Double.displayValue() = toBigDecimal().stripTrailingZeros().toPlainString()

internal fun String.quantity(): Double? {
    val input = trim().replace(',', '.')
    if (!input.matches(Regex("[0-9]+(?:[.][0-9]+)?"))) return null
    return input.toDoubleOrNull()?.takeIf { it.isFinite() && (it > 0 || input.all { c -> c == '0' || c == '.' }) }
}

@Composable
internal fun NumberInput(label: String, value: String, update: (String) -> Unit) {
    OutlinedTextField(value, update, Modifier.fillMaxWidth(), singleLine = true, label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        isError = value.isNotBlank() && value.quantity() == null)
}

@Composable
internal fun PageHeading(title: String) {
    Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
}

@Composable
internal fun DaySelector(date: String, change: (String) -> Unit) {
    val day = LocalDate.parse(date)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        TextButton({ change(day.minusDays(1).toString()) }) { Text(tr("Anterior")) }
        TextButton({ change(LocalDate.now().toString()) }) { Text(date) }
        TextButton({ change(day.plusDays(1).toString()) }) { Text(tr("Siguiente")) }
    }
}

internal fun checkedMutation(id: String, resource: String, kind: String, body: JSONObject) =
    JSONObject().put("p_id", id).put("p_resource", resource).put("p_kind", kind).put("p_body", body)
