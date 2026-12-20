package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** A page of the guide: [warning] = red box, [note] = neutral box (as in the phone app's guide). */
class GuidePage(val title: String, val intro: String, val points: List<String>, val warning: String? = null, val note: String? = null)

/**
 * The guide of Kumo for computers: the phone app's guide (res/values-it/strings_guide.xml) told
 * for the computer. Only what the computer really does: no PIN, backup or calls here.
 */
val GUIDE_PAGES = listOf(
    GuidePage(
        "Benvenuto in Kumo",
        "La messaggistica pensata prima di tutto per la sicurezza. Solo tu e chi ti scrive: nessun altro in mezzo, nemmeno noi.",
        listOf(
            "Nessun server: i messaggi vanno direttamente da questo computer al dispositivo del tuo contatto, attraverso Tor.",
            "Nessun account, email o registrazione: l'identità del computer è una chiave crittografica creata qui.",
            "Cifratura end-to-end di tutto ciò che scambi e cifratura completa dei dati sul computer.",
        ),
    ),
    GuidePage(
        "Computer e telefono",
        "Su questo computer Kumo può fare due cose, anche insieme, ognuna nella sua scheda in alto.",
        listOf(
            "ACCOUNT DEL COMPUTER: un Kumo indipendente, con un'identità sua e i suoi contatti. Funziona anche a telefono spento. I contatti lo aggiungono con un invito, come un telefono.",
            "TELEFONO COLLEGATO: il computer mostra le chat del tuo telefono e ti fa scrivere da qui. Le chat restano sul telefono, che deve essere acceso e connesso. Si collega con il QR, da Impostazioni → Computer collegati sul telefono.",
            "Ne hai solo una? La scheda + in alto aggiunge l'altra. Al massimo un account e un telefono per computer.",
            "L'account del computer e quello del telefono sono due identità separate: i contatti dell'uno non vedono quelli dell'altro.",
            "Puoi scollegare il computer dal telefono (pulsante Scollega) o dal telefono stesso: il computer dimentica il telefono e le chat spariscono da qui.",
        ),
    ),
    GuidePage(
        "Davvero senza server",
        "Le app di messaggistica tradizionali fanno passare i messaggi dai loro server. Kumo no.",
        listOf(
            "Non esiste un archivio centrale dei messaggi da attaccare, rubare o consegnare a terzi.",
            "Non esiste una rubrica centrale: nessuno sa chi sono i tuoi contatti.",
            "Se un giorno Kumo sparisse, la tua app continuerebbe a funzionare.",
        ),
    ),
    GuidePage(
        "Cifrato ovunque",
        "Messaggi, foto e file sono cifrati su questo computer e possono essere decifrati solo dal destinatario.",
        listOf(
            "In viaggio: ogni connessione usa il protocollo Noise con chiavi nuove ogni volta (forward secrecy) e uno scambio di chiavi post-quantum (X25519 + ML-KEM-768) con chi ha Kumo aggiornato.",
            "Sul computer: database e allegati cifrati con AES-256. La chiave principale è protetta dal sistema per il tuo utente (Windows DPAPI, il portachiavi su Linux): copiando la cartella di Kumo su un altro computer o un altro utente, i file restano illeggibili.",
            "Versione portatile (ZIP / tar.gz): i dati stanno nella cartella KumoData accanto all'app e sono protetti da una passphrase che scegli tu, così puoi usarla da una chiavetta USB.",
            "I messaggi eliminati vengono cancellati davvero: nel database il testo viene sovrascritto e gli allegati eliminati.",
            "A differenza del telefono, sul computer Kumo non può impedire gli screenshot: chi usa questo computer con il tuo utente vede ciò che vedi tu.",
        ),
        warning = "Se perdi questo computer o la passphrase della versione portatile, identità e messaggi dell'account del computer non sono recuperabili: è il prezzo della sicurezza totale.",
    ),
    GuidePage(
        "Come collegarti in sicurezza",
        "Per chattare con qualcuno dovete scambiarvi le chiavi una sola volta.",
        listOf(
            "Tocca \"Invita\": Kumo crea un invito (QR e link). Mandalo alla persona come preferisci, o fagli inquadrare il QR. Vale una sola volta e scade dopo 48 ore.",
            "Hai ricevuto un invito? \"Ho un invito\" e incollalo: il contatto compare nell'elenco.",
            "L'invito contiene solo dati pubblici, ma per essere certi che nessuno si sia messo in mezzo confrontate poi il codice di sicurezza.",
            "Inviti mandati alla persona sbagliata? Impostazioni → Privacy → Annulla.",
        ),
    ),
    GuidePage(
        "Il codice di sicurezza",
        "Ogni chat ha un codice che è IDENTICO sui due dispositivi solo se nessuno ha manomesso le chiavi.",
        listOf(
            "Aprendo la chat, clicca 🛡 in alto (Codice di sicurezza).",
            "Sentite il contatto come volete e confrontate il codice: deve essere uguale e nello stesso ordine.",
            "Se NON coincide, non scrivere nulla di importante: qualcuno potrebbe intercettarvi. Rifate il collegamento con un nuovo invito.",
        ),
    ),
    GuidePage(
        "Sempre invisibile",
        "L'account del computer usa sempre e solo Tor, come la modalità Invisibile del telefono.",
        listOf(
            "Nessuno, nemmeno il contatto, vede l'indirizzo IP di questo computer o sa con chi parli.",
            "Il computer non fa mai connessioni dirette: su una rete di lavoro o condivisa il tuo IP non esce.",
            "All'avvio Kumo si collega a Tor (da pochi secondi a un minuto). La barra in basso mostra lo stato di Tor; il pallino accanto al nome è verde quando i contatti possono raggiungerti, arancio mentre si collega, rosso se c'è un problema (passa il mouse sopra per sapere quale).",
            "Un indirizzo appena pubblicato può impiegare alcuni minuti per farsi trovare: è normale che il pallino resti arancio per un po' al primo avvio.",
        ),
    ),
    GuidePage(
        "Bridge di Tor",
        "Alcune reti (uffici, scuole, alcuni Paesi) bloccano Tor. I bridge lo aggirano.",
        listOf(
            "Impostazioni → Rete Tor → Bridge, oppure il pulsante Bridge nella barra in basso.",
            "Snowflake e obfs4 sono già inclusi; puoi anche incollare bridge tuoi, per esempio da bridges.torproject.org.",
            "Scelti i bridge, Kumo non si collega mai a Tor senza: se non funzionano, aspetta invece di passare in chiaro.",
        ),
        note = "Usa i bridge solo se ti servono: senza, Tor si collega più in fretta.",
    ),
    GuidePage(
        "Decidi tu chi ti scrive",
        "Solo chi ha scambiato le chiavi con te può raggiungerti.",
        listOf(
            "Le notifiche del computer mostrano solo chi ti ha scritto, mai il testo.",
            "Spunte: ✓ inviato ma non ancora letto, ✓✓ blu letto. Le conferme di lettura sono spente di base: le accendi in Impostazioni → Privacy.",
            "Nei gruppi, chi non è tuo contatto può scriverti in privato solo se entrambi chiedete di aggiungervi.",
            "Non vuoi più un contatto? Apri la chat → Elimina.",
        ),
    ),
    GuidePage(
        "Foto, video e file",
        "Dentro Kumo i file restano sempre cifrati.",
        listOf(
            "File fino a 100 MB: graffetta 📎 accanto al campo di testo. Le foto si vedono in anteprima, i vocali si ascoltano direttamente nella chat.",
            "Messaggi vocali: con il campo di testo vuoto clicca il microfono, parla, poi Invia o Annulla.",
            "Video (MP4, MOV, 3GP): ▶ Guarda li riproduce dentro Kumo, anche quelli del telefono collegato e i video «visualizza una volta». Il video viene decifrato solo in memoria, mai scritto in chiaro sul disco.",
            "I video li decodifica un piccolo programma separato (FFmpeg ridotto al minimo) chiuso in una sandbox: niente rete, niente accesso ai tuoi file, nessun altro programma. Se un video fatto apposta per attaccare lo mandasse in crash o ne prendesse il controllo, non troverebbe le chat né le chiavi. Su Linux serve bubblewrap (incluso come dipendenza nel pacchetto .deb); senza, i video si possono solo salvare.",
            "Nei gruppi, il pulsante 📊 crea un sondaggio.",
            "Foto profilo (facoltativa): Impostazioni → Profilo. La vedono solo i tuoi contatti; se la rimuovi sparisce anche da loro.",
        ),
        warning = "I file che salvi sul computer (\"Salva…\") ESCONO da Kumo e NON sono più cifrati: altri programmi, backup o chi usa il computer potrebbero vederli. Programmi e script ricevuti vanno aperti solo se ti fidi: Kumo ti avvisa prima di salvarli.",
    ),
    GuidePage(
        "Gruppi",
        "Gruppi fino a 20 persone, sempre senza server: ogni messaggio è cifrato, firmato da chi lo scrive e viaggia solo tramite Tor.",
        listOf(
            "\"Nuovo gruppo\": scegli un nome e i contatti da invitare. Gli invitati entrano solo se accettano. Chi crea il gruppo ne è l'amministratore.",
            "Solo gli amministratori aggiungono membri, nominano altri amministratori o rimuovono qualcuno. Tutti possono uscire.",
            "I membri si passano i messaggi a vicenda: arrivano a tutti anche se chi li ha scritti va offline, e nessuno può modificare o inventare messaggi di altri.",
            "Sondaggi (📊 nella chat del gruppo): domanda e opzioni sono firmate da chi le scrive; i voti sono visibili a tutti i membri.",
        ),
    ),
    GuidePage(
        "Kumo in background",
        "Per ricevere, Kumo deve essere aperto: chiudendo la finestra puoi lasciarlo attivo.",
        listOf(
            "Alla prima chiusura Kumo ti chiede se chiudersi del tutto o restare attivo nell'area di notifica, vicino all'orologio. Se resta attivo, i messaggi continuano ad arrivare e ricevi le notifiche.",
            "Clic sull'icona di Kumo vicino all'orologio per riaprire la finestra; tasto destro per uscire o cambiare la scelta. Si cambia anche in Impostazioni → Quando chiudi la finestra.",
            "Le schede lavorano insieme: anche quella che non stai guardando riceve i messaggi e ti avvisa.",
        ),
    ),
    GuidePage(
        "Messaggi e Cassaforte",
        "Passa con il mouse su un messaggio e clicca ⋯ per le altre azioni.",
        listOf(
            "Modifica i tuoi messaggi o eliminali per tutti; fissane uno in alto nella chat; inoltralo a un'altra chat o alla Cassaforte.",
            "⏱ accanto al campo di testo: i messaggi spariscono il tempo scelto dopo la lettura, da entrambe le parti. Dallo stesso menu puoi programmare l'invio a un'ora precisa (parte se Kumo è aperto, anche nell'area di notifica).",
            "Foto «visualizza una volta»: si aprono una volta sola e poi spariscono; non si possono salvare né inoltrare.",
            "Quello che stai scrivendo resta come bozza, anche se chiudi Kumo.",
            "La Cassaforte (nell'elenco delle chat) è il tuo blocco note privato: testi, foto e file restano cifrati solo su questo computer e non vengono mai inviati.",
            "📍 accanto al campo di testo invia una posizione: cerca un indirizzo o sposta la mappa (sul computer non c'è il GPS). Mappa e ricerca arrivano da OpenStreetMap solo attraverso Tor e restano in memoria; la posizione arriva cifrata solo a chi è nella chat e non si può modificare.",
            "🎨 in alto nella chat sceglie lo sfondo, per quella chat o per tutte; dalle Impostazioni anche per l'elenco chat. Puoi usare un'immagine del computer o una foto della chat (⋯ > Usa come sfondo). Gli sfondi restano cifrati su questo computer e non vengono inviati.",
        ),
        note = "Nei gruppi, per ora, sul computer ci sono risposte, reazioni, sondaggi e file; timer, programmazione, modifica ed eliminazione per tutti si usano dal telefono.",
    ),
    GuidePage(
        "Chiamate",
        "Chiamate vocali cifrate con i tuoi contatti, anche con chi usa Kumo sul telefono.",
        listOf(
            "📞 in alto in una chat avvia la chiamata; quando ti chiamano compare un riquadro in alto con Rispondi e Rifiuta (e una notifica, se Kumo è nell'area di notifica).",
            "La voce passa direttamente tra voi due attraverso Tor, cifrata come i messaggi: nessun server. Per questo può esserci un piccolo ritardo.",
            "Usa le cuffie: il computer non cancella l'eco, e senza cuffie l'altra persona potrebbe sentire la propria voce.",
            "Durante la chiamata puoi disattivare il microfono: l'altra persona riceve silenzio, non sa quando parli.",
            "Se sei già in chiamata, chi chiama sente «occupato» e nella chat trovi «Chiamata persa». Lo stesso succede quando Kumo è aperto con il PIN anti-coercizione.",
            "Per ora solo chiamate vocali tra due persone: niente video e niente chiamate di gruppo dal computer.",
        ),
    ),
    GuidePage(
        "PIN di Kumo e anti-coercizione",
        "Un PIN solo per Kumo su questo computer, in Impostazioni → Sicurezza.",
        listOf(
            "Con il PIN, Kumo si blocca all'avvio, quando premi «Blocca», quando lo lasci nell'area di notifica e dopo il tempo che scegli senza usarlo. Da bloccato i messaggi continuano ad arrivare, ma le notifiche dicono solo «Nuovo messaggio».",
            "Dopo 5 PIN sbagliati devi aspettare, sempre di più, anche se chiudi Kumo.",
            "Il PIN anti-coercizione è un secondo PIN: se qualcuno ti costringe ad aprire Kumo, scrivi quello. Apre un Kumo vuoto (niente chat, nessuna notifica, impostazioni bloccate) oppure, se l'hai scelto, cancella tutto da questo computer. Sul disco non si vede se esiste.",
            "Chat nascoste: clic destro su una chat → «Nascondi chat». Spariscono da elenco, ricerca e notifiche; per rivederle scrivi il PIN di Kumo nella ricerca delle chat.",
        ),
        warning = "«Cancella tutto» è definitivo: chat, contatti, file e chiavi di questo computer non si possono più recuperare.",
        note = "Il PIN protegge da chi usa questo computer. Non è una seconda cifratura: un programma malevolo che gira con il tuo utente di Windows potrebbe comunque leggere i dati di Kumo. Contro questo serve tenere il computer pulito; la versione portatile, con la sua passphrase, è l'opzione più forte.",
    ),
    GuidePage(
        "Da sapere",
        "Senza server, alcune cose funzionano in modo diverso dalle app che conosci.",
        listOf(
            "Per ricevere, il computer deve essere acceso, connesso e con Kumo aperto (anche solo nell'area di notifica). I messaggi per te restano cifrati in coda sul dispositivo di chi scrive finché non sei raggiungibile.",
            "Il telefono collegato funziona solo se il telefono è acceso e connesso: il computer non tiene una copia delle sue chat.",
            "Il primo collegamento con un nuovo contatto può richiedere un paio di minuti.",
            "I link aperti nel browser NON passano da Tor: il sito vede l'indirizzo IP del computer. Per la massima riservatezza aprili in Tor Browser.",
            "Puoi rileggere questa guida quando vuoi dal pulsante Guida in alto o da Impostazioni.",
        ),
    ),
)

@Composable
fun GuideScreen(onClose: () -> Unit) {
    var page by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize().background(SurfaceColor)) {
        PageHeader("Guida e sicurezza", onClose)
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.width(260.dp).fillMaxHeight().background(SurfaceColor).verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                GUIDE_PAGES.forEachIndexed { i, p ->
                    Text(
                        p.title, color = if (i == page) TextPrimary else TextSecondary,
                        fontWeight = if (i == page) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.fillMaxWidth().background(if (i == page) Bar else Color.Transparent)
                            .clickable { page = i }.padding(horizontal = 20.dp, vertical = 10.dp),
                    )
                }
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(Bar))
            val p = GUIDE_PAGES[page]
            Column(Modifier.weight(1f).fillMaxHeight().background(ChatBackground).verticalScroll(rememberScrollState()).padding(32.dp)) {
                Column(Modifier.widthIn(max = 720.dp)) {
                    Text(p.title, color = Accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(12.dp))
                    Text(p.intro, color = TextPrimary, style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(16.dp))
                    p.points.forEach { point ->
                        Row(Modifier.padding(vertical = 6.dp)) {
                            Text("•", color = Accent, modifier = Modifier.width(20.dp))
                            IconText(point, color = TextSecondary, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    p.warning?.let { Box(Modifier.padding(top = 16.dp)) { InfoBox(it, Danger) } }
                    p.note?.let { Box(Modifier.padding(top = 16.dp)) { InfoBox(it, TextSecondary) } }
                    Spacer(Modifier.height(24.dp))
                    Row {
                        if (page > 0) TextButton({ page-- }) {
                            Ic(DeskIcons.Back, 18.dp, Accent); Spacer(Modifier.width(8.dp)); Text(GUIDE_PAGES[page - 1].title, color = Accent)
                        }
                        Spacer(Modifier.weight(1f))
                        if (page < GUIDE_PAGES.lastIndex) TextButton({ page++ }) {
                            Text(GUIDE_PAGES[page + 1].title, color = Accent); Spacer(Modifier.width(8.dp)); Ic(DeskIcons.Next, 18.dp, Accent)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoBox(text: String, color: Color) {
    Text(
        text, color = if (color == Danger) TextPrimary else TextSecondary,
        modifier = Modifier.fillMaxWidth().background(color.copy(alpha = 0.15f), RoundedCornerShape(10.dp)).padding(14.dp),
    )
}
