package com.example.tuio.security

import android.os.Build
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest

/**
 * Tastiera in incognito (come Signal): a TUTTI i campi di testo di Kumo si chiede alla tastiera di
 * non imparare e non salvare quello che scriviamo (niente suggerimenti personalizzati costruiti sui
 * messaggi, niente dizionario o cronologia nel cloud della tastiera). Le tastiere serie, come Gboard
 * e SwiftKey, lo rispettano.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun IncognitoKeyboard(content: @Composable () -> Unit) {
    InterceptPlatformTextInput(
        interceptor = { request, nextHandler ->
            val incognito = object : PlatformTextInputMethodRequest {
                override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
                    val connection = request.createInputConnection(outAttributes)
                    outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    return connection
                }
            }
            nextHandler.startInputMethod(incognito)
        },
        content = content,
    )
}

/**
 * Contenuto nascosto ai servizi di accessibilità che non sono veri strumenti di accessibilità
 * (Android 14+). Le app malevole che si spacciano per \"accessibilità\" per leggere lo schermo
 * (il trucco dei trojan bancari) non vedono più le chat; i lettori di schermo veri (TalkBack,
 * Select to Speak...) continuano a funzionare normalmente.
 */
fun View.hideFromNonAccessibilityTools() {
    if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
}
