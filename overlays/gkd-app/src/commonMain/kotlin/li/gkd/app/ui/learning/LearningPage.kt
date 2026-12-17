package li.gkd.app.ui.learning

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import li.gkd.app.resources.*
import li.gkd.app.ui.MainViewModel
import li.gkd.app.ui.component.*
import li.gkd.app.ui.navigation.OnRouteRemoved
import org.jetbrains.compose.resources.stringResource

@Composable
fun LearningPage() {
    val vm = viewModel { LearningViewModel() }
    OnRouteRemoved(vm::close)
    val fields by vm.fields.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val drafts by vm.drafts.collectAsStateWithLifecycle()
    val selected by vm.selected.collectAsStateWithLifecycle()
    val outcome by vm.outcome.collectAsStateWithLifecycle()
    val savedDraftId by vm.savedDraftId.collectAsStateWithLifecycle()
    val listError by vm.listError.collectAsStateWithLifecycle()
    val tokenField by vm.tokenBudgetField.collectAsStateWithLifecycle()
    val savingDraft by vm.savingDraft.collectAsStateWithLifecycle()
    val fixture by vm.fixture.collectAsStateWithLifecycle()
    val results by vm.results.collectAsStateWithLifecycle()
    var group by remember { mutableStateOf("") }
    var rule by remember { mutableStateOf("") }
    val navigator = MainViewModel.requireCurrent().navigator
    GkScaffold(topBar = {
        GkTopAppBar(title = { Text(stringResource(Res.string.learning_title)) }, navigationIcon = {
            TextButton(onClick = { vm.close(); navigator.pop() }) { Text(stringResource(Res.string.learning_back)) }
        })
    }) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(Res.string.learning_boundary))
            val labels = listOf(Res.string.learning_package, Res.string.learning_activity,
                Res.string.learning_version, Res.string.learning_sample, Res.string.learning_endpoint,
                Res.string.learning_model, Res.string.learning_key)
            labels.forEachIndexed { index, label ->
                OutlinedTextField(value = fields[index], onValueChange = { vm.setField(index, it) },
                    label = { Text(stringResource(label)) }, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy, singleLine = index != 3,
                    visualTransformation = if (index == 6) PasswordVisualTransformation() else VisualTransformation.None)
            }
            Text(stringResource(Res.string.learning_budget))
            Row {
                listOf("max_tokens", "max_completion_tokens").forEach { field ->
                    FilterChip(selected = tokenField == field, onClick = { vm.setTokenBudgetField(field) },
                        enabled = !busy, label = { Text(field) })
                }
            }
            SelectionContainer { Text(vm.budgetText, style = MaterialTheme.typography.bodySmall) }
            Button(onClick = vm::prepare, enabled = !busy) { Text(stringResource(Res.string.learning_preview)) }
            preview?.let { p ->
                Text(stringResource(Res.string.learning_outbound))
                SelectionContainer { Text("${p.endpoint}\n${p.model}\n${p.target}\n${p.payload}\n${p.payload.toByteArray().size} bytes") }
                Button(onClick = vm::submit, enabled = !busy) { Text(stringResource(Res.string.learning_submit)) }
            }
            if (busy) {
                if (savingDraft) Text(stringResource(Res.string.learning_saving))
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Button(onClick = vm::cancel) { Text(stringResource(Res.string.learning_cancel)) }
            }
            if (outcome.isNotBlank()) Text(stringResource(Res.string.learning_result, outcome))
            if (outcome == "REQUEST_CANCELLED_DRAFT_POSSIBLE") Text(stringResource(Res.string.learning_cancel_saved))
            savedDraftId?.let { Text(stringResource(Res.string.learning_saved_id, it)) }
            if (listError.isNotBlank()) Text(stringResource(Res.string.learning_list_error, listError))
            Text(stringResource(Res.string.learning_drafts), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = vm::refresh) { Text(stringResource(Res.string.learning_refresh)) }
            if (drafts == null) CircularProgressIndicator()
            drafts?.forEach { load ->
                load.candidate?.let { record ->
                    TextButton(onClick = { vm.select(load) }) { Text("${record.id} / ${record.revision} / ${record.state}") }
                }
            }
            selected?.let { load ->
                load.candidate?.let { record ->
                    SelectionContainer { Text("${record.id}\n${record.revision}\n${record.ruleHash}\n${record.target}\n${record.proposal}") }
                    if (load.recoveredFromBackup) Text(stringResource(Res.string.learning_recovery))
                    Text(stringResource(Res.string.learning_fixture_help))
                    OutlinedTextField(value = fixture, onValueChange = vm::setFixture,
                        label = { Text(stringResource(Res.string.learning_fixture)) }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = group, onValueChange = { group = it }, label = { Text("groupKey") })
                    OutlinedTextField(value = rule, onValueChange = { rule = it }, label = { Text("ruleKey") })
                    Button(onClick = { vm.observe(group, rule) }, enabled = !load.recoveredFromBackup) {
                        Text(stringResource(Res.string.learning_observe))
                    }
                    TextButton(onClick = vm::stopObservation) { Text(stringResource(Res.string.learning_stop)) }
                    results.forEach { result -> SelectionContainer { Text(result.toString()) } }
                }
            }
            GkPageBottomSpace()
        }
    }
}
