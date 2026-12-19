package app.kumo.desktop.account

import app.kumo.desktop.SecretVault
import java.io.File

/** Where the desktop account keeps its files: identity, database and attachments in the data folder. */
class AccountSlot internal constructor(val id: String, val dir: File, val vault: SecretVault) {
    fun identityExists() = DesktopIdentity.exists(vault)
    fun loadIdentity() = DesktopIdentity.load(vault)
    fun openDb() = MessageDb.open(dir, vault)
    fun attachments() = AttachmentStore(dir)

    override fun equals(other: Any?) = other is AccountSlot && other.dir == dir
    override fun hashCode() = dir.hashCode()
}

/** A computer has at most one desktop account (and at most one linked phone, see LinkStore). */
class AccountSlots(root: File, rootVault: SecretVault) {

    private val main = AccountSlot(MAIN, root, rootVault)

    /** The account of this computer, if it was created. */
    fun current(): AccountSlot? = main.takeIf { it.identityExists() }

    /** Where the account is created; fails if this computer already has one. */
    fun newSlot(): AccountSlot {
        check(!main.identityExists()) { "this computer already has an account" }
        return main
    }

    companion object {
        const val MAIN = "main"
    }
}
