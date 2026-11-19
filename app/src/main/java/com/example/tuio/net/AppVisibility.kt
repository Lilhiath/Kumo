package com.example.tuio.net

/**
 * L'app è sullo schermo (in primo piano) o no. Con l'app aperta i collegamenti con i contatti
 * restano attivi più a lungo, così i messaggi di una conversazione arrivano subito senza dover
 * ricostruire ogni volta il percorso Tor; in background si chiudono presto per la batteria.
 */
object AppVisibility {
    @Volatile var foreground: Boolean = false
        private set

    fun set(visible: Boolean) {
        foreground = visible
    }
}
