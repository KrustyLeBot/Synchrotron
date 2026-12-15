package app.synchrotron.syncthing

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** A Syncthing folder as written in config.xml. [devices] are the devices it is shared with, without this one. */
data class StFolder(
    val id: String,
    val label: String,
    val path: String,
    /** sendreceive, sendonly, receiveonly, receiveencrypted. */
    val type: String,
    val devices: List<String>,
    val paused: Boolean,
) {
    val name: String get() = label.ifBlank { File(path).name.ifBlank { id } }
}

data class StDevice(val id: String, val name: String)

/**
 * Reads and adjusts a Syncthing config.xml. Only what Synchrotron needs is touched: the identity, the
 * devices and everything else stay as the Syncthing app wrote them, so the NAS sees the same device.
 */
class SyncthingConfig private constructor(private val doc: Document) {
    private val root: Element get() = doc.documentElement

    private fun children(parent: Element, tag: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.takeIf { it.tagName == tag }?.let(out::add)
        return out
    }

    private fun child(parent: Element, tag: String): Element? = children(parent, tag).firstOrNull()

    private fun childText(parent: Element, tag: String): String? = child(parent, tag)?.textContent?.trim()

    private fun setChild(parent: Element, tag: String, value: String) {
        val e = child(parent, tag) ?: doc.createElement(tag).also { parent.appendChild(it) }
        e.textContent = value
    }

    fun devices(): List<StDevice> = children(root, "device").map { StDevice(it.getAttribute("id"), it.getAttribute("name")) }

    /** Folders, with [home] replacing a leading `~` (the Syncthing app's HOME is the internal storage root). */
    fun folders(myId: String?, home: String): List<StFolder> = children(root, "folder").map { f ->
        val path = f.getAttribute("path").let { p ->
            when {
                p == "~" -> home
                p.startsWith("~/") -> home.trimEnd('/') + p.substring(1)
                else -> p
            }
        }.trimEnd('/').ifEmpty { "/" }
        StFolder(
            id = f.getAttribute("id"),
            label = f.getAttribute("label"),
            path = path,
            type = f.getAttribute("type").ifBlank { "sendreceive" },
            devices = children(f, "device").map { it.getAttribute("id") }.filter { it != myId },
            paused = childText(f, "paused") == "true",
        )
    }

    fun deviceName(id: String): String = devices().firstOrNull { it.id == id }?.name?.ifBlank { null } ?: id.take(7)

    /**
     * Prepares the config for Synchrotron: folders of [active] run with [types] (folder id → type) and
     * their paths resolved; every other folder is paused (it belongs to no pair). Syncthing only runs
     * while a sync runs, so its own watcher and periodic rescans are off: Synchrotron asks for scans.
     * No upgrades, no usage reports, no crash reports, no browser.
     */
    fun prepare(active: Set<String>, types: Map<String, String>, paths: Map<String, String>) {
        children(root, "folder").forEach { f ->
            val id = f.getAttribute("id")
            setChild(f, "paused", (id !in active).toString())
            types[id]?.let { f.setAttribute("type", it) }
            paths[id]?.let { f.setAttribute("path", it) }
            f.setAttribute("fsWatcherEnabled", "false")
        }
        val options = child(root, "options") ?: doc.createElement("options").also { root.appendChild(it) }
        setChild(options, "autoUpgradeIntervalH", "0")
        setChild(options, "urAccepted", "-1")
        setChild(options, "crashReportingEnabled", "false")
        setChild(options, "startBrowser", "false")
    }

    /** Adds a device (the NAS) reached by discovery, or renames it when it is already there. */
    fun addDevice(id: String, name: String) {
        children(root, "device").firstOrNull { it.getAttribute("id") == id }?.let { it.setAttribute("name", name); return }
        val d = doc.createElement("device")
        d.setAttribute("id", id)
        d.setAttribute("name", name)
        d.setAttribute("compression", "metadata")
        d.setAttribute("introducer", "false")
        d.appendChild(doc.createElement("address").also { it.textContent = "dynamic" })
        setChild(d, "paused", "false")
        val gui = child(root, "gui")
        if (gui != null) root.insertBefore(d, gui) else root.appendChild(d)
    }

    /**
     * Adds a folder shared with [devices] (and this device). The other devices see it as a new folder
     * offered by this phone, to accept once (unless they auto-accept folders from it).
     */
    fun addFolder(id: String, label: String, path: String, type: String, myId: String, devices: List<String>) {
        val f = doc.createElement("folder")
        f.setAttribute("id", id)
        f.setAttribute("label", label)
        f.setAttribute("path", path)
        f.setAttribute("type", type)
        f.setAttribute("rescanIntervalS", "3600")
        f.setAttribute("fsWatcherEnabled", "false")
        (listOf(myId) + devices).distinct().forEach { d ->
            f.appendChild(doc.createElement("device").also { it.setAttribute("id", d) })
        }
        setChild(f, "paused", "false")
        val firstDevice = children(root, "device").firstOrNull()
        if (firstDevice != null) root.insertBefore(f, firstDevice) else root.appendChild(f)
    }

    fun write(file: File) {
        val tmp = File(file.parentFile, ".${file.name}.synctmp-${java.util.UUID.randomUUID()}")
        try {
            tmp.outputStream().use { out ->
                TransformerFactory.newInstance().newTransformer().apply {
                    setOutputProperty(OutputKeys.INDENT, "no")
                    setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                }.transform(DOMSource(doc), StreamResult(out))
                out.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(file)) { "Impossible d'écrire ${file.name}" }
        } finally {
            tmp.delete()
        }
    }

    companion object {
        fun read(file: File): SyncthingConfig {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            val doc = file.inputStream().use { factory.newDocumentBuilder().parse(it) }
            require(doc.documentElement?.tagName == "configuration") { "Ce n'est pas une configuration Syncthing" }
            return SyncthingConfig(doc)
        }
    }
}

/** Syncthing device ID of a certificate: SHA-256 of its DER bytes, base32, Luhn check characters, groups of 7. */
object DeviceId {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /** A device ID typed or pasted by the user, normalised (upper case, 8 groups of 7), or null when it is not valid. */
    fun parse(text: String): String? {
        val raw = text.uppercase().filter { it in ALPHABET }
        if (raw.length != 56) return null
        val ok = (0 until 4).all { i -> raw.substring(i * 14, i * 14 + 13).let { luhn(it) == raw[i * 14 + 13] } }
        return if (ok) raw.chunked(7).joinToString("-") else null
    }

    fun fromCertPem(pem: File): String {
        val cert = pem.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        return fromDer(cert.encoded)
    }

    fun fromDer(der: ByteArray): String {
        val raw = base32(MessageDigest.getInstance("SHA-256").digest(der))
        val withChecks = (0 until 4).joinToString("") { i -> raw.substring(i * 13, (i + 1) * 13).let { it + luhn(it) } }
        return withChecks.chunked(7).joinToString("-")
    }

    private fun base32(bytes: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }

    private fun luhn(s: String): Char {
        var factor = 1
        var sum = 0
        for (c in s) {
            var addend = factor * ALPHABET.indexOf(c)
            factor = if (factor == 2) 1 else 2
            addend = addend / 32 + addend % 32
            sum += addend
        }
        return ALPHABET[(32 - sum % 32) % 32]
    }

}
