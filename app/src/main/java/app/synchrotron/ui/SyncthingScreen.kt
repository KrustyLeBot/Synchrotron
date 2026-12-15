package app.synchrotron.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.synchrotron.AppViewModel
import app.synchrotron.BuildConfig
import app.synchrotron.suite.ConfirmDialog
import app.synchrotron.suite.SectionTitle
import app.synchrotron.suite.SettingsCard
import app.synchrotron.suite.SettingsHint
import app.synchrotron.syncthing.SyncthingImport
import app.synchrotron.syncthing.ZipPasswordException
import kotlinx.coroutines.launch

/**
 * Syncthing: import of the Syncthing app's export (identity, devices, folders), the folders chosen
 * for a new pair, and the connection test.
 */
@Composable
fun SyncthingScreen(vm: AppViewModel, onPairCreated: (Long) -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val imported by vm.stImported.collectAsState()
    val folders by vm.stFolders.collectAsState()
    val pairs by vm.pairs.collectAsState()

    var uri by remember { mutableStateOf<Uri?>(null) }
    var askPassword by remember { mutableStateOf(false) }
    var wrongPassword by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<SyncthingImport?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var name by remember { mutableStateOf("Photos") }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Result<List<String>>?>(null) }
    var confirmForget by remember { mutableStateOf(false) }
    var newPair by remember { mutableStateOf(false) }

    fun read(password: String?) {
        val u = uri ?: return
        reading = true
        error = null
        scope.launch {
            vm.readSyncthingExport(u, password)
                .onSuccess { p ->
                    preview = p
                    selected = p.folders.map { it.id }.toSet()
                    askPassword = false
                }
                .onFailure { e ->
                    if (e is ZipPasswordException) {
                        wrongPassword = e.wrong
                        askPassword = true
                    } else {
                        error = e.message ?: "Import impossible"
                    }
                }
            reading = false
        }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            uri = picked
            preview = null
            read(null)
        }
    }

    Scaffold(topBar = { BackTopBar("Syncthing", onBack) }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (!vm.stAvailable) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Text("Cette version de Synchrotron a été construite sans Syncthing.", Modifier.padding(16.dp))
                }
            }

            val p = preview
            if (p != null) {
                ImportPreview(p, selected, { selected = it }, name, { name = it })
                Gap()
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            val id = vm.installSyncthing(p, p.folders.map { it.id }.filter { it in selected }, name)
                            preview = null
                            if (id != null) onPairCreated(id)
                        }
                    },
                ) { Text(if (selected.isEmpty()) "Importer sans créer de paire" else "Importer et créer la paire") }
                TextButton(onClick = { preview = null }, modifier = Modifier.fillMaxWidth()) { Text("Annuler") }
                Gap(32)
                return@Column
            }

            SectionTitle("Configuration")
            SettingsCard {
                if (imported) {
                    Text("Identité de cet appareil", fontWeight = FontWeight.SemiBold)
                    Text(vm.stDeviceId().orEmpty(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    SettingsHint(
                        "Le même identifiant que dans l'app Syncthing : le NAS reconnaît ce téléphone sans rien changer de son côté. " +
                            "${folders.size} dossier${if (folders.size > 1) "s" else ""} dans la configuration.",
                    )
                } else {
                    Text("Reprendre la configuration de l'app Syncthing", fontWeight = FontWeight.SemiBold)
                    SettingsHint(
                        "Dans l'app Syncthing (Syncthing-Fork) : Réglages › Importer et exporter › Exporter la configuration. " +
                            "Elle écrit backups/syncthing/config.zip dans le stockage interne ; choisis ce fichier ici. " +
                            "Clés, appareils et dossiers sont repris tels quels.",
                    )
                }
                if (reading) CircularProgressIndicator()
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                OutlinedButton(onClick = { pick.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }) {
                    Text(if (imported) "Importer une autre configuration" else "Choisir config.zip")
                }
            }

            SyncthingSetup(vm, onImport = null)

            if (imported) {
                SectionTitle("Connexion")
                SettingsCard {
                    Text("Tester la connexion", fontWeight = FontWeight.SemiBold)
                    SettingsHint("Lance Syncthing sans rien synchroniser et regarde quels appareils (ton NAS) répondent, et comment. Jusqu'à 90 s.")
                    if (testing) CircularProgressIndicator()
                    testResult?.let { r ->
                        r.onSuccess { lines -> lines.forEach { Text("✓ $it", style = MaterialTheme.typography.bodySmall) } }
                        r.onFailure { Text(it.message ?: "Échec", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                    OutlinedButton(enabled = !testing && vm.stAvailable, onClick = {
                        testing = true
                        testResult = null
                        scope.launch {
                            testResult = vm.testSyncthingConnection()
                            testing = false
                        }
                    }) { Text("Tester") }
                    SettingsHint("Pour vérifier une paire de bout en bout (fichier témoin envoyé puis supprimé), ouvre la paire › « Tester la synchro ».")
                }

                SectionTitle("Paires")
                SettingsCard {
                    val stPairs = pairs.filter { it.isSyncthing }
                    if (stPairs.isEmpty()) SettingsHint("Aucune paire Syncthing.")
                    stPairs.forEach { Text("• ${it.name} : ${vm.describeSyncthing(it)}", style = MaterialTheme.typography.bodySmall) }
                    OutlinedButton(onClick = { newPair = true; selected = folders.map { it.id }.toSet() }) { Text("Nouvelle paire Syncthing") }
                }

                SectionTitle("Oublier")
                SettingsCard {
                    SettingsHint("Efface l'identité et la configuration Syncthing de Synchrotron. Les fichiers ne sont pas touchés.")
                    OutlinedButton(onClick = { confirmForget = true }) { Text("Oublier la configuration") }
                }
            }
            SettingsHint("Syncthing ${BuildConfig.SYNCTHING_VERSION} embarqué. Il ne tourne que pendant une synchro, puis s'arrête.")
            Gap(32)
        }
    }

    if (askPassword) {
        var password by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { askPassword = false },
            title = { Text("Archive protégée") },
            text = {
                Column {
                    Text(
                        if (wrongPassword) "Mot de passe incorrect, réessaie." else "Entre le mot de passe de sauvegarde choisi dans l'app Syncthing.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        password, { password = it }, singleLine = true, label = { Text("Mot de passe") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            },
            confirmButton = { TextButton(enabled = password.isNotEmpty() && !reading, onClick = { read(password) }) { Text("Ouvrir") } },
            dismissButton = { TextButton(onClick = { askPassword = false }) { Text("Annuler") } },
        )
    }

    if (newPair) {
        AlertDialog(
            onDismissRequest = { newPair = false },
            title = { Text("Nouvelle paire Syncthing") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(name, { name = it }, label = { Text("Nom") }, singleLine = true)
                    Gap(8)
                    SyncthingFolderChecklist(folders, selected, vm::stDeviceName) { selected = it.toSet() }
                }
            },
            confirmButton = {
                TextButton(enabled = selected.isNotEmpty(), onClick = {
                    newPair = false
                    scope.launch { onPairCreated(vm.createSyncthingPair(folders.map { it.id }.filter { it in selected }, name)) }
                }) { Text("Créer") }
            },
            dismissButton = { TextButton(onClick = { newPair = false }) { Text("Annuler") } },
        )
    }

    if (confirmForget) {
        ConfirmDialog(
            "Oublier la configuration Syncthing ?",
            "Les paires Syncthing ne pourront plus se synchroniser jusqu'à un nouvel import. Les fichiers restent intacts.",
            "Oublier", onConfirm = { confirmForget = false; scope.launch { vm.forgetSyncthing() } },
            onDismiss = { confirmForget = false }, destructive = true,
        )
    }
}

@Composable
private fun ImportPreview(
    p: SyncthingImport, selected: Set<String>, onSelect: (Set<String>) -> Unit,
    name: String, onName: (String) -> Unit,
) {
    SectionTitle("Configuration trouvée")
    SettingsCard {
        Text("Identité", fontWeight = FontWeight.SemiBold)
        Text(p.deviceId, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        Text("Appareils", fontWeight = FontWeight.SemiBold)
        p.devices.forEach { Text("• ${it.name.ifBlank { it.id.take(7) }}  (${it.id.take(7)})", style = MaterialTheme.typography.bodySmall) }
        if (!p.hasDatabase) SettingsHint("Pas de base Syncthing dans l'archive : la première synchro relira tous les fichiers (plus longue, rien n'est perdu).")
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Arrête l'app Syncthing après l'import", fontWeight = FontWeight.SemiBold)
            Text(
                "Synchrotron prend la même identité : si l'app Syncthing tourne encore sur ce téléphone, le NAS verrait deux fois " +
                    "le même appareil. Désactive-la ou désinstalle-la une fois la première synchro réussie.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    SectionTitle("Dossiers de la paire")
    OutlinedTextField(name, onName, label = { Text("Nom de la paire") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Gap(8)
    SettingsHint("Les dossiers cochés forment une seule paire dans Synchrotron. Côté NAS, chacun reste le dossier Syncthing qu'il est déjà.")
    val names = p.devices.associate { it.id to it.name.ifBlank { it.id.take(7) } }
    SyncthingFolderChecklist(p.folders, selected, { names[it] ?: it.take(7) }) { onSelect(it.toSet()) }
}

/**
 * What a Syncthing pair needs before its folders: an identity for this phone (imported from the
 * Syncthing app, or a new one) and the NAS as a device. Shown on a new Syncthing pair and in the
 * Syncthing settings.
 */
@Composable
fun SyncthingSetup(vm: AppViewModel, onImport: (() -> Unit)?) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val imported by vm.stImported.collectAsState()
    val devices by vm.stDevices.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    if (!imported) {
        SectionTitle("Identité Syncthing de ce téléphone")
        SettingsCard {
            SettingsHint(
                "Reprends celle de l'app Syncthing (config.zip : mêmes clés, mêmes dossiers, rien à refaire sur le NAS), " +
                    "ou crée une identité neuve : le NAS devra alors ajouter ce téléphone comme nouvel appareil.",
            )
            if (onImport != null) Button(onClick = onImport) { Text("Importer config.zip") }
            OutlinedButton(enabled = !busy && vm.stAvailable, onClick = {
                busy = true
                scope.launch {
                    vm.generateSyncthing().onFailure { error = it.message }
                    busy = false
                }
            }) { Text("Créer une nouvelle identité") }
            if (busy) CircularProgressIndicator()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        return
    }

    SectionTitle("Ce téléphone")
    SettingsCard {
        val me = vm.stDeviceId().orEmpty()
        Text(me, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        SettingsHint("ID de ce téléphone. Sur le NAS : Ajouter un appareil, colle cet ID (ou accepte le bandeau « nouvel appareil » à la première connexion).")
        OutlinedButton(onClick = {
            context.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("ID Syncthing", me))
        }) { Text("Copier l'ID") }
    }

    SectionTitle("NAS")
    SettingsCard {
        if (devices.isEmpty()) SettingsHint("Aucun appareil. Ajoute ton NAS avec son ID (Syncthing sur le NAS › Actions › Afficher l'ID).")
        devices.forEach { Text("• ${it.name.ifBlank { it.id.take(7) }}  (${it.id.take(7)})", style = MaterialTheme.typography.bodySmall) }
        var idText by remember { mutableStateOf("") }
        var name by remember { mutableStateOf(if (devices.isEmpty()) "NAS" else "") }
        OutlinedTextField(idText, { idText = it }, label = { Text("ID de l'appareil") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
        OutlinedTextField(name, { name = it }, label = { Text("Nom") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(enabled = idText.isNotBlank(), onClick = {
            scope.launch {
                vm.addSyncthingDevice(idText, name).onSuccess { idText = ""; name = ""; error = null }.onFailure { error = it.message }
            }
        }) { Text("Ajouter l'appareil") }
    }
}
