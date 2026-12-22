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
 * AppCompatActivity (a FragmentActivity): BiometricPrompt requires a FragmentActivity, and AppCompat
 * allows changing the app language on Android < 13 too.
 */
class MainActivity : AppCompatActivity() {

    /** Invite (kumo://i/...) opened from an SMS or another app, waiting to be handled. */
    private var pendingInviteLink by mutableStateOf<String?>(null)

    /** Chat to open (tap on a notification). */
    private var pendingChatId by mutableStateOf<Long?>(null)

    private val appLock get() = (application as TuIoApp).container.appLock

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, screen recordings or previews in recent apps. Allowed only in the debug
        // build, to take the screenshots and the video required by Google Play.
        if (!BuildConfig.DEBUG) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        // Dark system bars with light icons, consistent with the theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        if (savedInstanceState == null) handleIntent(intent)
        // Chats cannot be read by fake accessibility services (Android 14+).
        window.decorView.hideFromNonAccessibilityTools()

        // The phone's Keystore can't protect a new key: Kumo doesn't start (no account with
        // unprotected keys) and says that the phone is the problem, with what to try.
        val keystoreBroken = runCatching { (application as TuIoApp).container.vault.open() }
            .exceptionOrNull() is com.example.tuio.crypto.KeystoreUnavailableException

        setContent {
            TuIoTheme {
                if (keystoreBroken) {
                    com.example.tuio.ui.KeystoreErrorScreen(
                        onRetry = { recreate() },
                        onScreenLock = {
                            runCatching { startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) }
                                .onFailure { runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) } }
                        },
                    )
                    return@TuIoTheme
                }
                // Incognito keyboard across the whole app: it neither learns nor stores what you type.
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
            // Closed (back / swiped from recents) or screen off: lock now, no grace time.
            val screenOff = !(getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive
            if (isFinishing || screenOff) appLock.lockNow()
            // Decrypted thumbnails don't stay in memory while the app is in the background.
            runCatching { (application as TuIoApp).container.attachments.clearThumbnails() }
        }
    }

    override fun onDestroy() {
        // Swiped away from recents: the activity was already stopped, so onStop didn't see it finishing.
        if (isFinishing && !isChangingConfigurations) appLock.lockNow()
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent) {
        // Invite kumo://i/… (or the old tuio://i/…) tapped in an SMS or another app.
        // Also the QR of Kumo desktop (https link /l# or kumo://l/) framed with the phone's camera:
        // it only opens the confirmation in Linked computers, nothing is linked without the user's OK.
        intent.dataString?.takeIf {
            intent.action == Intent.ACTION_VIEW && (Invite.parse(it) != null || com.example.tuio.link.LinkProtocol.Qr.parse(it) != null)
        }?.let { pendingInviteLink = it }
        // "Share → Kumo" from another app: the chat is chosen afterwards (see ShareTargetScreen).
        parseShare(intent)?.let { (application as TuIoApp).container.pendingShare.value = it }
        // Opening a chat: only from our own notifications (see Notifier.LAUNCH_TOKEN).
        if (intent.getStringExtra(EXTRA_LAUNCH_TOKEN) == Notifier.LAUNCH_TOKEN) {
            intent.getLongExtra(EXTRA_CONTACT_ID, -1).takeIf { it > 0 }?.let { pendingChatId = it }
            // "Answer" in the call notification: the call screen answers (and asks for the
            // microphone permission if missing).
            if (intent.getBooleanExtra(EXTRA_CALL_ANSWER, false)) {
                (application as TuIoApp).container.connections.calls?.answerRequested?.value = true
            }
        }
    }

    /**
     * Content shared from another app. Security checks:
     * - only files offered via content:// (never direct file:// paths);
     * - never Kumo's own files (our FileProvider): a malicious app cannot trick us into sending
     *   our internal files;
     * - at most [MAX_SHARED_FILES] files and a text no longer than one message.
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
     * Does the file belong to one of Kumo's own providers? Android also accepts "0@authority"
     * (user 0) and upper case: we compare against all of Kumo's provider authorities (including
     * those added by libraries), without "user@" and case-insensitively.
     * When in doubt (missing authority or error) the file is rejected.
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
