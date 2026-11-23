package com.example.tuio.ui.settings

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import com.example.tuio.R

/**
 * Lingua dell'app. Di default segue quella del telefono (se non è tra quelle disponibili si usa
 * l'inglese); l'utente può sceglierne un'altra. Su Android 13+ la scelta è condivisa con le
 * impostazioni di sistema (Impostazioni → App → Kumo → Lingua).
 */
object AppLanguage {
    /** Lingue disponibili, ciascuna con il nome nella propria lingua. */
    val available = listOf(
        "en" to "English",
        "it" to "Italiano",
        "es" to "Español",
        "fr" to "Français",
        "de" to "Deutsch",
        "pt" to "Português",
    )

    /** Codice della lingua scelta nell'app, oppure null se segue il telefono. */
    fun current(): String? {
        val locales = AppCompatDelegate.getApplicationLocales()
        return if (locales.isEmpty) null else locales[0]?.language
    }

    /** Imposta la lingua (null = lingua del telefono). L'interfaccia si aggiorna da sola. */
    fun set(tag: String?) {
        AppCompatDelegate.setApplicationLocales(
            if (tag == null) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(tag)
        )
    }

    fun displayName(tag: String?): String? = available.firstOrNull { it.first == tag }?.second

    /**
     * Context con la lingua scelta nell'app, per testi creati fuori da un'Activity (notifiche,
     * servizio, operazioni in background): su Android < 13 il context dell'applicazione userebbe
     * sempre la lingua del telefono.
     */
    fun localized(context: Context): Context {
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return context
        val config = Configuration(context.resources.configuration)
        config.setLocales(LocaleList.forLanguageTags(locales.toLanguageTags()))
        return context.createConfigurationContext(config)
    }
}

/** Pulsante compatto "🌐 Lingua" (usato al primo avvio). */
@Composable
fun LanguageButton() {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        androidx.compose.material3.Icon(
            SettingsIcons.Language, contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
        Text(AppLanguage.displayName(AppLanguage.current()) ?: stringResource(R.string.language_system))
    }
    if (open) LanguageDialog(onDismiss = { open = false })
}

/** Pagina "Lingua" delle Impostazioni: l'elenco delle lingue, si tocca quella voluta. */
@Composable
fun LanguageList() {
    val current = AppLanguage.current()
    val options = listOf<Pair<String?, String>>(null to stringResource(R.string.language_system)) + AppLanguage.available
    Column {
        options.forEach { (tag, name) ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { AppLanguage.set(tag) }
                    .padding(vertical = 10.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = tag == current, onClick = null)
                Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 18.dp))
            }
        }
    }
}

@Composable
private fun LanguageDialog(onDismiss: () -> Unit) {
    val current = AppLanguage.current()
    val options = listOf<Pair<String?, String>>(null to stringResource(R.string.language_system)) + AppLanguage.available
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.language_title)) },
        text = {
            Column {
                options.forEach { (tag, name) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onDismiss(); AppLanguage.set(tag) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = tag == current, onClick = null)
                        Text(name, modifier = Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}
