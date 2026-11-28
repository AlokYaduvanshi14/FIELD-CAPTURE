package com.fieldcapture.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Job record from the back office: extracted observations, draft estimate, and the raw JSON. */
@Composable
fun JobScreen(viewModel: InsightsViewModel, onBack: () -> Unit) {
  val state by viewModel.record.collectAsStateWithLifecycle()
  var tab by rememberSaveable { mutableIntStateOf(0) }

  Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedButton(onClick = onBack) { Text("Back") }
      val jobId = when (val s = state) {
        is RecordState.Loaded -> s.jobId
        is RecordState.Loading -> s.jobId
        is RecordState.Unavailable -> s.jobId
        RecordState.None -> null
      }
      jobId?.let { id -> OutlinedButton(onClick = { viewModel.loadRecord(id) }) { Text("Refresh") } }
    }
    when (val s = state) {
      RecordState.None -> Text("No job selected.")
      is RecordState.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
      is RecordState.Unavailable -> Text(s.reason)
      is RecordState.Loaded -> {
        val r = s.json
        Text(r.str("title") ?: "Job", style = MaterialTheme.typography.headlineSmall)
        Text("Status: ${r.str("processing_status")} · ${r.obj("metrics")?.let { m -> "${m.str("captures")} captures · extraction \$${m.str("extraction_cost_usd")}" } ?: ""}",
             style = MaterialTheme.typography.bodyMedium)
        s.note?.let { Text(it, color = StatusColors.Warn, style = MaterialTheme.typography.bodySmall) }
        PrimaryTabRow(selectedTabIndex = tab) {
          listOf("Observations", "Estimate", "Record").forEachIndexed { i, label ->
            Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) })
          }
        }
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          when (tab) {
            0 -> Observations(r)
            1 -> EstimateTab(r)
            else -> Text(
                s.raw.prettyJson(),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun Observations(r: JsonObject) {
  val obs = r.obj("observations") ?: return
  val nameplates = obs["nameplates"]?.jsonArray.orEmpty()
  val damages = obs["damages"]?.jsonArray.orEmpty()
  val notes = obs["notes"]?.jsonArray.orEmpty()
  if (nameplates.isEmpty() && damages.isEmpty() && notes.isEmpty()) {
    Text("No observations yet: extraction runs on the back office after upload.")
  }
  nameplates.forEach { n ->
    ObservationCard("Nameplate", n.jsonObject, listOf("manufacturer", "model_number", "serial_number", "manufacture_date", "appliance_type", "room"))
  }
  damages.forEach { d ->
    val o = d.jsonObject
    ObservationCard("Damage", o, listOf("room", "surface", "damage_type", "surface_material", "severity", "width_ft", "height_ft", "area_sqft"),
                    footer = listOfNotNull(o.str("description"), o.str("reference_object")?.let { "Scale reference: $it (visual estimate, not measured)" }))
  }
  notes.forEach { n ->
    val o = n.jsonObject
    ObservationCard("Voice note", o, listOf("observation", "category", "room", "surface", "damage_type", "measurement"),
                    footer = listOf("Said: “${o.str("original_text")}”"))
  }
}

@Composable
private fun ObservationCard(title: String, o: JsonObject, keys: List<String>, footer: List<String> = emptyList()) {
  Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      keys.forEach { key ->
        val f = o.obj(key) ?: return@forEach
        val value = f["value"]?.let { if (it is JsonNull) "—" else (it as? JsonPrimitive)?.contentOrNull ?: it.toString() } ?: "—"
        val conf = (f["confidence"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        val status = f.str("status")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(key.replace('_', ' '), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(0.35f))
          Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.4f))
          Text("${(conf * 100).toInt()}% · $status", color = if (conf >= 0.7) StatusColors.Ok else if (conf >= 0.4) StatusColors.Warn else StatusColors.Error,
               style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(0.25f))
        }
        f["flags"]?.jsonArray?.takeIf { it.isNotEmpty() }?.let { flags ->
          Text("   ⚑ " + flags.joinToString("; ") { (it as JsonPrimitive).content }, style = MaterialTheme.typography.bodySmall)
        }
      }
      footer.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
  }
}

@Composable
private fun EstimateTab(r: JsonObject) {
  val est = r.obj("estimate") ?: return
  val items = est["line_items"]?.jsonArray.orEmpty()
  Text("Catalogue ${est.str("catalogue_version")}", style = MaterialTheme.typography.labelMedium)
  if (items.isEmpty()) Text("No line items yet.")
  items.forEach { li ->
    val o = li.jsonObject
    Card(Modifier.fillMaxWidth()) {
      Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("${o.str("code")}  ·  ${o.str("quantity")} ${o.str("unit")}  (≈ ${o.str("quantity_basis")?.replace('_', ' ')})", style = MaterialTheme.typography.titleSmall)
        Text(o.str("description") ?: "", style = MaterialTheme.typography.bodyMedium)
        Text("Why: ${o.str("rationale")}", style = MaterialTheme.typography.bodySmall)
        Text("Confidence ${(((o["confidence"] as? JsonPrimitive)?.doubleOrNull ?: 0.0) * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
      }
    }
  }
  Text(est.str("disclaimer") ?: "", color = StatusColors.Warn, style = MaterialTheme.typography.bodySmall)
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

private val PrettyJson = kotlinx.serialization.json.Json { prettyPrint = true }

private fun String.prettyJson(): String =
    try {
      PrettyJson.encodeToString(JsonElement.serializer(), PrettyJson.parseToJsonElement(this))
    } catch (e: Exception) {
      this
    }
