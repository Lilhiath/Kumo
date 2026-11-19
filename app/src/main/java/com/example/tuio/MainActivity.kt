package com.example.tuio

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import com.example.tuio.data.TuIoRepository
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.appcompat.app.AppCompatActivity
import com.example.tuio.invite.Invite
import com.example.tuio.net.Notifier
import com.example.tuio.ui.TuIoRoot
import com.example.tuio.ui.theme.TuIoTheme
import com.example.tuio.security.IncognitoKeyboard
import com.example.tuio.security.hideFromNonAccessibilityTools

/**
 * AppCompatActivity (una FragmentActivity): BiometricPrompt richiede FragmentActivity e AppCompat
 * permette di cambiare la lingua dell'app anche su Android < 13.
 */
class MainActivity : AppCompatActivity() {

    /** Invito (kumo://i/...) aperto da SMS o da un'altra app, in attesa di essere gestito. */
    private var pendingInviteLink by mutableStateOf<String?>(null)

    /** Chat da aprire (tocco su una notifica). */
    private var pendingChatId by mutableStateOf<Long?>(null)

    private val appLock get() = (application as TuIoApp).container.appLock

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Niente screenshot, registrazioni schermo o anteprime nelle app recenti. Solo nella build
        // di debug sono permessi, per fare gli screenshot e il video richiesti da Google Play.
        if (!BuildConfig.DEBUG) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        // Barre di sistema scure con icone chiare, coerenti con il tema.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        if (savedInstanceState == null) handleIntent(intent)
        // Le chat non si leggono con finti servizi di accessibilità (Android 14+).
        window.decorView.hideFromNonAccessibilityTools()

        setContent {
            TuIoTheme {
                // Tastiera in incognito in tutta l'app: non impara e non salva ciò che scrivi.
                IncognitoKeyboard {
                    TuIoRoot(
                        pendingInviteLink = pendingInviteLink,
                        onInviteLinkConsumed = { pendingInviteLink = null },
                        pendingChatId = pendingChatId,
                        onChatConsumed = { pendingChatId = null },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        com.example.tuio.net.AppVisibility.set(true)
        appLock.onAppForeground()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            com.example.tuio.net.AppVisibility.set(false)
            appLock.onAppBackground()
            // Le anteprime decifrate non restano in memoria con l'app in background.
            runCatching { (application as TuIoApp).container.attachments.clearThumbnails() }
        }
    }

    private fun handleIntent(intent: Intent) {
        // Invito kumo://i/… (o il vecchio tuio://i/…) toccato in un SMS o in un'altra app.
        intent.dataString?.takeIf { intent.action == Intent.ACTION_VIEW && Invite.parse(it) != null }
            ?.let { pendingInviteLink = it }
        // "Condividi → Kumo" da un'altra app: si sceglie poi la chat (vedi ShareTargetScreen).
        parseShare(intent)?.let { (application as TuIoApp).container.pendingShare.value = it }
        // Apertura di una chat: solo dalle nostre notifiche (vedi Notifier.LAUNCH_TOKEN).
        if (intent.getStringExtra(EXTRA_LAUNCH_TOKEN) == Notifier.LAUNCH_TOKEN) {
            intent.getLongExtra(EXTRA_CONTACT_ID, -1).takeIf { it > 0 }?.let { pendingChatId = it }
            // "Rispondi" nella notifica di chiamata: risponde la schermata di chiamata (che chiede
            // il microfono se manca).
            if (intent.getBooleanExtra(EXTRA_CALL_ANSWER, false)) {
                (application as TuIoApp).container.connections.calls?.answerRequested?.value = true
            }
        }
    }

    /**
     * Contenuto condiviso da un'altra app. Controlli di sicurezza:
     * - solo file offerti tramite content:// (mai percorsi file:// diretti);
     * - mai i file di Kumo stessa (il nostro FileProvider): un'app malevola non può farci inviare
     *   per sbaglio i nostri file interni;
     * - al massimo [MAX_SHARED_FILES] file e un testo non più lungo di un messaggio.
     */
    private fun parseShare(intent: Intent): SharePayload? {
        val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
        if (intent.action != Intent.ACTION_SEND && !multiple) return null
        val streams: List<Uri> = if (multiple) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        }
        val uris = streams.filter { uri ->
            uri.scheme == ContentResolver.SCHEME_CONTENT && !isOwnProvider(uri)
        }.distinct().take(MAX_SHARED_FILES)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()
            ?.take(TuIoRepository.MAX_TEXT_CHARS)?.takeIf { it.isNotBlank() }
        if (uris.isEmpty() && text == null) return null
        return SharePayload(text, uris)
    }

    /**
     * Il file appartiene a un provider di Kumo stessa? Android accetta anche "0@autorità" (utente
     * 0) e le maiuscole: si confronta con tutte le autorità dei provider di Kumo (anche quelli
     * aggiunti dalle librerie), senza "utente@" e senza distinguere maiuscole.
     * Nel dubbio (autorità mancante o errore) il file si rifiuta.
     */
    private fun isOwnProvider(uri: Uri): Boolean {
        val authority = uri.authority?.substringAfterLast('@')?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val own = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_PROVIDERS).providers.orEmpty()
                .flatMap { it.authority.orEmpty().split(';') }
        }.getOrNull() ?: return true
        return own.any { it.trim().equals(authority, ignoreCase = true) }
    }

    companion object {
        private const val MAX_SHARED_FILES = 10
        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_LAUNCH_TOKEN = "launch_token"
        const val EXTRA_CALL_ANSWER = "call_answer"
    }
}
