package app.kumo.desktop.account

import app.kumo.desktop.SecretVault
import java.io.File

/**
 * Where one desktop account keeps its files. The first account lives in the data folder itself
 * (as before several accounts existed, so nothing moves); the others in accounts/2, accounts/3...
 * with their own identity, database and attachments, all sealed with the same master key.
 */
class AccountSlot internal constructor(val id: String, val dir: File, val vault: SecretVault) {
    fun identityExists() = DesktopIdentity.exists(vault)
    fun loadIdentity() = DesktopIdentity.load(vault)
    fun openDb() = MessageDb.open(dir, vault)
    fun attachments() = AttachmentStore(dir)

    override fun equals(other: Any?) = other is AccountSlot && other.dir == dir
    override fun hashCode() = dir.hashCode()
}

class AccountSlots(private val root: File, private val rootVault: SecretVault) {

    private val main = AccountSlot(MAIN, root, rootVault)

    /** The accounts on this computer, in the order they were created. */
    fun list(): List<AccountSlot> = buildList {
        if (main.identityExists()) add(main)
        numbers().forEach { n -> slot(n).takeIf { it.identityExists() }?.let(::add) }
    }

    /**
     * Where a new account goes: the data folder if it has no account yet, else the next number.
     * A folder left half-made (no identity, no database: a crash during creation) is reused; one
     * with a database but no identity is never touched.
     */
    fun newSlot(): AccountSlot {
        if (!main.identityExists() && !File(root, MessageDb.FILE).exists()) return main
        val taken = numbers()
        taken.firstOrNull { n -> slot(n).let { !it.identityExists() && !File(it.dir, MessageDb.FILE).exists() } }
            ?.let { return slot(it) }
        val next = (taken.maxOrNull() ?: 1) + 1
        check(next <= MAX) { "too many accounts" }
        return slot(next)
    }

    private fun slot(n: Int): AccountSlot {
        val rel = "${SecretVault.ACCOUNTS_DIR}/$n"
        return AccountSlot(n.toString(), File(root, rel), rootVault.scoped(rel))
    }

    private fun numbers(): List<Int> =
        File(root, SecretVault.ACCOUNTS_DIR).listFiles { f -> f.isDirectory }
            ?.mapNotNull { it.name.takeIf { n -> NUMBER.matches(n) }?.toInt() }
            ?.filter { it in 2..MAX }?.sorted()
            ?: emptyList()

    companion object {
        const val MAIN = "main"
        const val MAX = 9999
        private val NUMBER = Regex("^[0-9]{1,4}$")
    }
}
