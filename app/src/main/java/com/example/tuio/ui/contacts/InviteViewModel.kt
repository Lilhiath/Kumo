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

/** Creates one's own invite (QR / SMS / link) and imports received ones. */
class InviteViewModel(private val repository: TuIoRepository) : ViewModel() {

    private val _myInvite = MutableStateFlow<Invite?>(null)
    val myInvite: StateFlow<Invite?> = _myInvite.asStateFlow()

    /**
     * Generates (only once per instance and mode) the user's one-time invite.
     * [inPerson] = QR shown in person: expires much sooner than the SMS invite.
     */
    fun prepareInvite(mode: ConnectionMode, inPerson: Boolean) {
        if (_myInvite.value?.mode == mode) return
        viewModelScope.launch { _myInvite.value = repository.createInvite(mode, inPerson) }
    }

    fun isOwn(invite: Invite) = repository.isOwnInvite(invite)

    /**
     * Remembers who the invite is for (while typing the name): when they connect, the contact
     * will appear with the name chosen here and NOT with the one they gave themselves.
     */
    fun labelInvite(name: String, phone: String, fallbackName: String) {
        val invite = _myInvite.value ?: return
        viewModelScope.launch { repository.labelInvite(invite.token, name, phone, fallbackName) }
    }

    /**
     * The invite is about to be sent: name saved and "pending" chat created in the list right away.
     * [then] (opening the SMS app or share sheet) runs only afterwards, so nothing is lost.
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

    /** "Pending" chats (invites I sent): it could be the same person. */
    suspend fun invitedContacts() = repository.invitedContacts()

    /** [mergeWith] = "pending" chat to merge into this one (crossed invites): a single chat. */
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
