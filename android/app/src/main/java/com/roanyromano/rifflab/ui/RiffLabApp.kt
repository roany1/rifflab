package com.roanyromano.rifflab.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RiffLabApp(vm: AppViewModel) {
    val snackbar = remember { SnackbarHostState() }
    var showSettings by remember { mutableStateOf(false) }

    LaunchedEffect(vm.message) {
        vm.message?.let { snackbar.showSnackbar(it); vm.message = null }
    }
    BackHandler(enabled = vm.screen !is Screen.Home) { vm.back() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (vm.screen) {
                            is Screen.Song -> vm.job?.title ?: "RiffLab"
                            else -> "RiffLab"
                        },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    if (vm.screen !is Screen.Home) IconButton(onClick = vm::back) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Indietro")
                    }
                },
                actions = {
                    IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Impostazioni") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (vm.screen) {
                Screen.Home -> HomeScreen(vm)
                Screen.Processing -> ProcessingScreen(vm)
                is Screen.Song -> SongScreen(vm)
            }
        }
    }

    vm.error?.let { msg ->
        AlertDialog(
            onDismissRequest = { vm.error = null },
            confirmButton = { TextButton(onClick = { vm.error = null }) { Text("OK") } },
            title = { Text("Qualcosa non va") },
            text = { Text(msg) },
        )
    }
    if (showSettings || vm.askServer) {
        val close = { showSettings = false; vm.askServer = false }
        if (vm.engine.needsServer) SettingsDialog(vm, close) else EngineInfoDialog(vm, close)
    }
}

@Composable
private fun HomeScreen(vm: AppViewModel) {
    var link by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let(vm::submitUri)
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text("Separa le chitarre, leggi la TAB, scopri gli effetti, crea la tua base.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Button(
                onClick = { picker.launch(arrayOf("audio/*")) },
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(Icons.Default.AudioFile, null); Spacer(Modifier.width(10.dp)); Text("Scegli un file audio (MP3, WAV, M4A…)")
            }
        }
        item {
            OutlinedTextField(
                value = link, onValueChange = { link = it },
                label = { Text("Oppure incolla un link (es. YouTube)") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                trailingIcon = {
                    IconButton(onClick = { vm.submitUrl(link) }, enabled = link.isNotBlank()) {
                        Icon(Icons.AutoMirrored.Filled.Send, "Invia")
                    }
                },
            )
            Text("Usa solo brani di cui hai i diritti: i termini di YouTube vietano di scaricare contenuti senza autorizzazione. " +
                "Puoi anche usare \"Condividi → RiffLab\" direttamente dall'app YouTube.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp))
        }
        if (vm.recent.isNotEmpty()) {
            item { Text("Brani recenti", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
            items(vm.recent, key = { it.id }) { song ->
                Card(Modifier.fillMaxWidth().clickable { vm.open(song) }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.MusicNote, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun ProcessingScreen(vm: AppViewModel) {
    // durante l'elaborazione sul telefono lo schermo resta acceso: se l'app va in background
    // Android può sospenderla
    val view = LocalView.current
    DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(24.dp))
        Text(vm.stage.ifBlank { "In coda" }, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator(progress = { vm.progress }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Text("${(vm.progress * 100).toInt()}%", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
        Text(
            if (vm.engine.needsServer)
                "La separazione dura da meno di un minuto (server con GPU) a qualche minuto (solo CPU). " +
                    "Puoi chiudere l'app: il brano resta tra i recenti."
            else
                "Tutto avviene sul telefono: un brano di 4 minuti richiede qualche minuto. " +
                    "Tieni l'app aperta; lo schermo resta acceso.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = vm::cancel) { Text("Annulla") }
    }
}

@Composable
private fun SettingsDialog(vm: AppViewModel, onClose: () -> Unit) {
    var url by remember { mutableStateOf(vm.settings.serverUrl) }
    var key by remember { mutableStateOf(vm.settings.apiKey) }
    var test by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Server RiffLab") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Questa versione usa un server (il tuo computer) per la separazione. " +
                    "Avvialo e scrivi qui il suo indirizzo. Telefono e computer devono essere sulla stessa rete.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(url, { url = it }, label = { Text("Indirizzo, es. http://192.168.1.20:8000") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(key, { key = it }, label = { Text("API key (se impostata)") }, singleLine = true)
                test?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { vm.saveServer(url, key); onClose() }) { Text("Salva") } },
        dismissButton = {
            TextButton(onClick = {
                vm.saveServer(url, key)
                test = "Provo…"
                scope.launch { test = vm.engineStatus() }
            }) { Text("Prova") }
        },
    )
}

@Composable
private fun EngineInfoDialog(vm: AppViewModel, onClose: () -> Unit) {
    var info by remember { mutableStateOf("…") }
    LaunchedEffect(Unit) { info = vm.engineStatus() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("RiffLab sul telefono") },
        text = { Text(info, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = { TextButton(onClick = onClose) { Text("OK") } },
    )
}
