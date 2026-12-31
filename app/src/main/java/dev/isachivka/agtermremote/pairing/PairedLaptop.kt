package dev.isachivka.agtermremote.pairing

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * The laptop this phone is paired with, on disk.
 *
 * ### Why this is stored when nothing else is
 *
 * Persisting a verdict about a service is forbidden, in any form, and this writes a file. The two
 * are not in tension and the distinction is worth stating because a later reader will otherwise see a
 * rule being bent.
 *
 * **A verdict is a statement about the network the phone was on when it was made**, so it expires the
 * moment that stops being true — yesterday's verdict on today's network is precisely the lie that
 * requirement exists to prevent. **An identity is not a statement about anything.** It is what the
 * phone is and which laptop it belongs to, and it has to survive a restart or the owner re-pairs
 * daily.
 *
 * ### What is here, and what is deliberately not
 *
 * The bridge's certificate, the host, the port and the stream kind. All public: none of it is a
 * credential, and there is nothing here an attacker with the file could authenticate with.
 *
 * The phone's private key is not among them, and could not be — it is in the hardware keystore and
 * has no extractable form. That is the property that makes storing this uninteresting.
 *
 * **Excluded from backup**, and not for tidiness. Keystore keys do not restore to another device, so
 * a restored profile would produce an app that shows a fingerprint, looks paired, and cannot complete
 * a handshake. A broken state wearing a working one's clothes is worse than an unpaired one, which at
 * least tells the owner what to do.
 */
class PairedLaptop(private val directory: File) {

    constructor(context: Context) : this(File(context.filesDir, DIRECTORY))

    private val file: File get() = File(directory, FILE)

    /** The paired laptop, or null when this phone has never been paired. */
    fun read(): ConnectionProfile? {
        val bytes = try {
            if (!file.isFile) return null
            file.readBytes()
        } catch (e: IOException) {
            return null
        }
        // A file that will not decode is treated as no pairing at all rather than as an error. The
        // remedy is the same - pair again - and a half-read profile must never reach a connection.
        return ProfileCodec.decode(bytes)
    }

    /**
     * Replaces the pairing.
     *
     * Written through a temporary file and renamed, so a process death mid-write leaves either the
     * old pairing or none — never a truncated one that decodes to something plausible. The same
     * reasoning as the datastore exclusion in the backup rules: it is the partial state that is
     * dangerous, not the absent one.
     */
    fun write(profile: ConnectionProfile): Unit = synchronized(editing) {
        directory.mkdirs()
        val temporary = File(directory, "$FILE.tmp")
        temporary.writeBytes(ProfileCodec.encode(profile))
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("could not store the pairing")
        }
    }

    /**
     * Moves the laptop to a new address, keeping the pinned certificate exactly as it was.
     *
     * **This is the whole of spec §5.5, and the certificate not moving is the point.** The pinned
     * identity is independent of the address: a dynamic IP that changes is an address problem, not a
     * trust problem, and an owner whose router renumbered must not have to re-pair — which would mint
     * a new key on the phone and evict the peer their Mac has pinned.
     *
     * Does nothing when this phone is not paired. There is no address to change on a laptop that is
     * not there, and writing one would create a profile with a certificate nobody chose.
     */
    fun setAddress(host: String, port: Int): Unit = synchronized(editing) {
        read()?.let { write(it.copy(host = host, port = port)) }
    }

    /**
     * Remembers that [profile] answers when dialled as [kind], unless the pairing is no longer [profile].
     *
     * A connection learns this, and it can take seconds. In that time the owner may have moved or
     * forgotten the laptop, and what they did stands.
     */
    fun setKind(profile: ConnectionProfile, kind: StreamKind): Unit = synchronized(editing) {
        if (read() == profile) write(profile.copy(kind = kind))
    }

    /**
     * Forgets the laptop, and **only** the laptop.
     *
     * It does not touch [PhoneIdentity], and that is a statement about this function rather than about
     * unpairing. **Unpairing on the settings screen clears both halves** — see
     * `LaptopSettings.confirm`, which calls this and then discards the key. The bridge keeps exactly
     * one peer in this version, so a phone that kept its key after unpairing would hold a certificate
     * the Mac has already been told to forget: half a pairing, and not a state worth being in.
     *
     * The reason the deletion is not folded in here is the one this whole area is careful about. This
     * is a store, it is called by tests and by the enrolment path, and a store method that destroyed a
     * hardware key as a side effect is exactly the wiring that cost the owner their pairing on
     * 2026-07-29. The louder act stays where a person presses it.
     */
    fun clear(): Unit = synchronized(editing) {
        file.delete()
    }

    val isPaired: Boolean get() = read() != null

    companion object {
        /**
         * Matches the `pairing` path excluded in `data_extraction_rules.xml` and `backup_rules.xml`.
         * `BackupRulesTest` fails if that exclusion is removed; this constant is what it protects.
         */
        const val DIRECTORY = "pairing"
        private const val FILE = "laptop.bin"

        /** One edit at a time across every instance: Settings and the connection each make their own. */
        private val editing = Any()
    }
}
