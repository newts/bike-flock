package local.bikeflock

import android.content.Context
import android.util.Log
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Uploads complete bursts (folders containing burst.json) to the server over SFTP, then deletes them locally.
 *
 * Remote protocol, inside the chroot:
 *   1. mkdir <remoteDir>/<burst>.part/
 *   2. each file: put as name.part → check size → rename to name   (burst.json last)
 *   3. list <burst>.part/ and compare every size with the local file
 *   4. rename <burst>.part → <burst>      (atomic; the server's archiver only touches folders without .part,
 *      and may move it away immediately, so nothing is checked after this)
 *   5. delete local, append to uploaded.log
 * The archiver leaves an empty marker <remoteDir>/done/<burst>, so a retry after a crash between 4 and 5
 * doesn't upload the burst twice.
 */
object Syncer {

    data class Status(
        val time: Long = 0, val ok: Boolean = false, val message: String = "never synced",
        val path: String? = null, val uploaded: Int = 0, val pending: Int = 0,
    )

    @Volatile var status = Status(); private set
    @Volatile var running = false; private set
    var onStatus: ((Status) -> Unit)? = null

    private fun set(s: Status) { status = s; Log.i(TAG, "sync: ${s.message} ${s.path ?: ""}"); onStatus?.invoke(s) }
    private fun progress(msg: String) { set(status.copy(message = msg, time = System.currentTimeMillis())) }

    private fun completeBursts(c: Context): List<File> =
        (BurstWriter.burstsDir(c).listFiles() ?: emptyArray())
            .filter { it.isDirectory && File(it, "burst.json").exists() }
            .sortedBy { it.name }

    fun pendingCount(c: Context) = completeBursts(c).size

    /** Candidate hosts in order, each with a label for the UI. */
    private fun candidates(s: Settings): List<Pair<String, String>> {
        val lan = s.lanHost; val wg = s.wgHost.ifEmpty { s.lanHost }
        if (lan.isEmpty()) return emptyList()
        val home = s.homeSsid.isNotEmpty() && NetState.ssid == s.homeSsid
        val list = mutableListOf<Pair<String, String>>()
        when {
            home -> list += "LAN (${s.homeSsid})" to lan
            NetState.vpn -> list += "WireGuard" to wg
        }
        // SSID often unreadable in the background: try the others anyway, the TCP test is quick.
        if (list.none { it.second == lan }) list += "LAN?" to lan
        if (list.none { it.second == wg }) list += "WireGuard?" to wg
        return list
    }

    private fun tcpOk(host: String, port: Int, ms: Int = 2000): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), ms); true }
    } catch (_: Exception) { false }

    /** Runs one sync pass. Safe to call from any background thread; concurrent calls return immediately. */
    fun syncNow(c: Context, reason: String): Status {
        synchronized(this) { if (running) return status; running = true }
        try {
            return doSync(c.applicationContext, reason).also { set(it) }
        } catch (e: Exception) {
            Log.e(TAG, "sync crashed", e)
            return Status(System.currentTimeMillis(), false, "error: $e", pending = pendingCount(c)).also { set(it) }
        } finally {
            running = false
        }
    }

    private fun doSync(c: Context, reason: String): Status {
        val s = Settings(c)
        val now = System.currentTimeMillis()
        val bursts = completeBursts(c)
        if (!s.syncEnabled) return Status(now, false, "sync is off", pending = bursts.size)
        if (s.lanHost.isEmpty()) return Status(now, false, "no host configured (Settings)", pending = bursts.size)
        if (bursts.isEmpty()) return status.copy(pending = 0, message =
            if (status.time == 0L) "nothing to sync" else status.message)

        progress("[$reason] testing ${NetState.describe()}…")
        val pick = candidates(s).firstOrNull { tcpOk(it.second, s.sshPort) }
            ?: return Status(now, false, "server not reachable (${NetState.describe()})", pending = bursts.size)
        val path = "${pick.first} ${pick.second}"

        val (priv, pub) = SshKeys.load(c)
        val jsch = JSch()
        jsch.addIdentity("bikeflock", priv, pub.toByteArray(), null)
        val repo = SshKeys.PinnedRepo(s)
        jsch.hostKeyRepository = repo
        val session: Session = jsch.getSession(s.sshUser, pick.second, s.sshPort).apply {
            setConfig("StrictHostKeyChecking", "yes")
            setConfig("PreferredAuthentications", "publickey")
            serverAliveInterval = 10_000
        }
        try {
            progress("connecting via $path…")
            session.connect(10_000)
        } catch (e: JSchException) {
            val msg = when {
                repo.lastSeen != null && s.pinnedHostKey.isNotEmpty() && repo.lastSeen != s.pinnedHostKey ->
                    "HOST KEY CHANGED: got ${repo.lastSeen}, pinned ${s.pinnedHostKey}. Not uploading."
                e.message?.contains("Auth fail", true) == true ->
                    "auth failed: is platecam.pub in the server's authorized_keys?"
                else -> "ssh failed: ${e.message}"
            }
            return Status(now, false, msg, path, pending = bursts.size)
        }
        var uploaded = 0
        var lastError: String? = null
        try {
            val sftp = session.openChannel("sftp") as ChannelSftp
            sftp.connect(10_000)
            try {
                for (dir in bursts) {
                    progress("uploading ${dir.name} via $path (${uploaded + 1}/${bursts.size})")
                    try {
                        val bytes = uploadBurst(sftp, s.remoteDir.trimEnd('/'), dir)
                        File(c.getExternalFilesDir(null), "uploaded.log")
                            .appendText("${BurstWriter.iso8601(System.currentTimeMillis())}\t${dir.name}\t$bytes\t$path\n")
                        if (s.deleteAfterUpload) dir.deleteRecursively()
                        uploaded++
                    } catch (e: Exception) {
                        Log.w(TAG, "upload ${dir.name} failed", e)
                        lastError = "${dir.name}: ${e.message ?: e}"
                        if (e is SftpException && e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED) break
                    }
                }
            } finally {
                sftp.disconnect()
            }
        } finally {
            session.disconnect()
        }
        val pin = if (repo.newlyPinned) "  (pinned host key ${s.pinnedHostKey})" else ""
        return Status(System.currentTimeMillis(), lastError == null,
            (if (lastError == null) "uploaded $uploaded" else "uploaded $uploaded, failed: $lastError") + pin,
            path, uploaded, pendingCount(c))
    }

    private fun exists(sftp: ChannelSftp, p: String): Long? = try { sftp.stat(p).size } catch (_: SftpException) { null }

    /** Returns bytes uploaded. Throws on any problem; the local copy is then kept for the next try. */
    private fun uploadBurst(sftp: ChannelSftp, root: String, dir: File): Long {
        val final = "$root/${dir.name}"
        val part = "$final.part"
        val files = (dir.listFiles() ?: emptyArray()).filter { it.isFile && !it.name.endsWith(".tmp") }
        val ordered = files.filter { it.name != "burst.json" }.sortedBy { it.name } + files.filter { it.name == "burst.json" }

        // Already fully uploaded on an earlier run (e.g. we died before deleting locally)?
        if (exists(sftp, "$root/done/${dir.name}") != null) return 0
        if (exists(sftp, "$final/burst.json") != null) return 0
        if (exists(sftp, part) == null) sftp.mkdir(part)

        var bytes = 0L
        for (f in ordered) {
            val target = "$part/${f.name}"
            if (exists(sftp, target) == f.length()) continue          // done on a previous attempt
            val tmp = "$target.part"
            f.inputStream().use { sftp.put(it, tmp, ChannelSftp.OVERWRITE) }
            val got = exists(sftp, tmp)
            if (got != f.length()) throw IllegalStateException("${f.name}: remote size $got != ${f.length()}")
            if (exists(sftp, target) != null) sftp.rm(target)
            sftp.rename(tmp, target)
            bytes += f.length()
        }
        verify(sftp, part, ordered)
        sftp.rename(part, final)
        return bytes
    }

    private fun verify(sftp: ChannelSftp, remoteDir: String, files: List<File>) {
        @Suppress("UNCHECKED_CAST")
        val listing = (sftp.ls(remoteDir) as java.util.Vector<ChannelSftp.LsEntry>)
            .associate { it.filename to it.attrs.size }
        for (f in files) {
            val r = listing[f.name] ?: throw IllegalStateException("verify: ${f.name} missing on server")
            if (r != f.length()) throw IllegalStateException("verify: ${f.name} size $r != ${f.length()}")
        }
    }

    private const val TAG = "bikeflock"
}
