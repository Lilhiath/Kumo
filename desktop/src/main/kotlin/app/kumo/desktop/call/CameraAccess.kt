package app.kumo.desktop.call

import app.kumo.desktop.t

/**
 * Whether Windows lets Kumo use the camera (Settings > Privacy & security > Camera), like
 * [MicAccess] for the microphone: Kumo never changes the switches itself, it says which one is
 * off and opens that page of Settings.
 */
object CameraAccess {
    private val windows = System.getProperty("os.name").startsWith("Windows")
    /** Windows' settings page can be opened (other systems: no button). */
    val available: Boolean get() = windows

    fun block(): MicAccess.Block? = MicAccess.blockOf("webcam")

    fun describe(b: MicAccess.Block): String = when (b) {
        MicAccess.Block.DEVICE -> t("La fotocamera è disattivata in Windows per tutto il computer: può riattivarla solo un amministratore.")
        MicAccess.Block.USER -> t("L'accesso alla fotocamera è disattivato in Windows.")
        MicAccess.Block.DESKTOP_APPS -> t("Windows non lascia usare la fotocamera alle app desktop.")
    }

    /** The camera page of Windows Settings (nothing elsewhere). */
    fun openSettings(): Boolean = windows && MicAccess.open("ms-settings:privacy-webcam")
}
