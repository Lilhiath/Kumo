package com.example.tuio.ui.contacts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.tuio.crypto.SafetyCode
import com.example.tuio.crypto.SafetyEmoji
import com.example.tuio.data.ConnectionMode
import com.example.tuio.data.TuIoRepository
import com.example.tuio.data.VerificationMethod
import com.example.tuio.invite.Invite
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Crea il proprio invito (QR / SMS / link) e importa quelli ricevuti. */
class InviteViewModel(private val repository: TuIoRepository) : ViewModel() {

    private val _myInvite = MutableStateFlow<Invite?>(null)
    val myInvite: StateFlow<Invite?> = _myInvite.asStateFlow()

    /**
     * Genera (una sola volta per istanza e modalità) l'invito monouso dell'utente.
     * [inPerson] = QR mostrato di persona: scade molto prima dell'invito via SMS.
     */
    fun prepareInvite(mode: ConnectionMode, inPerson: Boolean) {
        if (_myInvite.value?.mode == mode) return
        viewModelScope.launch { _myInvite.value = repository.createInvite(mode, inPerson) }
    }

    fun isOwn(invite: Invite) = repository.isOwnInvite(invite)

    /**
     * Ricorda a chi è destinato l'invito (mentre si scrive il nome): quando si collegherà, il
     * contatto apparirà con il nome scelto qui e NON con quello che si è dato da solo.
     */
    fun labelInvite(name: String, phone: String, fallbackName: String) {
        val invite = _myInvite.value ?: return
        viewModelScope.launch { repository.labelInvite(invite.token, name, phone, fallbackName) }
    }

    /**
     * L'invito sta per essere inviato: nome salvato e chat "in attesa" creata subito nell'elenco.
     * [then] (aprire l'app SMS o la condivisione) parte solo dopo, così nulla va perso.
     */
    fun inviteSent(name: String, phone: String, fallbackName: String, then: () -> Unit) {
        val invite = _myInvite.value ?: return
        viewModelScope.launch {
            repository.labelInvite(invite.token, name, phone, fallbackName)
            repository.createInvitedContact(invite.token, invite.mode, name, phone, fallbackName)
            then()
        }
    }

    fun safetyCode(invite: Invite): List<SafetyEmoji> =
        SafetyCode.compute(repository.myPublicKey(invite.mode), invite.publicKey)

    /** Chat "in attesa" (inviti che ho mandato io): potrebbe essere la stessa persona. */
    suspend fun invitedContacts() = repository.invitedContacts()

    /** [mergeWith] = chat "in attesa" da unire a questa (inviti incrociati): una sola chat. */
    fun save(
        invite: Invite,
        name: String,
        phone: String?,
        verification: VerificationMethod,
        mergeWith: Long?,
        onSaved: (Long) -> Unit,
    ) {
        viewModelScope.launch {
            onSaved(repository.addContactFromInvite(invite, name, phone, verification, mergeWith))
        }
    }
}
