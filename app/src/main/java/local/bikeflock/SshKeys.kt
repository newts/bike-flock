package local.bikeflock

import android.content.Context
import android.util.Base64
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/** The app's own SSH key (generated on first run) and the pinned server host key. */
object SshKeys {

    init {
        // Android has no JDK 11/15 XDH/EdDSA providers; use JSch's Bouncy Castle implementations.
        JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH")
        JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        JSch.setConfig("keypairgen_fromprivate.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
    }

    fun ensure() = Unit   // forces init {}

    private fun privFile(c: Context) = File(c.filesDir, "ssh/id_ed25519")   // internal storage: app-only
    /** Public copy in external app storage so `adb pull` can fetch it. */
    fun pubFile(c: Context) = File(c.getExternalFilesDir(null), "platecam.pub")

    /** Creates the keypair on first use. Returns (private key bytes, public key line). */
    @Synchronized
    fun load(c: Context): Pair<ByteArray, String> {
        val priv = privFile(c)
        val pubInternal = File(c.filesDir, "ssh/id_ed25519.pub")
        if (!priv.exists() || !pubInternal.exists()) {
            priv.parentFile!!.mkdirs()
            val kp = KeyPair.genKeyPair(JSch(), KeyPair.ED25519)
            val p = ByteArrayOutputStream(); kp.writeOpenSSHv1PrivateKey(p, null)   // PEM format is unsupported for Ed25519
            val u = ByteArrayOutputStream(); kp.writePublicKey(u, "bikeflock@${android.os.Build.MODEL.replace(' ', '_')}")
            kp.dispose()
            priv.writeBytes(p.toByteArray())
            priv.setReadable(false, false); priv.setReadable(true, true)
            pubInternal.writeBytes(u.toByteArray())
        }
        val pubLine = pubInternal.readText().trim()
        try { pubFile(c).writeText(pubLine + "\n") } catch (_: Exception) {}
        return priv.readBytes() to pubLine
    }

    fun publicKeyLine(c: Context) = load(c).second

    fun fingerprint(keyBlob: ByteArray): String =
        "SHA256:" + Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(keyBlob),
            Base64.NO_PADDING or Base64.NO_WRAP)

    fun publicKeyFingerprint(c: Context): String {
        val b64 = publicKeyLine(c).split(" ")[1]
        return fingerprint(Base64.decode(b64, Base64.DEFAULT))
    }

    /**
     * Trust-on-first-use pin for the server, shared by all addresses (LAN and WireGuard reach the same machine).
     * Stored in Settings.pinnedHostKey as "<sha256 fingerprint>".
     */
    class PinnedRepo(private val settings: Settings) : HostKeyRepository {
        @Volatile var lastSeen: String? = null; private set
        @Volatile var newlyPinned = false; private set

        override fun check(host: String?, key: ByteArray): Int {
            val fp = fingerprint(key)
            lastSeen = fp
            val pinned = settings.pinnedHostKey
            return when {
                pinned.isEmpty() -> { settings.pinnedHostKey = fp; newlyPinned = true; HostKeyRepository.OK }
                pinned == fp -> HostKeyRepository.OK
                else -> HostKeyRepository.CHANGED
            }
        }
        override fun add(hostkey: HostKey?, ui: UserInfo?) {}
        override fun remove(host: String?, type: String?) {}
        override fun remove(host: String?, type: String?, key: ByteArray?) {}
        override fun getKnownHostsRepositoryID() = "bikeflock-pinned"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }
}
