package com.example.tuio.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import com.example.tuio.R
import com.example.tuio.ui.settings.LanguageButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Guida a pagine.
 * - Primo avvio: [onboarding] = true → mini guida di 3 pagine ([QUICK_GUIDE_PAGES]), poi l'ultima
 *   pagina chiede il nome e crea l'identità.
 * - Dal menu o dalle Impostazioni: guida completa ([GUIDE_PAGES]); l'ultima pagina la chiude.
 */
@Composable
fun GuideScreen(
    onboarding: Boolean,
    onFinish: (displayName: String) -> Unit,
) {
    val pages = if (onboarding) QUICK_GUIDE_PAGES else GUIDE_PAGES
    val pageCount = pages.size + if (onboarding) 1 else 0
    val pager = rememberPagerState { pageCount }
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    val isLast = pager.currentPage == pageCount - 1
    val onSetupPage = onboarding && pager.currentPage == pages.size

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Al primo avvio si può scegliere subito la lingua (di default quella del telefono).
                if (onboarding) LanguageButton() else Spacer(Modifier.height(48.dp))
                if (!isLast) {
                    TextButton(onClick = { scope.launch { pager.animateScrollToPage(pageCount - 1) } }) {
                        Text(stringResource(if (onboarding) R.string.action_skip else R.string.action_close))
                    }
                } else {
                    Spacer(Modifier.height(48.dp))
                }
            }

            HorizontalPager(state = pager, modifier = Modifier.weight(1f)) { index ->
                if (index < pages.size) {
                    GuidePageContent(pages[index])
                } else {
                    SetupPage(name = name, onNameChange = { name = it.take(40) })
                }
            }

            PageIndicator(count = pageCount, current = pager.currentPage)

            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } },
                    enabled = pager.currentPage > 0,
                ) { Text(stringResource(R.string.action_back)) }

                Button(
                    onClick = {
                        if (isLast) onFinish(name.trim())
                        else scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
                    },
                    enabled = !onSetupPage || name.isNotBlank(),
                ) {
                    Text(
                        stringResource(
                            when {
                                !isLast -> R.string.action_next
                                onboarding -> R.string.setup_create_identity
                                else -> R.string.action_got_it
                            }
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun GuidePageContent(page: GuidePage) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        GuideIcon(page.icon)
        Text(
            stringResource(page.title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(page.intro), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            stringArrayResource(page.points).forEach { point ->
                Row {
                    Text("•  ", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    Text(point, style = MaterialTheme.typography.bodyMedium)
                }
            }
            page.warning?.let {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    Text(stringResource(it), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
            page.note?.let {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    Text(stringResource(it), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SetupPage(name: String, onNameChange: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        GuideIcon(com.example.tuio.ui.settings.SettingsIcons.Key)
        Text(
            stringResource(R.string.setup_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.setup_intro), textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = name,
            onValueChange = onNameChange,
            label = { Text(stringResource(R.string.setup_name_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Words,
                imeAction = ImeAction.Done,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(R.string.setup_keys_note),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        // Nuovo telefono? Si può ripartire da un backup cifrato invece di creare una nuova identità.
        com.example.tuio.ui.settings.RestoreFromBackupButton()
    }
}

/** Icona lineare della pagina, in un cerchio tenue con il colore principale. */
@Composable
private fun GuideIcon(icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Box(
        Modifier
            .padding(top = 8.dp, bottom = 16.dp)
            .size(88.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp))
    }
}

@Composable
private fun PageIndicator(count: Int, current: Int) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        repeat(count) { i ->
            Box(
                Modifier
                    .padding(3.dp)
                    .size(if (i == current) 10.dp else 7.dp)
                    .clip(CircleShape)
                    .background(
                        if (i == current) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant
                    )
            )
        }
    }
}
