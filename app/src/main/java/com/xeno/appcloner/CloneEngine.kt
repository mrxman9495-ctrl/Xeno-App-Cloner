package com.xeno.appcloner

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipFile
import javax.security.auth.x500.X500Principal

object CloneEngine {

    // ---------- public API ----------
    // Streaming engine (v1.1): entries are processed one at a time and written
    // straight to a temp file, so cloning a 200-400MB split app (e.g. Muse)
    // does not load the whole APK into RAM and OOM on Galaxy A07-class phones.
    fun makeCloneApk(ctx: Context, srcApk: File, oldPkg: String, newPkg: String, outFile: File, splitApks: List<File> = emptyList(), progress: (String) -> Unit) {
        val totalBytes = srcApk.length() + splitApks.sumOf { it.length() }
        val free = outFile.parentFile?.usableSpace ?: Long.MAX_VALUE
        if (free < totalBytes * 2 + 50L * 1024 * 1024)
            throw IllegalStateException("Phone-এ জায়গা কম। Clone-এর জন্য প্রায় ${(totalBytes * 2 / 1048576)}MB খালি জায়গা লাগবে।")
        outFile.parentFile?.mkdirs()
        val unsigned = File(outFile.parentFile, outFile.name + ".unsigned.tmp")
        val writer = StreamingZipWriter(unsigned)
        val existing = mutableSetOf<String>()
        var dexCount = 0
        var processed = 0L
        var lastReportMb = -1L
        fun report(stage: String) {
            val mb = processed / 1048576
            if (mb != lastReportMb) { lastReportMb = mb; progress("$stage ${mb}MB / ${totalBytes / 1048576}MB") }
        }
        fun shouldReplace(name: String, size: Long): Boolean {
            val n = name.lowercase()
            if (n.endsWith(".dex") || n.endsWith(".so") || n == "resources.arsc") return true
            if (size > 24L * 1024 * 1024) return false // huge model/media assets: no package string inside
            val skip = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".mp4", ".mp3", ".ogg", ".wav",
                ".ttf", ".otf", ".woff", ".woff2", ".zip", ".gz", ".xz", ".7z", ".pdf")
            return skip.none { n.endsWith(it) }
        }
        fun addEntry(name: String, raw: ByteArray, wasStored: Boolean, time: Long) {
            var bytes = raw
            when {
                name == "AndroidManifest.xml" -> bytes = patchManifest(bytes, oldPkg, newPkg)
                name == "resources.arsc" -> bytes = smartReplace(patchArsc(bytes, oldPkg, newPkg), oldPkg, newPkg)
                shouldReplace(name, bytes.size.toLong()) -> bytes = smartReplace(bytes, oldPkg, newPkg)
            }
            val stored = wasStored || name.endsWith(".so") || name == "resources.arsc"
            writer.add(name, bytes, stored, time)
            existing.add(name)
        }
        try {
            progress("APK পড়া হচ্ছে…")
            ZipFile(srcApk).use { zip ->
                val en = zip.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (e.isDirectory) continue
                    val upper = e.name.uppercase()
                    if (upper.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".RSA") ||
                            upper.endsWith(".DSA") || upper.endsWith(".EC") || upper.endsWith(".MF") ||
                            upper.contains("MANIFEST.MF"))) continue
                    // Drop native libs for ABIs this phone cannot use (slims big clones)
                    if (e.name.startsWith("lib/")) {
                        val abi = e.name.split("/").getOrNull(1) ?: ""
                        if (abi.isNotEmpty() && abi !in Build.SUPPORTED_ABIS) { processed += maxOf(0, e.size); continue }
                    }
                    val bytes = zip.getInputStream(e).readBytes()
                    processed += bytes.size; report("Clone বানানো হচ্ছে…")
                    if (e.name.matches(Regex("classes\\d*\\.dex"))) dexCount++
                    addEntry(e.name, bytes, e.method == java.util.zip.ZipEntry.STORED, e.time)
                }
            }
            if (splitApks.isNotEmpty()) {
                progress("Split APK merge করা হচ্ছে (${splitApks.size}টা)…")
                for (split in splitApks) {
                    val splitName = split.name.lowercase()
                    val isConfigSplit = splitName.contains("config.") || splitName.contains("split_config")
                    try {
                        ZipFile(split).use { sz ->
                            val se = sz.entries()
                            while (se.hasMoreElements()) {
                                val e = se.nextElement()
                                if (e.isDirectory) continue
                                val n = e.name
                                if (n == "AndroidManifest.xml" || n == "resources.arsc") continue
                                val upper = n.uppercase()
                                if (upper.startsWith("META-INF/") && !upper.startsWith("META-INF/SERVICES/")) continue
                                var target = n
                                when {
                                    n.matches(Regex("classes\\d*\\.dex")) -> {
                                        dexCount++
                                        target = if (dexCount == 1) "classes.dex" else "classes$dexCount.dex"
                                    }
                                    n.startsWith("lib/") -> {
                                        val abi = n.split("/").getOrNull(1) ?: ""
                                        if (abi.isNotEmpty() && abi !in Build.SUPPORTED_ABIS) continue
                                        if (target in existing) continue
                                    }
                                    // Config-split res/ has no matching arsc entries in base;
                                    // merging it only bloats/breaks. Base resources are used.
                                    isConfigSplit && n.startsWith("res/") -> continue
                                    n.startsWith("assets/") || n.startsWith("res/") ||
                                        upper.startsWith("META-INF/SERVICES/") || n.startsWith("kotlin/") -> {
                                        if (target in existing) continue
                                    }
                                    else -> continue
                                }
                                val bytes = sz.getInputStream(e).readBytes()
                                processed += bytes.size; report("Split merge হচ্ছে…")
                                addEntry(target, bytes, e.method == java.util.zip.ZipEntry.STORED, e.time)
                            }
                        }
                    } catch (ex: Exception) { progress("একটা split পড়া যায়নি, বাদ দেওয়া হলো") }
                }
            }
            writer.finish()
            if ("AndroidManifest.xml" !in existing) throw IllegalStateException("Manifest পাওয়া যায়নি")
            if (dexCount == 0) throw IllegalStateException("Dex পাওয়া যায়নি")
            progress("Sign করা হচ্ছে…")
            signV2File(ctx, unsigned, outFile)
            // verify result opens and has core entries
            ZipFile(outFile).use { z ->
                require(z.getEntry("AndroidManifest.xml") != null) { "Clone verify fail: manifest" }
                require(z.getEntry("classes.dex") != null) { "Clone verify fail: dex" }
            }
            progress("হয়ে গেছে")
        } finally {
            try { writer.closeQuietly() } catch (e: Exception) {}
            unsigned.delete()
        }
    }

    /**
     * Split-mode clone (v1.2): rewrite base + every split APK separately and
     * install them as one PackageInstaller session / pm install-multiple.
     * This preserves split resources.arsc, density/language resources, native
     * libs and feature dex exactly as the original — the merged single-APK
     * mode can crash big apps (e.g. Muse) with missing resources.
     * All APKs are signed with the same on-device key.
     */
    fun makeCloneApkSet(ctx: Context, baseApk: File, splitApks: List<File>, oldPkg: String, newPkg: String,
                        outDir: File, progress: (String) -> Unit): List<File> {
        outDir.mkdirs()
        val all = listOf(baseApk) + splitApks
        val total = all.sumOf { it.length() }
        val free = outDir.usableSpace
        if (free < total * 2 + 50L * 1024 * 1024)
            throw IllegalStateException("Phone-এ জায়গা কম। প্রায় ${total * 2 / 1048576}MB খালি জায়গা লাগবে।")
        val results = mutableListOf<File>()
        for ((index, src) in all.withIndex()) {
            val outName = if (index == 0) "base-clone.apk" else "split${index}-clone.apk"
            val out = File(outDir, outName)
            val unsigned = File(outDir, "$outName.unsigned.tmp")
            progress("Split ${index + 1}/${all.size} বানানো হচ্ছে…")
            val writer = StreamingZipWriter(unsigned)
            try {
                ZipFile(src).use { zip ->
                    val en = zip.entries()
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        if (e.isDirectory) continue
                        val upper = e.name.uppercase()
                        if (upper.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".RSA") ||
                                upper.endsWith(".DSA") || upper.endsWith(".EC") || upper.endsWith(".MF"))) continue
                        var bytes = zip.getInputStream(e).readBytes()
                        bytes = when (e.name) {
                            // keep split attrs: this stays a real split set
                            "AndroidManifest.xml" -> patchManifest(bytes, oldPkg, newPkg, stripSplit = false)
                            "resources.arsc" -> smartReplace(patchArsc(bytes, oldPkg, newPkg), oldPkg, newPkg)
                            else -> if (shouldReplaceEntry(e.name, bytes.size.toLong()))
                                smartReplace(bytes, oldPkg, newPkg) else bytes
                        }
                        val stored = e.method == java.util.zip.ZipEntry.STORED ||
                            e.name.endsWith(".so") || e.name == "resources.arsc"
                        writer.add(e.name, bytes, stored, e.time)
                    }
                }
                writer.finish()
                signV2File(ctx, unsigned, out)
                ZipFile(out).use { z ->
                    require(z.getEntry("AndroidManifest.xml") != null) { "Split verify fail: $outName" }
                }
                results.add(out)
            } finally {
                try { writer.closeQuietly() } catch (e: Exception) {}
                unsigned.delete()
            }
        }
        progress("Split clone তৈরি (${results.size}টা APK)")
        return results
    }

    private fun shouldReplaceEntry(name: String, size: Long): Boolean {
        val n = name.lowercase()
        if (n.endsWith(".dex") || n.endsWith(".so") || n == "resources.arsc") return true
        if (size > 24L * 1024 * 1024) return false
        val skip = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".mp4", ".mp3", ".ogg", ".wav",
            ".ttf", ".otf", ".woff", ".woff2", ".zip", ".gz", ".xz", ".7z", ".pdf")
        return skip.none { n.endsWith(it) }
    }

    /**
     * Same-length package rename inside raw bytes (dex, .so, assets, arsc).
     * Replaces oldPkg only where it is a package/authority/permission reference:
     * followed by end, '.', ':', ';', '/' or '"' with a lowercase next segment.
     * Class-name strings like com.old.MainActivity (capital segment) are left alone.
     */
    fun smartReplace(data: ByteArray, oldPkg: String, newPkg: String): ByteArray {
        if (oldPkg.length != newPkg.length) return data
        var result = replaceVariant(data, oldPkg.toByteArray(Charsets.UTF_8), newPkg.toByteArray(Charsets.UTF_8), 1)
        result = replaceVariant(result, oldPkg.toByteArray(Charsets.UTF_16LE), newPkg.toByteArray(Charsets.UTF_16LE), 2)
        return result
    }

    private fun replaceVariant(data: ByteArray, oldB: ByteArray, newB: ByteArray, unit: Int): ByteArray {
        if (data.size < oldB.size) return data
        var out: ByteArray? = null
        var i = 0
        val first = oldB[0]
        while (i <= data.size - oldB.size) {
            if (data[i] != first) { i += unit; continue }
            var match = true
            for (j in oldB.indices) if (data[i + j] != oldB[j]) { match = false; break }
            if (match) {
                val after = i + oldB.size
                val nextChar: Char? = if (after + unit - 1 < data.size) {
                    if (unit == 1) data[after].toInt().toChar()
                    else (data[after].toInt() and 0xff or ((data[after + 1].toInt() and 0xff) shl 8)).toChar()
                } else null
                val afterNext: Char? = if (after + unit * 2 - 1 < data.size) {
                    if (unit == 1) data[after + 1].toInt().toChar()
                    else (data[after + 2].toInt() and 0xff or ((data[after + 3].toInt() and 0xff) shl 8)).toChar()
                } else null
                val beforeOk = i == 0 || run {
                    val pc = if (unit == 1) data[i - 1].toInt().toChar()
                             else if (i >= 2) (data[i - 2].toInt() and 0xff or ((data[i - 1].toInt() and 0xff) shl 8)).toChar() else ' '
                    !(pc.isLetterOrDigit() || pc == '.' || pc == '_')
                }
                // Permission constants look like com.pkg.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION:
                // an ALL_CAPS segment after the package. That must be renamed too,
                // otherwise the clone redeclares the original app's permission and
                // install fails with INSTALL_FAILED_DUPLICATE_PERMISSION.
                // Class names are CamelCase, so an all-caps segment that ends at a
                // terminator (not a lowercase letter) is a permission, not a class.
                fun charAt(p: Int): Char? = if (p + unit - 1 < data.size) {
                    if (unit == 1) data[p].toInt().toChar()
                    else (data[p].toInt() and 0xff or ((data[p + 1].toInt() and 0xff) shl 8)).toChar()
                } else null
                val permissionSegment = if (nextChar == '.') {
                    var p = after + unit; var segLen = 0; var hasLetter = false
                    while (true) {
                        val c = charAt(p) ?: break
                        if (c in 'A'..'Z' || c in '0'..'9' || c == '_') {
                            if (c in 'A'..'Z') hasLetter = true
                            segLen++; p += unit
                        } else break
                    }
                    val terminator = charAt(p)
                    segLen >= 2 && hasLetter &&
                        (terminator == null || terminator.code == 0 ||
                            !(terminator.isLetterOrDigit() || terminator == '_' || terminator == '.'))
                } else false
                val afterOk = when {
                    nextChar == null -> true
                    nextChar.code == 0 -> true
                    nextChar == '.' -> afterNext != null && (afterNext.isLowerCase() || afterNext.isDigit() || afterNext == '_') || permissionSegment
                    nextChar == ':' || nextChar == ';' || nextChar == '/' || nextChar == '"' || nextChar == '\'' -> true
                    else -> false
                }
                if (beforeOk && afterOk) {
                    if (out == null) out = data.copyOf()
                    System.arraycopy(newB, 0, out, i, newB.size)
                    i = after
                    continue
                }
            }
            i += unit
        }
        return out ?: data
    }

    // ---------- streaming zip writer with alignment ----------
    private fun dosTime(ms: Long): Pair<Int, Int> {
        val c = Calendar.getInstance(); if (ms > 0) c.timeInMillis = ms
        val year = maxOf(1980, c.get(Calendar.YEAR))
        val date = ((year - 1980) shl 9) or ((c.get(Calendar.MONTH) + 1) shl 5) or c.get(Calendar.DAY_OF_MONTH)
        val time = (c.get(Calendar.HOUR_OF_DAY) shl 11) or (c.get(Calendar.MINUTE) shl 5) or (c.get(Calendar.SECOND) / 2)
        return time to date
    }

    private class StreamingZipWriter(file: File) {
        private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 20)
        private var offset = 0L
        private data class Central(val name: ByteArray, val method: Int, val time: Int, val date: Int,
                                   val crc: Long, val compSize: Long, val size: Long, val localOffset: Long)
        private val central = mutableListOf<Central>()
        private var finished = false
        private fun write(b: ByteArray) { out.write(b); offset += b.size }
        private fun w16(v: Int) { write(byteArrayOf(v.toByte(), (v shr 8).toByte())) }
        private fun w32(v: Long) { write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())) }

        fun add(name: String, data: ByteArray, stored: Boolean, timeMs: Long) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val crc = CRC32(); crc.update(data)
            val compressed: ByteArray
            val method: Int
            if (stored) { compressed = data; method = 0 } else {
                val def = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                def.setInput(data); def.finish()
                val buf = ByteArrayOutputStream(); val tmp = ByteArray(65536)
                while (!def.finished()) { val n = def.deflate(tmp); buf.write(tmp, 0, n) }
                def.end(); compressed = buf.toByteArray(); method = 8
            }
            val align = if (stored && name.endsWith(".so")) 16384 else if (stored && name == "resources.arsc") 4096 else 4
            var extraLen = 0
            if (stored) {
                val dataOffset = offset + 30 + nameBytes.size
                extraLen = ((align - dataOffset % align) % align).toInt()
                if (extraLen in 1..3) extraLen += align
            }
            val localOffset = offset
            val (time, date) = dosTime(timeMs)
            w32(0x04034b50); w16(if (method == 8) 20 else 10); w16(0x800); w16(method)
            w16(time); w16(date); w32(crc.value); w32(compressed.size.toLong()); w32(data.size.toLong())
            w16(nameBytes.size); w16(extraLen)
            write(nameBytes)
            if (extraLen >= 4) {
                w16(0xd935); w16(extraLen - 4)
                write(ByteArray(extraLen - 4))
            }
            write(compressed)
            central.add(Central(nameBytes, method, time, date, crc.value, compressed.size.toLong(), data.size.toLong(), localOffset))
        }

        fun finish() {
            if (finished) return
            val cdOffset = offset
            for (c in central) {
                w32(0x02014b50); w16(20); w16(if (c.method == 8) 20 else 10)
                w16(0x800); w16(c.method); w16(c.time); w16(c.date)
                w32(c.crc); w32(c.compSize); w32(c.size)
                w16(c.name.size); w16(0); w16(0); w16(0); w16(0)
                w32(0); w32(c.localOffset)
                write(c.name)
            }
            val cdSize = offset - cdOffset
            w32(0x06054b50); w16(0); w16(0); w16(central.size); w16(central.size)
            w32(cdSize); w32(cdOffset); w16(0)
            out.flush(); out.close(); finished = true
        }
        fun closeQuietly() { if (!finished) { try { out.close() } catch (e: Exception) {} } }
    }

    // ---------- APK Signature Scheme v2 ----------
    private fun lp(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in 0..3) out.write((b.size shr (8 * i)) and 0xff)
        out.write(b); return out.toByteArray()
    }
    private fun u32le(v: Int): ByteArray = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun u64le(v: Long): ByteArray { val b = ByteArray(8); for (i in 0..7) b[i] = (v shr (8 * i)).toByte(); return b }

    private fun signV2(ctx: Context, apk: ByteArray): ByteArray {
        // locate EOCD
        var eocd = -1
        for (i in apk.size - 22 downTo 0) {
            if (apk[i] == 0x50.toByte() && apk[i + 1] == 0x4b.toByte() && apk[i + 2] == 5.toByte() && apk[i + 3] == 6.toByte()) { eocd = i; break }
        }
        require(eocd >= 0) { "EOCD not found" }
        val buf = ByteBuffer.wrap(apk).order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = buf.getInt(eocd + 12); val cdOffset = buf.getInt(eocd + 16)
        val before = apk.copyOfRange(0, cdOffset)
        val cd = apk.copyOfRange(cdOffset, cdOffset + cdSize)
        val eocdBytes = apk.copyOfRange(eocd, apk.size)
        // digest version of EOCD: CD offset = signing block start (= cdOffset)
        val eocdForDigest = eocdBytes.copyOf()
        ByteBuffer.wrap(eocdForDigest).order(ByteOrder.LITTLE_ENDIAN).putInt(16, cdOffset)

        val chunkDigests = mutableListOf<ByteArray>()
        for (section in listOf(before, cd, eocdForDigest)) {
            var i = 0
            if (section.isEmpty()) {
                val md = MessageDigest.getInstance("SHA-256")
                md.update(0xa5.toByte()); md.update(u32le(0)); chunkDigests.add(md.digest())
            }
            while (i < section.size) {
                val len = minOf(1024 * 1024, section.size - i)
                val md = MessageDigest.getInstance("SHA-256")
                md.update(0xa5.toByte()); md.update(u32le(len)); md.update(section, i, len)
                chunkDigests.add(md.digest()); i += len
            }
        }
        val topMd = MessageDigest.getInstance("SHA-256")
        topMd.update(0x5a.toByte()); topMd.update(u32le(chunkDigests.size))
        for (d in chunkDigests) topMd.update(d)
        val topDigest = topMd.digest()

        val (privateKey, cert) = getOrCreateKey()
        val alg = 0x0103 // RSA PKCS1 v1.5 SHA-256
        val digestsSeq = lp(u32le(alg) + lp(topDigest))
        val certsSeq = lp(cert.encoded)
        val signedData = lp(digestsSeq) + lp(certsSeq) + lp(ByteArray(0))
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey); signer.update(signedData)
        val sig = signer.sign()
        val sigsSeq = lp(u32le(alg) + lp(sig))
        val signerContent = lp(signedData) + lp(sigsSeq) + lp(cert.publicKey.encoded)
        val v2Value = lp(lp(signerContent))
        val pairLen = 4L + v2Value.size
        val pair = u64le(pairLen) + u32le(0x7109871a) + v2Value
        val blockSize = pair.size + 8L + 16L
        val block = u64le(blockSize) + pair + u64le(blockSize) + "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
        val finalEocd = eocdBytes.copyOf()
        ByteBuffer.wrap(finalEocd).order(ByteOrder.LITTLE_ENDIAN).putInt(16, cdOffset + block.size)
        return before + block + cd + finalEocd
    }

    // Streaming v2 signer for large APKs: digests and copies in 1MB chunks.
    private fun signV2File(ctx: Context, unsigned: File, outFile: File) {
        val raf = RandomAccessFile(unsigned, "r")
        val len = raf.length()
        var eocd = -1L
        val tailSize = minOf(len, 65557L).toInt()
        val tail = ByteArray(tailSize)
        raf.seek(len - tailSize); raf.readFully(tail)
        for (i in tailSize - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() && tail[i + 2] == 5.toByte() && tail[i + 3] == 6.toByte()) { eocd = len - tailSize + i; break }
        }
        require(eocd >= 0) { "EOCD not found" }
        val eocdBytes = ByteArray((len - eocd).toInt())
        raf.seek(eocd); raf.readFully(eocdBytes)
        val ebuf = ByteBuffer.wrap(eocdBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = ebuf.getInt(12).toLong() and 0xffffffffL
        val cdOffset = ebuf.getInt(16).toLong() and 0xffffffffL
        val eocdForDigest = eocdBytes.copyOf()
        ByteBuffer.wrap(eocdForDigest).order(ByteOrder.LITTLE_ENDIAN).putInt(16, cdOffset.toInt())

        val chunkDigests = mutableListOf<ByteArray>()
        fun digestSection(start: Long, size: Long, overrideBytes: ByteArray? = null) {
            if (size == 0L && overrideBytes == null) {
                val md = MessageDigest.getInstance("SHA-256")
                md.update(0xa5.toByte()); md.update(u32le(0)); chunkDigests.add(md.digest()); return
            }
            var pos = 0L
            val buf = ByteArray(1024 * 1024)
            while (pos < size) {
                val n = minOf(buf.size.toLong(), size - pos).toInt()
                if (overrideBytes != null) System.arraycopy(overrideBytes, pos.toInt(), buf, 0, n)
                else { raf.seek(start + pos); raf.readFully(buf, 0, n) }
                val md = MessageDigest.getInstance("SHA-256")
                md.update(0xa5.toByte()); md.update(u32le(n)); md.update(buf, 0, n)
                chunkDigests.add(md.digest()); pos += n
            }
        }
        digestSection(0, cdOffset)
        digestSection(cdOffset, cdSize)
        digestSection(0, eocdForDigest.size.toLong(), eocdForDigest)
        val topMd = MessageDigest.getInstance("SHA-256")
        topMd.update(0x5a.toByte()); topMd.update(u32le(chunkDigests.size))
        for (d in chunkDigests) topMd.update(d)
        val topDigest = topMd.digest()

        val (privateKey, cert) = getOrCreateKey()
        val alg = 0x0103
        val digestsSeq = lp(u32le(alg) + lp(topDigest))
        val certsSeq = lp(cert.encoded)
        val signedData = lp(digestsSeq) + lp(certsSeq) + lp(ByteArray(0))
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey); signer.update(signedData)
        val sig = signer.sign()
        val sigsSeq = lp(u32le(alg) + lp(sig))
        val signerContent = lp(signedData) + lp(sigsSeq) + lp(cert.publicKey.encoded)
        val v2Value = lp(lp(signerContent))
        val pair = u64le(4L + v2Value.size) + u32le(0x7109871a) + v2Value
        val blockSize = pair.size + 8L + 16L
        val block = u64le(blockSize) + pair + u64le(blockSize) + "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
        val finalEocd = eocdBytes.copyOf()
        ByteBuffer.wrap(finalEocd).order(ByteOrder.LITTLE_ENDIAN).putInt(16, (cdOffset + block.size).toInt())

        BufferedOutputStream(FileOutputStream(outFile), 1 shl 20).use { out ->
            FileInputStream(unsigned).use { input ->
                var remaining = cdOffset
                val buf = ByteArray(1 shl 20)
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n); remaining -= n
                }
                out.write(block)
                // central directory follows in the same stream
                var cdRemaining = cdSize
                while (cdRemaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), cdRemaining).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n); cdRemaining -= n
                }
            }
            out.write(finalEocd)
        }
        raf.close()
    }

    private fun getOrCreateKey(): Pair<java.security.PrivateKey, X509Certificate> {
        val ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null)
        val alias = "xeno_cloner_key"
        if (!ks.containsAlias(alias)) {
            val start = Calendar.getInstance(); val end = Calendar.getInstance(); end.add(Calendar.YEAR, 25)
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setCertificateSubject(X500Principal("CN=XENO App Cloner, O=XENO Technology"))
                .setCertificateSerialNumber(java.math.BigInteger.ONE)
                .setCertificateNotBefore(start.time)
                .setCertificateNotAfter(end.time)
                .build()
            val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            gen.initialize(spec); gen.generateKeyPair()
        }
        val entry = ks.getEntry(alias, null) as KeyStore.PrivateKeyEntry
        return entry.privateKey to (entry.certificate as X509Certificate)
    }

    // ---------- binary XML (AXML) ----------
    private class StringPool(val strings: MutableList<String>, val utf8: Boolean, val styleCount: Int, val styleOffsets: IntArray, val stylesData: ByteArray)

    private fun parseStringPool(data: ByteArray, chunkStart: Int): StringPool {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = buf.getShort(chunkStart + 2).toInt() and 0xffff
        val chunkSize = buf.getInt(chunkStart + 4)
        val stringCount = buf.getInt(chunkStart + 8)
        val styleCount = buf.getInt(chunkStart + 12)
        val flags = buf.getInt(chunkStart + 16)
        val stringsStart = buf.getInt(chunkStart + 20)
        val stylesStart = buf.getInt(chunkStart + 24)
        val utf8 = (flags and 0x100) != 0
        val offsetsPos = chunkStart + headerSize
        val strings = mutableListOf<String>()
        for (i in 0 until stringCount) {
            val off = buf.getInt(offsetsPos + i * 4)
            val pos = chunkStart + stringsStart + off
            strings.add(if (utf8) decodeUtf8(data, pos) else decodeUtf16(data, pos))
        }
        val styleOffsets = IntArray(styleCount)
        for (i in 0 until styleCount) styleOffsets[i] = buf.getInt(offsetsPos + (stringCount + i) * 4)
        val stylesData = if (styleCount > 0 && stylesStart > 0)
            data.copyOfRange(chunkStart + stylesStart, chunkStart + chunkSize) else ByteArray(0)
        return StringPool(strings, utf8, styleCount, styleOffsets, stylesData)
    }

    private fun decodeUtf8(data: ByteArray, pos: Int): String {
        var p = pos
        fun len(): Int {
            var v = data[p++].toInt() and 0xff
            if (v and 0x80 != 0) v = ((v and 0x7f) shl 8) or (data[p++].toInt() and 0xff)
            return v
        }
        len() // char len
        val byteLen = len()
        return String(data, p, byteLen, Charsets.UTF_8)
    }
    private fun decodeUtf16(data: ByteArray, pos: Int): String {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var p = pos
        var len = buf.getShort(p).toInt() and 0xffff; p += 2
        if (len and 0x8000 != 0) { len = ((len and 0x7fff) shl 16) or (buf.getShort(p).toInt() and 0xffff); p += 2 }
        val chars = CharArray(len)
        for (i in 0 until len) { chars[i] = buf.getShort(p).toInt().toChar(); p += 2 }
        return String(chars)
    }
    private fun encodeLenUtf8(out: ByteArrayOutputStream, len: Int) {
        if (len < 0x80) out.write(len) else { out.write((len shr 8) or 0x80); out.write(len and 0xff) }
    }
    private fun buildStringPool(pool: StringPool): ByteArray {
        val stringsData = ByteArrayOutputStream()
        val offsets = IntArray(pool.strings.size)
        for ((i, s) in pool.strings.withIndex()) {
            offsets[i] = stringsData.size()
            if (pool.utf8) {
                val bytes = s.toByteArray(Charsets.UTF_8)
                encodeLenUtf8(stringsData, s.length); encodeLenUtf8(stringsData, bytes.size)
                stringsData.write(bytes); stringsData.write(0)
            } else {
                val len = s.length
                if (len < 0x8000) { stringsData.write(len and 0xff); stringsData.write((len shr 8) and 0xff) }
                else {
                    val hi = 0x8000 or (len shr 16); stringsData.write(hi and 0xff); stringsData.write((hi shr 8) and 0xff)
                    stringsData.write(len and 0xff); stringsData.write((len shr 8) and 0xff)
                }
                for (ch in s) { stringsData.write(ch.code and 0xff); stringsData.write((ch.code shr 8) and 0xff) }
                stringsData.write(0); stringsData.write(0)
            }
        }
        while (stringsData.size() % 4 != 0) stringsData.write(0)
        val headerSize = 28
        val stringsStart = headerSize + (pool.strings.size + pool.styleCount) * 4
        val stylesStart = if (pool.styleCount > 0) stringsStart + stringsData.size() else 0
        val chunkSize = stringsStart + stringsData.size() + pool.stylesData.size
        val out = ByteArrayOutputStream()
        fun w16(v: Int) { out.write(v and 0xff); out.write((v shr 8) and 0xff) }
        fun w32(v: Int) { for (i in 0..3) out.write((v shr (8 * i)) and 0xff) }
        w16(0x0001); w16(headerSize); w32(chunkSize)
        w32(pool.strings.size); w32(pool.styleCount); w32(if (pool.utf8) 0x100 else 0)
        w32(stringsStart); w32(stylesStart)
        for (o in offsets) w32(o)
        for (o in pool.styleOffsets) w32(o)
        out.write(stringsData.toByteArray())
        out.write(pool.stylesData)
        return out.toByteArray()
    }

    private fun patchManifest(data: ByteArray, oldPkg: String, newPkg: String, stripSplit: Boolean = true): ByteArray {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val fileHeaderSize = buf.getShort(2).toInt() and 0xffff
        var pos = fileHeaderSize
        var pool: StringPool? = null
        var poolStart = -1; var poolSize = 0
        // first pass: find string pool
        while (pos + 8 <= data.size) {
            val type = buf.getShort(pos).toInt() and 0xffff
            val size = buf.getInt(pos + 4)
            if (size <= 0) break
            if (type == 0x0001) { pool = parseStringPool(data, pos); poolStart = pos; poolSize = size; break }
            pos += size
        }
        val sp = pool ?: return data
        fun addString(s: String): Int { sp.strings.add(s); return sp.strings.size - 1 }
        // walk chunks, patch attribute rawValue indices (positions relative to original data)
        val patches = mutableListOf<Pair<Int, Int>>() // file offset of u32 -> new string index
        pos = fileHeaderSize
        while (pos + 8 <= data.size) {
            val type = buf.getShort(pos).toInt() and 0xffff
            val headerSize = buf.getShort(pos + 2).toInt() and 0xffff
            val size = buf.getInt(pos + 4)
            if (size <= 0) break
            if (type == 0x0102) { // start element
                val nameIdx = buf.getInt(pos + 20)
                val elem = sp.strings.getOrElse(nameIdx) { "" }
                val attrStart = buf.getShort(pos + 24).toInt() and 0xffff
                val attrSize = buf.getShort(pos + 26).toInt() and 0xffff
                val attrCount = buf.getShort(pos + 28).toInt() and 0xffff
                for (i in 0 until attrCount) {
                    val aPos = pos + 16 + attrStart + i * attrSize
                    if (aPos + 20 > pos + size) break
                    val aNameIdx = buf.getInt(aPos + 4)
                    val rawIdx = buf.getInt(aPos + 8)
                    if (rawIdx < 0 || rawIdx >= sp.strings.size) continue
                    val attr = sp.strings.getOrElse(aNameIdx) { "" }
                    val value = sp.strings[rawIdx]
                    var newValue: String? = null
                    // Class-name attributes must keep the original package (classes
                    // still live under it); everything else that references the
                    // package (authorities, permissions, deep-link scheme/host,
                    // meta-data, queries, process, affinity) moves to the clone.
                    val classNameAttr = attr == "name" && elem in setOf(
                        "activity", "activity-alias", "service", "receiver", "provider", "application", "instrumentation")
                    // Custom permissions MUST move to the clone package. Their names
                    // end in an ALL_CAPS segment (e.g.
                    // com.facebook.aura.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION),
                    // which the class-name guard below used to skip, causing
                    // INSTALL_FAILED_DUPLICATE_PERMISSION on install.
                    val permissionElem = elem in setOf(
                        "permission", "permission-group", "permission-tree",
                        "uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")
                    val permissionAttr = attr in setOf(
                        "permission", "readPermission", "writePermission", "permissionGroup")
                    var mutatePool = false
                    when {
                        permissionElem && attr == "name" && value.contains(oldPkg) -> {
                            newValue = value.replace(oldPkg, newPkg); mutatePool = true
                        }
                        permissionAttr && value.contains(oldPkg) -> {
                            newValue = value.replace(oldPkg, newPkg); mutatePool = true
                        }
                        elem == "manifest" && attr == "package" -> { newValue = newPkg; mutatePool = true }
                        // Strip split requirements: splits are merged into one APK,
                        // otherwise install fails with "missing split".
                        stripSplit && attr in setOf("isSplitRequired", "requiredSplitTypes", "splitTypes") -> newValue = ""
                        attr == "sharedUserId" -> { newValue = newPkg; mutatePool = true }
                        elem == "application" && attr == "label" && !value.startsWith("@") && value.isNotEmpty() ->
                            newValue = "$value 2"
                        !classNameAttr && attr !in setOf("parentActivityName", "targetActivity") &&
                            value.contains(oldPkg) -> {
                            val replaced = value.replace(oldPkg, newPkg)
                            // Only take it if the package appears as a package/authority/
                            // scheme reference, not inside a class name (capital segment).
                            val idx = value.indexOf(oldPkg)
                            val after = value.getOrNull(idx + oldPkg.length)
                            val afterNext = value.getOrNull(idx + oldPkg.length + 1)
                            // ALL_CAPS segment after the package = permission constant
                            val seg = if (after == '.') value.substring(idx + oldPkg.length + 1)
                                .takeWhile { it in 'A'..'Z' || it in '0'..'9' || it == '_' } else ""
                            val segEnd = value.getOrNull(idx + oldPkg.length + 1 + seg.length)
                            val permissionRef = seg.length >= 2 && seg.any { it in 'A'..'Z' } &&
                                (segEnd == null || !(segEnd.isLetterOrDigit() || segEnd == '_' || segEnd == '.'))
                            val okRef = after == null || after in ":;/\"' " || permissionRef ||
                                (after == '.' && afterNext != null && (afterNext.isLowerCase() || afterNext.isDigit() || afterNext == '_'))
                            if (okRef) newValue = replaced
                        }
                    }
                    if (newValue != null && newValue != value) {
                        if (mutatePool) {
                            // Rewrite the pool entry itself so every reference
                            // (declaration + uses-permission + receiver permission)
                            // moves together and no original permission string
                            // remains anywhere in the manifest.
                            sp.strings[rawIdx] = newValue
                        } else {
                            val idx = addString(newValue)
                            patches.add((aPos + 8) to idx)          // rawValue
                            val dataType = data[aPos + 15].toInt() and 0xff
                            if (dataType == 0x03) patches.add((aPos + 16) to idx) // typed string value
                        }
                    }
                }
            }
            pos += size
        }
        // Final sweep: no original-package permission/package string may remain
        // in the manifest pool, wherever it was referenced (meta-data included).
        // Class-name strings (CamelCase segment) intentionally stay, because the
        // clone's classes still live under the original package name.
        for (i in sp.strings.indices) {
            val s = sp.strings[i]
            if (s == oldPkg) { sp.strings[i] = newPkg; continue }
            if (!s.startsWith("$oldPkg.")) continue
            val rest = s.substring(oldPkg.length + 1)
            val seg = rest.takeWhile { it in 'A'..'Z' || it in '0'..'9' || it == '_' }
            val segEnd = rest.getOrNull(seg.length)
            val isPermission = (seg.length >= 2 && seg.any { it in 'A'..'Z' } &&
                (segEnd == null || !(segEnd.isLetterOrDigit() || segEnd == '_' || segEnd == '.'))) ||
                rest.startsWith("permission.") || rest.startsWith("permissions.")
            if (isPermission) sp.strings[i] = s.replace(oldPkg, newPkg)
        }
        val newPool = buildStringPool(sp)
        val out = ByteArrayOutputStream()
        out.write(data, 0, poolStart)
        out.write(newPool)
        val restStart = poolStart + poolSize
        val rest = data.copyOfRange(restStart, data.size)
        val restBuf = ByteBuffer.wrap(rest).order(ByteOrder.LITTLE_ENDIAN)
        for ((off, idx) in patches) {
            val rel = off - restStart
            if (rel >= 0 && rel + 4 <= rest.size) restBuf.putInt(rel, idx)
        }
        out.write(rest)
        val result = out.toByteArray()
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).putInt(4, result.size)
        return result
    }

    private fun patchArsc(data: ByteArray, oldPkg: String, newPkg: String): ByteArray {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val fileHeaderSize = buf.getShort(2).toInt() and 0xffff
        val out = ByteArrayOutputStream()
        out.write(data, 0, fileHeaderSize)
        var pos = fileHeaderSize
        while (pos + 8 <= data.size) {
            val type = buf.getShort(pos).toInt() and 0xffff
            val size = buf.getInt(pos + 4)
            if (size <= 0 || pos + size > data.size) { out.write(data, pos, data.size - pos); break }
            when (type) {
                0x0001 -> { // global string pool
                    val pool = parseStringPool(data, pos)
                    for (i in pool.strings.indices) {
                        if (pool.strings[i].contains(oldPkg)) pool.strings[i] = pool.strings[i].replace(oldPkg, newPkg)
                    }
                    out.write(buildStringPool(pool))
                }
                0x0200 -> { // package chunk: name is 128 UTF-16 chars at +12
                    val chunk = data.copyOfRange(pos, pos + size)
                    val cb = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until 128) cb.putShort(12 + i * 2, 0)
                    val name = newPkg.take(127)
                    for (i in name.indices) cb.putShort(12 + i * 2, name[i].code.toShort())
                    out.write(chunk)
                }
                else -> out.write(data, pos, size)
            }
            pos += size
        }
        val result = out.toByteArray()
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).putInt(4, result.size)
        return result
    }
}
