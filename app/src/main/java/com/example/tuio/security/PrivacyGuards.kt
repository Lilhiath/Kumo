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
 * Incognito keyboard (like Signal): for ALL of Kumo's text fields the keyboard is asked not to
 * learn or store what we type (no personalized suggestions built from messages, no dictionary or
 * history in the keyboard's cloud). Reputable keyboards, such as Gboard and SwiftKey, honor it.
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
 * Content hidden from accessibility services that are not real accessibility tools
 * (Android 14+). Malicious apps posing as "accessibility" to read the screen (the banking-trojan
 * trick) can no longer see the chats; real screen readers (TalkBack, Select to Speak...) keep
 * working normally.
 */
fun View.hideFromNonAccessibilityTools() {
    if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
}
