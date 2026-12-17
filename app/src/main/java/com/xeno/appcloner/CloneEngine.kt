package com.xeno.appcloner

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.File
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
    fun makeCloneApk(ctx: Context, srcApk: File, oldPkg: String, newPkg: String, outFile: File, splitApks: List<File> = emptyList(), progress: (String) -> Unit) {
        progress("APK পড়া হচ্ছে…")
        val zip = ZipFile(srcApk)
        val entries = mutableListOf<ZipEntryData>()
        val en = zip.entries()
        while (en.hasMoreElements()) {
            val e = en.nextElement()
            if (e.isDirectory) continue
            val upper = e.name.uppercase()
            if (upper.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".RSA") ||
                    upper.endsWith(".DSA") || upper.endsWith(".EC") || upper.endsWith(".MF"))) continue
            var bytes = zip.getInputStream(e).readBytes()
            when (e.name) {
                "AndroidManifest.xml" -> { progress("Package name বদলানো হচ্ছে…"); bytes = patchManifest(bytes, oldPkg, newPkg) }
                "resources.arsc" -> { progress("Resources ঠিক করা হচ্ছে…"); bytes = smartReplace(patchArsc(bytes, oldPkg, newPkg), oldPkg, newPkg) }
                else -> bytes = smartReplace(bytes, oldPkg, newPkg)
            }
            val stored = e.method == java.util.zip.ZipEntry.STORED || e.name.endsWith(".so") || e.name == "resources.arsc"
            entries.add(ZipEntryData(e.name, bytes, stored, e.time))
        }
        zip.close()
        // Merge useful parts of split APKs (native libs, assets, dex, res) into the clone
        if (splitApks.isNotEmpty()) {
            progress("Split APK merge করা হচ্ছে…")
            val existing = entries.map { it.name }.toMutableSet()
            var dexCount = entries.count { it.name.matches(Regex("classes\\d*\\.dex")) }
            for (split in splitApks) {
                try {
                    val sz = ZipFile(split)
                    val se = sz.entries()
                    while (se.hasMoreElements()) {
                        val e = se.nextElement()
                        if (e.isDirectory) continue
                        val n = e.name
                        if (n == "AndroidManifest.xml" || n == "resources.arsc") continue
                        if (n.uppercase().startsWith("META-INF/")) continue
                        var target = n
                        if (n.matches(Regex("classes\\d*\\.dex"))) {
                            dexCount++
                            target = if (dexCount == 1) "classes.dex" else "classes$dexCount.dex"
                        } else if (target in existing) continue
                        if (!(target.startsWith("lib/") || target.startsWith("assets/") ||
                                target.startsWith("res/") || target.endsWith(".dex"))) continue
                        val bytes = smartReplace(sz.getInputStream(e).readBytes(), oldPkg, newPkg)
                        val stored = e.method == java.util.zip.ZipEntry.STORED || target.endsWith(".so")
                        entries.add(ZipEntryData(target, bytes, stored, e.time))
                        existing.add(target)
                    }
                    sz.close()
                } catch (ex: Exception) { /* skip unreadable split */ }
            }
        }
        progress("Clone APK বানানো হচ্ছে…")
        val unsigned = writeZip(entries)
        progress("Sign করা হচ্ছে…")
        val signed = signV2(ctx, unsigned)
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(signed)
        progress("হয়ে গেছে")
    }

    private data class ZipEntryData(val name: String, val data: ByteArray, val stored: Boolean, val time: Long)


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
        while (i <= data.size - oldB.size) {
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
                val afterOk = when {
                    nextChar == null -> true
                    nextChar.code == 0 -> true
                    nextChar == '.' -> afterNext != null && (afterNext.isLowerCase() || afterNext.isDigit() || afterNext == '_')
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

    // ---------- zip writer with alignment ----------
    private fun dosTime(ms: Long): Pair<Int, Int> {
        val c = Calendar.getInstance(); if (ms > 0) c.timeInMillis = ms
        val year = maxOf(1980, c.get(Calendar.YEAR))
        val date = ((year - 1980) shl 9) or ((c.get(Calendar.MONTH) + 1) shl 5) or c.get(Calendar.DAY_OF_MONTH)
        val time = (c.get(Calendar.HOUR_OF_DAY) shl 11) or (c.get(Calendar.MINUTE) shl 5) or (c.get(Calendar.SECOND) / 2)
        return time to date
    }

    private fun writeZip(entries: List<ZipEntryData>): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        fun w16(v: Int, s: ByteArrayOutputStream = out) { s.write(v and 0xff); s.write((v shr 8) and 0xff) }
        fun w32(v: Long, s: ByteArrayOutputStream = out) { for (i in 0..3) s.write(((v shr (8 * i)) and 0xff).toInt()) }
        for (e in entries) {
            val nameBytes = e.name.toByteArray(Charsets.UTF_8)
            val crc = CRC32(); crc.update(e.data)
            val compressed: ByteArray
            val method: Int
            if (e.stored) { compressed = e.data; method = 0 } else {
                val def = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                def.setInput(e.data); def.finish()
                val buf = ByteArrayOutputStream(); val tmp = ByteArray(65536)
                while (!def.finished()) { val n = def.deflate(tmp); buf.write(tmp, 0, n) }
                def.end(); compressed = buf.toByteArray(); method = 8
            }
            val align = if (e.stored && e.name.endsWith(".so")) 16384 else if (e.stored && e.name == "resources.arsc") 4096 else 4
            var extraLen = 0
            if (e.stored) {
                val offset = out.size() + 30 + nameBytes.size
                extraLen = ((align - offset % align) % align)
                if (extraLen in 1..3) extraLen += align
            }
            val localOffset = out.size()
            val (time, date) = dosTime(e.time)
            w32(0x04034b50); w16(if (method == 8) 20 else 10); w16(0x800); w16(method)
            w16(time); w16(date); w32(crc.value); w32(compressed.size.toLong()); w32(e.data.size.toLong())
            w16(nameBytes.size); w16(extraLen)
            out.write(nameBytes)
            if (extraLen >= 4) {
                w16(0xd935); w16(extraLen - 4)
                repeat(extraLen - 4) { out.write(0) }
            }
            out.write(compressed)
            // central
            w32(0x02014b50, central); w16(20, central); w16(if (method == 8) 20 else 10, central)
            w16(0x800, central); w16(method, central); w16(time, central); w16(date, central)
            w32(crc.value, central); w32(compressed.size.toLong(), central); w32(e.data.size.toLong(), central)
            w16(nameBytes.size, central); w16(0, central); w16(0, central); w16(0, central); w16(0, central)
            w32(0, central); w32(localOffset.toLong(), central)
            central.write(nameBytes)
        }
        val cdOffset = out.size()
        out.write(central.toByteArray())
        w32(0x06054b50); w16(0); w16(0); w16(entries.size); w16(entries.size)
        w32(central.size().toLong()); w32(cdOffset.toLong()); w16(0)
        return out.toByteArray()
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

    private fun patchManifest(data: ByteArray, oldPkg: String, newPkg: String): ByteArray {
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
                    when {
                        elem == "manifest" && attr == "package" -> newValue = newPkg
                        attr == "authorities" && value.contains(oldPkg) -> newValue = value.replace(oldPkg, newPkg)
                        attr == "sharedUserId" -> newValue = newPkg
                        attr == "taskAffinity" && value.contains(oldPkg) -> newValue = value.replace(oldPkg, newPkg)
                        (elem == "permission" || elem == "permission-group" || elem == "permission-tree") && attr == "name" && value.startsWith("$oldPkg.") ->
                            newValue = newPkg + value.removePrefix(oldPkg)
                        (elem == "uses-permission" || elem == "uses-permission-sdk-23") && attr == "name" && value.startsWith("$oldPkg.") ->
                            newValue = newPkg + value.removePrefix(oldPkg)
                        elem == "package" && attr == "name" && value == oldPkg -> newValue = newPkg
                        elem == "application" && attr == "label" && !value.startsWith("@") && value.isNotEmpty() ->
                            newValue = "$value 2"
                        elem == "meta-data" && attr == "value" && value.contains(oldPkg) && value.contains("provider", true) ->
                            newValue = value.replace(oldPkg, newPkg)
                    }
                    if (newValue != null && newValue != value) {
                        val idx = addString(newValue)
                        patches.add((aPos + 8) to idx)          // rawValue
                        val dataType = data[aPos + 15].toInt() and 0xff
                        if (dataType == 0x03) patches.add((aPos + 16) to idx) // typed string value
                    }
                }
            }
            pos += size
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
