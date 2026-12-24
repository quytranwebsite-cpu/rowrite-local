package com.local.rowrite.sync

import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PageStorage
import com.local.rowrite.model.isPristine
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Wi-Fi sync with the Windows app (the PC is the hub, this phone decides what to copy).
// Protocol: see windows/rowrite/sync_server.py. Pure JVM code, no Android APIs.

const val LAN_TCP_PORT = 47820
const val LAN_UDP_PORT = 47821
private const val APP_TAG = "quytm-rowrite"
private const val MAX_FRAME = 64 * 1024 * 1024

data class FoundPc(val id: String, val name: String, val host: String, val port: Int)

data class PairedPc(val pcId: String, val pcName: String, val host: String, val port: Int, val token: String) {
    fun toJson(): String = JSONObject()
        .put("pcId", pcId).put("pcName", pcName).put("host", host).put("port", port).put("token", token)
        .toString()

    companion object {
        fun fromJson(s: String?): PairedPc? = try {
            if (s.isNullOrBlank()) null else JSONObject(s).let {
                PairedPc(it.getString("pcId"), it.optString("pcName", "Máy tính"), it.getString("host"),
                    it.optInt("port", LAN_TCP_PORT), it.getString("token"))
            }
        } catch (e: Exception) {
            null
        }
    }
}

class LanSyncException(message: String, val notPaired: Boolean = false, val unreachable: Boolean = false) :
    Exception(message)

// What the phone must change locally after a sync
data class LanSyncResult(
    val upserts: List<NotePage>,          // add or replace (matched by uid)
    val removeUids: Set<String>,          // delete locally
    val tombstones: Map<String, Long>,    // merged deletion marks
    val base: Map<String, Long>,          // uid -> updatedAt both sides agree on now
    val host: String,                     // address that worked (the PC's IP can change)
    val pulled: Int,
    val pushed: Int,
    val removed: Int,
    val conflicts: Int
)

class LanSyncClient(private val deviceId: String, private val deviceName: String) {
    private val random = SecureRandom()

    // ------------------------------------------------------------------ discovery
    fun broadcastAddresses(): List<InetAddress> {
        val out = mutableListOf(InetAddress.getByName("255.255.255.255"))
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                if (ni.isUp && !ni.isLoopback) {
                    ni.interfaceAddresses.forEach { ia -> ia.broadcast?.let { out.add(it) } }
                }
            }
        } catch (e: Exception) {
        }
        return out.distinct()
    }

    fun discover(timeoutMs: Long = 1500, targets: List<InetAddress> = broadcastAddresses()): List<FoundPc> {
        val found = LinkedHashMap<String, FoundPc>()
        DatagramSocket().use { sock ->
            sock.broadcast = true
            sock.soTimeout = 250
            val msg = JSONObject().put("q", APP_TAG).put("v", 1).toString().toByteArray(Charsets.UTF_8)
            val end = System.currentTimeMillis() + timeoutMs
            var lastSend = 0L
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < end) {
                if (System.currentTimeMillis() - lastSend > 500) {
                    lastSend = System.currentTimeMillis()
                    for (addr in targets) {
                        try {
                            sock.send(DatagramPacket(msg, msg.size, addr, LAN_UDP_PORT))
                        } catch (e: Exception) {
                        }
                    }
                }
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                try {
                    val j = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                    val host = pkt.address?.hostAddress
                    if (j.optString("app") == APP_TAG && host != null) {
                        val id = j.getString("id")
                        found[id] = FoundPc(id, j.optString("name", "Máy tính"), host, j.optInt("port", LAN_TCP_PORT))
                    }
                } catch (e: Exception) {
                }
            }
        }
        return found.values.toList()
    }

    // ------------------------------------------------------------------ crypto + transport
    private fun key(prefix: String, secret: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest((prefix + secret).toByteArray(Charsets.UTF_8))

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: String, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return c.doFinal(data)
    }

    private fun errorText(code: String): String = when (code) {
        "not_pairing" -> "Máy tính chưa mở mã ghép. Trên máy tính chọn \"Đồng bộ Wi-Fi với điện thoại\"."
        "bad_code" -> "Mã ghép không đúng"
        "not_paired" -> "Máy tính không còn ghép với điện thoại này. Hãy ghép lại."
        else -> "Máy tính báo lỗi ($code)"
    }

    private fun exchange(host: String, port: Int, kind: String, key: ByteArray, request: JSONObject): JSONObject {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val sealed = gcm(Cipher.ENCRYPT_MODE, key, nonce, "$kind:$deviceId", request.toString().toByteArray(Charsets.UTF_8))
        val env = JSONObject()
            .put("v", 1).put("kind", kind).put("device", deviceId)
            .put("n", Base64.getEncoder().encodeToString(nonce))
            .put("d", Base64.getEncoder().encodeToString(sealed))
        val reply: JSONObject
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 3000)
                s.soTimeout = 60_000
                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                val bytes = env.toString().toByteArray(Charsets.UTF_8)
                out.writeInt(bytes.size)
                out.write(bytes)
                out.flush()
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                val n = input.readInt()
                if (n <= 0 || n > MAX_FRAME) throw LanSyncException("Phản hồi không hợp lệ")
                val buf = ByteArray(n)
                input.readFully(buf)
                reply = JSONObject(String(buf, Charsets.UTF_8))
            }
        } catch (e: LanSyncException) {
            throw e
        } catch (e: Exception) {
            throw LanSyncException("Không kết nối được máy tính $host (${e.javaClass.simpleName})", unreachable = true)
        }
        if (!reply.optBoolean("ok", false)) {
            val code = reply.optString("error", "unknown")
            throw LanSyncException(errorText(code), notPaired = code == "not_paired")
        }
        val plain = try {
            gcm(Cipher.DECRYPT_MODE, key, Base64.getDecoder().decode(reply.getString("n")), "resp:$deviceId",
                Base64.getDecoder().decode(reply.getString("d")))
        } catch (e: AEADBadTagException) {
            throw LanSyncException("Phản hồi của máy tính không giải mã được")
        }
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    fun pair(host: String, port: Int, code: String): PairedPc {
        val r = exchange(host, port, "pair", key("QUYTM-PAIR-v1:", code.trim()), JSONObject().put("name", deviceName))
        return PairedPc(r.getString("pcId"), r.optString("pcName", host), host, r.optInt("port", port), r.getString("token"))
    }

    private fun call(pc: PairedPc, host: String, request: JSONObject): JSONObject =
        exchange(host, pc.port, "call", key("QUYTM-KEY-v1:", pc.token), request)

    // ------------------------------------------------------------------ sync
    // Compares this phone with the PC using the state both agreed on last time (base),
    // copies the newer side, keeps both versions when both changed, and passes deletions on.
    fun sync(
        pc: PairedPc,
        localPages: List<NotePage>,
        localTombstones: Map<String, Long>,
        base: Map<String, Long>,
        host: String = pc.host
    ): LanSyncResult {
        val manifest = call(pc, host, JSONObject().put("op", "manifest"))
        val remote = HashMap<String, Long>()
        manifest.optJSONArray("pages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                remote[o.getString("uid")] = o.getLong("u")
            }
        }
        val remoteDel = HashMap<String, Long>()
        manifest.optJSONObject("deleted")?.let { o -> o.keys().forEach { k -> remoteDel[k] = o.getLong(k) } }

        val local = localPages.filter { !it.isPristine() }.associateBy { it.uid }
        val tombs = HashMap(localTombstones)
        remoteDel.forEach { (k, v) -> if (v > (tombs[k] ?: 0L)) tombs[k] = v }

        val pull = LinkedHashSet<String>()
        val pullAsCopy = LinkedHashSet<String>()
        val push = LinkedHashMap<String, NotePage>()
        val upserts = ArrayList<NotePage>()
        val removeLocal = HashSet<String>()
        var conflicts = 0

        val all = LinkedHashSet<String>().apply {
            addAll(local.keys); addAll(remote.keys)
        }
        for (uid in all) {
            val l = local[uid]
            val r = remote[uid]
            val b = base[uid]
            if (l != null && r != null) {
                if (l.updatedAt == r) continue
                val localChanged = b == null || l.updatedAt != b
                val remoteChanged = b == null || r != b
                when {
                    localChanged && !remoteChanged -> push[uid] = l
                    remoteChanged && !localChanged -> pull.add(uid)
                    b == null -> if (l.updatedAt > r) push[uid] = l else pull.add(uid)
                    else -> {
                        // Both sides edited the same page: newest keeps the page, the other becomes a copy
                        conflicts++
                        if (l.updatedAt >= r) {
                            push[uid] = l
                            pullAsCopy.add(uid)
                        } else {
                            pull.add(uid)
                            val copy = l.copy(uid = UUID.randomUUID().toString(), title = l.title + " (bản xung đột)")
                            upserts.add(copy)
                            push[copy.uid] = copy
                        }
                    }
                }
            } else if (l != null) {
                val rd = remoteDel[uid]
                if (rd != null && rd >= l.updatedAt) removeLocal.add(uid) else push[uid] = l
            } else if (r != null) {
                val ld = localTombstones[uid]
                if (ld == null || r > ld) pull.add(uid)
            }
        }

        var pulledCount = 0
        if (pull.isNotEmpty() || pullAsCopy.isNotEmpty()) {
            val want = JSONArray()
            (pull + pullAsCopy).forEach { want.put(it) }
            val resp = call(pc, host, JSONObject().put("op", "pull").put("uids", want))
            val pages = PageStorage.fromJson(resp.optJSONArray("pages")?.toString() ?: "[]")
            for (p in pages) {
                if (p.uid in pullAsCopy) {
                    val copy = p.copy(uid = UUID.randomUUID().toString(), title = p.title + " (bản xung đột)")
                    upserts.add(copy)
                    push[copy.uid] = copy
                } else {
                    upserts.add(p)
                    tombs.remove(p.uid)
                }
                pulledCount++
            }
        }
        // What both sides hold after this sync
        val finalPages = HashMap<String, Long>()
        local.values.forEach { if (it.uid !in removeLocal) finalPages[it.uid] = it.updatedAt }
        upserts.forEach { finalPages[it.uid] = it.updatedAt }
        // A deletion only wins over an older version of the page
        val iter = tombs.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            val live = finalPages[e.key] ?: continue
            if (live > e.value) iter.remove() else finalPages.remove(e.key)
        }

        val pushArr = JSONArray(PageStorage.toJson(push.values.filter { it.uid in finalPages }))
        val delObj = JSONObject()
        tombs.forEach { (k, v) -> delObj.put(k, v) }
        val summary = JSONObject().put("pulled", pulledCount).put("pushed", pushArr.length())
        call(pc, host, JSONObject().put("op", "push").put("pages", pushArr).put("deleted", delObj).put("summary", summary))

        return LanSyncResult(
            upserts = upserts.filter { it.uid in finalPages },
            removeUids = localPages.filter { !it.isPristine() && it.uid !in finalPages }.map { it.uid }.toSet(),
            tombstones = tombs,
            base = finalPages,
            host = host,
            pulled = pulledCount,
            pushed = pushArr.length(),
            removed = removeLocal.size,
            conflicts = conflicts
        )
    }
}
