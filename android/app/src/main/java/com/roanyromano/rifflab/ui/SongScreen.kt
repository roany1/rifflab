@file:OptIn(ExperimentalMaterial3Api::class)

package com.roanyromano.rifflab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roanyromano.rifflab.data.Effect
import com.roanyromano.rifflab.data.EffectsReport
import com.roanyromano.rifflab.data.pretty
import com.roanyromano.rifflab.ui.theme.Amber
import com.roanyromano.rifflab.ui.theme.Sky
import kotlinx.coroutines.delay

@Composable
fun SongScreen(vm: AppViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val j = vm.job ?: return
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            j.tempo?.let { AssistChip(onClick = {}, label = { Text("${it.toInt()} BPM") }) }
            j.key?.let { AssistChip(onClick = {}, label = { Text("Tonalità $it") }) }
            j.effects["guitar"]?.tuning_reference?.let {
                AssistChip(onClick = {}, label = { Text("La = ${it.a4_hz} Hz") })
            }
        }
        TabRow(selectedTabIndex = tab) {
            listOf("Mixer", "Spartito", "Effetti").forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
            }
        }
        when (tab) {
            0 -> MixerTab(vm)
            1 -> ScoreTab(vm)
            else -> EffectsTab(vm)
        }
    }
}

// ================================================================== MIXER
@Composable
private fun MixerTab(vm: AppViewModel) {
    val m = vm.mixer ?: return
    val j = vm.job ?: return
    @Suppress("UNUSED_VARIABLE") val tick = vm.mixerTick      // ricomposizione quando cambia il mixer
    var pos by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    LaunchedEffect(m) {
        while (true) {
            if (!dragging && m.totalFrames > 0) pos = m.position.toFloat() / m.totalFrames
            isPlaying = m.playing
            delay(100)
        }
    }
    val visible = j.stems.filter { s ->
        when (s.group) {
            "guitar" -> vm.guitarMode == GuitarMode.ALL
            "guitar_part" -> vm.guitarMode == GuitarMode.SPLIT
            else -> true
        }
    }.sortedBy { if (it.name.startsWith("guitar")) 0 else 1 }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            // trasporto
            @Suppress("UNUSED_VARIABLE") val tk = vm.mixerTick
            Card {
                Column(Modifier.padding(12.dp)) {
                    Slider(
                        value = pos,
                        onValueChange = { dragging = true; pos = it },
                        onValueChangeFinished = { vm.seek(pos); dragging = false },
                    )
                    val sr = m.sampleRate.toFloat()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${fmt(pos * m.totalFrames / sr)} / ${fmt(m.totalFrames / sr)}",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        FilledIconButton(onClick = vm::togglePlay, modifier = Modifier.size(52.dp)) {
                            Icon(if (isPlaying || m.playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Play")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Loop", style = MaterialTheme.typography.labelMedium)
                        OutlinedButton(onClick = vm::setLoopA, contentPadding = PaddingValues(horizontal = 10.dp)) {
                            Text(m.loopStart?.let { "A " + fmt(it / sr) } ?: "Imposta A")
                        }
                        OutlinedButton(onClick = vm::setLoopB, contentPadding = PaddingValues(horizontal = 10.dp)) {
                            Text(m.loopEnd?.let { "B " + fmt(it / sr) } ?: "Imposta B")
                        }
                        if (m.loopStart != null) IconButton(onClick = vm::clearLoop) { Icon(Icons.Default.Close, "Togli loop") }
                    }
                }
            }
        }
        item {
            Text("Preset per suonare", style = MaterialTheme.typography.titleSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SuggestionChip(onClick = { vm.applyPreset("backing") }, label = { Text("Base senza chitarre") })
                if (j.guitar_split) {
                    SuggestionChip(onClick = { vm.applyPreset("no_lead") }, label = { Text("Senza solista") })
                    SuggestionChip(onClick = { vm.applyPreset("no_left") }, label = { Text("Senza ritmica SX") })
                }
                SuggestionChip(onClick = { vm.applyPreset("guitars") }, label = { Text("Solo chitarre") })
                SuggestionChip(onClick = { vm.applyPreset("all") }, label = { Text("Tutto") })
            }
        }
        if (j.guitar_split) item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(selected = vm.guitarMode == GuitarMode.ALL, onClick = { vm.chooseGuitarMode(GuitarMode.ALL) },
                    shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Chitarre insieme") }
                SegmentedButton(selected = vm.guitarMode == GuitarMode.SPLIT, onClick = { vm.chooseGuitarMode(GuitarMode.SPLIT) },
                    shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("SX · Centro · DX") }
            }
        }
        items(visible, key = { it.name }) { s ->
            @Suppress("UNUSED_VARIABLE") val tk = vm.mixerTick
            val t = m.track(s.name) ?: return@items
            val isGuitar = s.name.startsWith("guitar")
            Card(colors = CardDefaults.cardColors(
                containerColor = if (isGuitar) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (isGuitar) Icons.Default.Album else Icons.Default.GraphicEq, null,
                            tint = if (isGuitar) Amber else Sky, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(s.label, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        s.energy_share?.let { Text("${(it * 100).toInt()}%", style = MaterialTheme.typography.labelSmall) }
                        FilterChip(selected = t.mute, onClick = { vm.updateTrack(s.name, mute = !t.mute) },
                            label = { Text("M") }, modifier = Modifier.padding(start = 6.dp))
                        FilterChip(selected = t.solo, onClick = { vm.updateTrack(s.name, solo = !t.solo) },
                            label = { Text("S") }, modifier = Modifier.padding(start = 4.dp))
                    }
                    Slider(value = t.volume, onValueChange = { vm.updateTrack(s.name, volume = it) }, valueRange = 0f..1.5f)
                }
            }
        }
        item {
            Text("Salva il brano con le tracce attive", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 8.dp))
            vm.exportProgress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.exportLocal(false) }, enabled = vm.exportProgress == null) {
                    Icon(Icons.Default.Save, null); Spacer(Modifier.width(6.dp)); Text("WAV")
                }
                if (vm.engine.canExportMp3)
                    OutlinedButton(onClick = vm::exportMp3, enabled = vm.exportProgress == null) { Text("MP3") }
                if (m.loopStart != null && m.loopEnd != null)
                    OutlinedButton(onClick = { vm.exportLocal(true) }, enabled = vm.exportProgress == null) { Text("Solo loop") }
            }
            Text("Il file rispetta volumi, mute e solo impostati sopra. Finisce in Musica/RiffLab.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun fmt(sec: Float): String {
    val s = sec.toInt().coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

// ================================================================== SPARTITO
@Composable
private fun ScoreTab(vm: AppViewModel) {
    val j = vm.job ?: return
    val choices = j.stems.filter { it.name !in setOf("drums", "other") }
        .sortedBy { if (it.name.startsWith("guitar")) 0 else 1 }
    var stem by rememberSaveable { mutableStateOf(choices.firstOrNull { it.name == "guitar_left" }?.name ?: "guitar") }
    var tuning by rememberSaveable { mutableStateOf("auto") }
    var ascii by rememberSaveable { mutableStateOf(false) }
    val t = vm.transcriptions[stem]
    val isGuitar = stem.startsWith("guitar")

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Strumento da trascrivere", style = MaterialTheme.typography.titleSmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            choices.forEach { s ->
                FilterChip(selected = stem == s.name, onClick = { stem = s.name }, label = { Text(s.label) })
            }
        }
        if (isGuitar) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("auto" to "Accordatura auto", "guitar" to "Standard", "guitar_drop_d" to "Drop D", "guitar_7" to "7 corde")
                .forEach { (k, l) -> FilterChip(selected = tuning == k, onClick = { tuning = k }, label = { Text(l) }) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { vm.transcribe(stem, if (stem == "bass") "bass" else tuning) },
                enabled = t?.status != "running") {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, null); Spacer(Modifier.width(6.dp))
                Text(if (t?.status == "done") "Rifai" else "Trascrivi")
            }
            if (t?.status == "running") { CircularProgressIndicator(Modifier.size(24.dp)); Text("Trascrizione in corso…") }
        }
        if (t?.status == "done") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${t.n_notes} note · ${t.tempo?.toInt()} BPM" +
                        (t.tuning?.let { " · " + it.reversed().joinToString(" ") } ?: ""),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.saveMidi(stem) }) { Text("MIDI") }
                if (t.ascii_tab.isNotBlank()) TextButton(onClick = { vm.saveTab(stem) }) { Text("TAB .txt") }
            }
            if (t.ascii_tab.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = ascii, onCheckedChange = { ascii = it })
                Spacer(Modifier.width(8.dp)); Text("Vista TAB testuale", style = MaterialTheme.typography.bodySmall)
            }
            if (ascii && t.ascii_tab.isNotBlank()) {
                Box(Modifier.fillMaxSize().background(Color(0xFF0E0E0E), RoundedCornerShape(8.dp))
                    .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(10.dp)) {
                    Text(t.ascii_tab, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 14.sp)
                }
            } else {
                ScoreWebView(t.alphatex, Modifier.fillMaxSize())
            }
        } else if (t == null) {
            Text("La trascrizione è automatica (Basic Pitch): ottima come punto di partenza, " +
                "ma controlla a orecchio diteggiature e ritmi. Per le chitarre doppiate conviene trascrivere SX o DX.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ================================================================== EFFETTI
@Composable
private fun EffectsTab(vm: AppViewModel) {
    val j = vm.job ?: return
    val keys = listOf("guitar", "guitar_left", "guitar_center", "guitar_right").filter { it in j.effects }
    var sel by rememberSaveable { mutableStateOf(keys.firstOrNull() ?: "guitar") }
    val report: EffectsReport = j.effects[sel] ?: return
    val labels = j.stems.associate { it.name to it.label }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                keys.forEach { k -> FilterChip(selected = sel == k, onClick = { sel = k }, label = { Text(labels[k] ?: k) }) }
            }
        }
        if (report.chain.isNotEmpty()) item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(14.dp)) {
                    Text("Catena suggerita", style = MaterialTheme.typography.titleMedium, color = Amber)
                    Text("Ordine dalla chitarra all'uscita: punto di partenza da rifinire a orecchio.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    report.chain.forEachIndexed { i, c ->
                        Row(Modifier.padding(vertical = 3.dp)) {
                            Text("${i + 1}.", modifier = Modifier.width(24.dp), fontWeight = FontWeight.Bold)
                            Column {
                                Text(c.blocco, fontWeight = FontWeight.SemiBold)
                                Text(c.impostazioni, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
        items(report.effects.sortedBy { when (it.detected) { true -> 0; null -> 2; false -> 1 } }) { e -> EffectCard(e) }
        item {
            Text("Ogni effetto è stimato con una misura fisica dedicata (es. delay dal cepstrum, riverbero dalla coda " +
                "dopo gli stop). Phaser, flanger e wah non sono ancora stimati in modo affidabile.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EffectCard(e: Effect) {
    val color = when (e.detected) { true -> Amber; false -> MaterialTheme.colorScheme.onSurfaceVariant; null -> Color.Gray }
    Card {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(when (e.detected) { true -> Icons.Default.CheckCircle; false -> Icons.Default.RemoveCircleOutline
                                          null -> Icons.AutoMirrored.Filled.HelpOutline }, null, tint = color)
                Spacer(Modifier.width(8.dp))
                Text(e.effect.replaceFirstChar { it.uppercase() }, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (e.confidence > 0) Text("affidabilità ${(e.confidence * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
            }
            e.label?.let { Text(it, color = color, style = MaterialTheme.typography.bodyMedium) }
            Text(e.description, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            if (e.params.isNotEmpty()) Text(
                e.params.entries.joinToString("\n") { (k, v) -> "${k.replace('_', ' ')}: ${v.pretty()}" },
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp))
        }
    }
}
