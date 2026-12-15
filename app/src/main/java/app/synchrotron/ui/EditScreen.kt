package app.synchrotron.ui

import app.synchrotron.suite.SectionTitle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.font.FontWeight
import app.synchrotron.syncthing.StFolder
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.synchrotron.AppViewModel
import app.synchrotron.data.ConflictPolicy
import app.synchrotron.data.SyncMode
import kotlinx.coroutines.launch

private val intervals = listOf(0 to "Manuel", 15 to "15 min", 30 to "30 min", 60 to "1 h", 180 to "3 h", 360 to "6 h", 720 to "12 h", 1440 to "24 h")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditScreen(
    vm: AppViewModel, onPickLocal: () -> Unit, onPickRemote: () -> Unit, onSaved: (Long) -> Unit, onBack: () -> Unit,
    onAddSyncthingFolder: () -> Unit = {},
    onImportSyncthing: () -> Unit = {},
) {
    val d by vm.draft.collectAsState()
    val scope = rememberCoroutineScope()
    // Syncing a phone folder with the whole Drive root would be a footgun: a sub-folder is required.
    val stImported by vm.stImported.collectAsState()
    val stDevices by vm.stDevices.collectAsState()
    val valid = if (d.isSyncthing) d.folderIds.isNotEmpty() && stImported else d.localPath.isNotBlank() && d.remotePath.isNotBlank()
    val stFolders by vm.stFolders.collectAsState()
    val newFolders by vm.stNewFolders.collectAsState()
    var remindNas by remember { mutableStateOf(false) }

    Scaffold(topBar = { BackTopBar(if (d.id == 0L) "Nouvelle paire" else "Modifier la paire", onBack) }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            OutlinedTextField(d.name, { vm.draft.value = d.copy(name = it) }, label = { Text("Nom") },
                placeholder = { Text("ex. Notes Mémento") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (d.isSyncthing && (!stImported || stDevices.isEmpty())) {
                SyncthingSetup(vm, onImportSyncthing)
            } else if (d.isSyncthing) {
                SectionTitle("Dossiers Syncthing")
                SyncthingFolderChecklist(stFolders, d.folderIds.toSet(), vm::stDeviceName) { ids ->
                    vm.draft.value = d.copy(syncthingFolders = ids.joinToString("\n"))
                }
                androidx.compose.material3.OutlinedButton(onClick = onAddSyncthingFolder) { Text("Ajouter un dossier du téléphone") }
                if (newFolders.isNotEmpty()) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer), modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        NasAcceptSteps(vm, newFolders.toList(), Modifier.padding(16.dp))
                    }
                }
                Text(
                    "Crée un nouveau dossier Syncthing partagé avec ton NAS. Accepte-le une fois dans Syncthing sur le NAS.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Gap()
                FolderRow(Icons.Default.Folder, "Téléphone", d.localPath.ifBlank { "Choisir un dossier" }, onPickLocal)
                Gap(8)
                FolderRow(Icons.Default.Cloud, vm.backendLabel, "/" + d.remotePath, onPickRemote)
            }

            SectionTitle("Mode")
            if (d.isSyncthing) {
                ChoiceGroup(SyncMode.entries, d.mode, { it.label }, { stHint(it) }) { vm.draft.value = d.copy(mode = it) }
                SectionTitle("En cas de conflit")
                Text(
                    "Le plus récent gagne : Syncthing garde l'autre version à côté, en .sync-conflict.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                ChoiceGroup(SyncMode.entries, d.mode, { it.label }, { it.hint }) { vm.draft.value = d.copy(mode = it) }
            }

            if (d.mode == SyncMode.BIDIRECTIONAL && !d.isSyncthing) {
                SectionTitle("En cas de conflit")
                ChoiceGroup(ConflictPolicy.entries, d.conflictPolicy, { it.label }, { it.hint }) { vm.draft.value = d.copy(conflictPolicy = it) }
            }

            SectionTitle("Planification")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                intervals.forEach { (min, label) ->
                    FilterChip(selected = d.intervalMinutes == min, onClick = { vm.draft.value = d.copy(intervalMinutes = min) }, label = { Text(label) })
                }
            }
            SwitchRow("Wi-Fi uniquement", d.wifiOnly) { vm.draft.value = d.copy(wifiOnly = it) }
            SwitchRow("Seulement en charge", d.chargingOnly) { vm.draft.value = d.copy(chargingOnly = it) }
            SwitchRow("Synchroniser dès qu'un fichier change", d.watchChanges, "Garde une notification discrète active") {
                vm.draft.value = d.copy(watchChanges = it)
            }

            if (!d.isSyncthing) {
            SectionTitle("Exclusions")
            OutlinedTextField(
                d.exclusions, { vm.draft.value = d.copy(exclusions = it) }, modifier = Modifier.fillMaxWidth(), minLines = 3,
                label = { Text("Un motif par ligne") }, placeholder = { Text("*.log\n.cache/") },
                supportingText = { Text("S'ajoutent au fichier .syncignore du dossier, s'il existe. *.tmp et *.part sont toujours exclus.") },
            )

            }

            if (d.mode == SyncMode.BIDIRECTIONAL && !d.isSyncthing) {
                SectionTitle("Garde-fou : suppressions max. ${d.maxDeletePercent} %")
                Slider(
                    value = d.maxDeletePercent.toFloat(), onValueChange = { vm.draft.value = d.copy(maxDeletePercent = (it / 5).toInt() * 5) },
                    valueRange = 5f..100f,
                )
                Text(
                    "Si une synchro devait supprimer plus de fichiers que ça, elle s'arrête et te demande confirmation.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Gap(24)
            Button(
                enabled = valid, modifier = Modifier.fillMaxWidth(),
                onClick = { if (d.isSyncthing && newFolders.isNotEmpty()) remindNas = true else scope.launch { onSaved(vm.saveDraft()) } },
            ) { Text("Enregistrer") }
            Gap(24)
        }
    }
    if (remindNas) RemindNasDialog(vm, newFolders.toList(), onOk = {
        remindNas = false
        scope.launch { onSaved(vm.saveDraft()) }
    }, onDismiss = { remindNas = false })
}

/**
 * What to do on the NAS for a folder created on the phone: Syncthing there offers it, the user
 * accepts it and picks where it goes. Until then the pair's syncs fail ("pas encore accepté").
 */
@Composable
fun NasAcceptSteps(vm: AppViewModel, folders: List<String>, modifier: Modifier = Modifier) {
    val me = vm.stDeviceId()?.take(7).orEmpty()
    Column(modifier) {
        Text("À faire sur le NAS pour ${folders.joinToString { "« $it »" }}", fontWeight = FontWeight.SemiBold)
        Text(
            "1. Enregistre la paire puis touche « Synchroniser maintenant » : le téléphone annonce le dossier au NAS " +
                "(cette synchro échoue avec « pas encore accepté », c'est normal).\n" +
                "2. Ouvre l'interface web de Syncthing sur le NAS. Si ce téléphone y est nouveau (identité créée dans Synchrotron), " +
                "un bandeau « nouvel appareil $me » apparaît d'abord : Ajouter l'appareil, Enregistrer.\n" +
                "3. Un bandeau indique ensuite que $me veut partager le dossier. Clique « Ajouter ».\n" +
                "4. Onglet Général : garde l'ID du dossier tel quel et choisis le chemin du dossier sur le NAS, là où les fichiers doivent arriver.\n" +
                "5. Onglet Partage : vérifie que ce téléphone est coché. Enregistre.\n" +
                "6. Relance une synchro : elle passe au vert.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** What each mode does to the Syncthing folders (it sets their type, for this phone only). */
fun stHint(mode: SyncMode) = when (mode) {
    SyncMode.BIDIRECTIONAL -> "Envoyer et recevoir : les changements passent dans les deux sens"
    SyncMode.UPLOAD_ONLY -> "Envoyer seulement : le téléphone fait foi, les suppressions sont envoyées aussi"
    SyncMode.DOWNLOAD_ONLY -> "Recevoir seulement : les changements faits sur le téléphone ne sont pas envoyés"
}

/** Multi-selection of the Syncthing config's folders: they become one pair. */
@Composable
fun SyncthingFolderChecklist(folders: List<StFolder>, selected: Set<String>, deviceName: (String) -> String, onChange: (List<String>) -> Unit) {
    if (folders.isEmpty()) {
        Text("Aucun dossier dans la configuration Syncthing.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column {
        folders.forEach { f ->
            Row(
                Modifier.fillMaxWidth().clickable {
                    onChange(folders.map { it.id }.filter { if (it == f.id) it !in selected else it in selected })
                }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = f.id in selected, onCheckedChange = null)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(f.name, fontWeight = FontWeight.Medium)
                    Text(
                        f.path.removePrefix("/storage/emulated/0/") + "  ⇄  " + f.devices.joinToString { deviceName(it) }.ifEmpty { "partagé avec personne" },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemindNasDialog(vm: AppViewModel, folders: List<String>, onOk: () -> Unit, onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nouveau dossier à accepter sur le NAS") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { NasAcceptSteps(vm, folders) } },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onOk) { Text("Compris, enregistrer") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}

@Composable
private fun FolderRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, value: String, onClick: () -> Unit) {
    Card(onClick = onClick, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.padding(start = 16.dp)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, hint: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange)
    }
}
