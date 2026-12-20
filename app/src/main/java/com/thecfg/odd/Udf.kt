package com.thecfg.odd

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * UDF(ECMA-167 / OSTA UDF 1.02 ~ 2.60) 읽기 전용 파서. 블록 크기 2048(광학 디스크)만 지원.
 *
 * 기존 구조(IsoEntry = extent + size, 연속 데이터)에 맞춰 다음처럼 표현한다.
 *  - 파일: extent = 데이터 시작 절대 섹터, size = 파일 크기 (연속 배치된 파일만 정확히 읽힘)
 *  - 폴더: extent = 폴더 File Entry 의 절대 섹터, size = 0
 * 지원: 일반 파티션, Metadata 파티션(UDF 2.50+, Blu-ray), short/long/extended AD, AED 연속 영역,
 *       ICB 내장 폴더(Linux mkudffs 등).
 * 미지원: VAT(추가 기록형 CD-R/RW), 조각난(비연속) 파일, ICB 내장 파일(작은 파일), 스트림.
 */
internal class UdfMap(val phys: Boolean, val dataStart: Long, val runs: List<LongArray>)   // runs: [메타 블록, 절대 섹터, 블록 수]

internal class UdfVol(val maps: MutableList<UdfMap>) {
    /** (파티션 참조, 논리 블록) → 절대 섹터. 실패하면 -1 */
    fun lba(ref: Int, blk: Long): Long {
        val m = maps.getOrNull(ref) ?: return -1
        if (m.phys) return m.dataStart + blk
        for (r in m.runs) if (blk >= r[0] && blk < r[0] + r[2]) return r[1] + (blk - r[0])
        return -1
    }

    /** 절대 섹터가 속한 파티션 참조 (Metadata 영역이면 그 파티션, 아니면 첫 일반 파티션) */
    fun refOf(abs: Long): Int {
        for ((i, m) in maps.withIndex()) if (!m.phys) for (r in m.runs) if (abs >= r[1] && abs < r[1] + r[2]) return i
        return maps.indexOfFirst { it.phys }.coerceAtLeast(0)
    }

    /** 파일 데이터의 절대 섹터. short_ad 는 ICB 의 파티션을 따르되 Metadata 면 실제 데이터가 있는 일반 파티션을 쓴다 */
    fun dataLba(ad: UdfAd, feRef: Int): Long {
        if (!ad.short) return lba(ad.ref, ad.blk)
        val m = maps.getOrNull(feRef) ?: return -1
        return m.dataStart + ad.blk
    }
}

internal class UdfAd(val type: Int, val len: Long, val blk: Long, val ref: Int, val short: Boolean)
internal class UdfFe(val type: Int, val size: Long, val ads: List<UdfAd>, val embedded: ByteArray?, val ref: Int)

internal class UdfFs(private val v: UdfVol) : DiscFs {
    override fun list(src: SectorSource, ext: Long, size: Long, limit: Int): List<IsoEntry> = Udf.list(src, v, ext, limit)
}

object Udf {
    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 255
    private fun u16(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
    private fun u32(b: ByteArray, o: Int): Long = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
    private fun u64(b: ByteArray, o: Int): Long = u32(b, o) or (u32(b, o + 4) shl 32)

    /** OSTA compressed unicode: 첫 바이트가 8 이면 8비트, 16 이면 UTF-16BE */
    private fun decode(b: ByteArray, off: Int, n: Int): String {
        if (n <= 1) return ""
        return if (u8(b, off) == 16) String(b, off + 1, (n - 1) and 1.inv(), Charsets.UTF_16BE)
        else {
            // 8비트 표기인데 실제로는 UTF-8 로 쓴 이미지(일부 제작 도구)도 있어서, 유효한 UTF-8 이면 그렇게 읽는다
            val raw = b.copyOfRange(off + 1, off + n)
            if (raw.any { it < 0 }) {
                runCatching {
                    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString()
                }.getOrNull()?.let { return it }
            }
            String(raw, Charsets.ISO_8859_1)
        }
    }

    /** 고정 길이 dstring (마지막 바이트가 길이) */
    private fun dstrField(b: ByteArray, off: Int, size: Int): String {
        val n = u8(b, off + size - 1)
        return if (n == 0 || n > size - 1) "" else decode(b, off, n).replace("\u0000", "").trim()
    }

    private fun parseAds(
        src: SectorSource, v: UdfVol, b: ByteArray, start: Int, len: Int, kind: Int, ref: Int,
        out: MutableList<UdfAd>, depth: Int,
    ) {
        val sz = when (kind) { 0 -> 8; 1 -> 16; else -> 20 }
        var p = start
        val end = minOf(start + len, b.size)
        while (p + sz <= end) {
            val raw = u32(b, p)
            val l = raw and 0x3FFFFFFFL
            val t = (raw ushr 30).toInt()
            if (l == 0L && t == 0) break
            val blk: Long
            val r: Int
            when (kind) {
                0 -> { blk = u32(b, p + 4); r = ref }
                1 -> { blk = u32(b, p + 4); r = u16(b, p + 8) }
                else -> { blk = u32(b, p + 12); r = u16(b, p + 16) }
            }
            if (t == 3) {                         // 다음 AD 목록이 있는 Allocation Extent Descriptor
                if (depth >= 16) break
                val abs = v.lba(r, blk)
                if (abs < 0) break
                val a = src.read(abs, 1) ?: break
                if (u16(a, 0) != 258) break
                parseAds(src, v, a, 24, minOf(u32(a, 20).toInt(), a.size - 24), kind, r, out, depth + 1)
                break
            }
            out += UdfAd(t, l, blk, r, kind == 0)
            p += sz
        }
    }

    internal fun readFe(src: SectorSource, v: UdfVol, abs: Long): UdfFe? {
        val b = src.read(abs, 1) ?: return null
        val tag = u16(b, 0)
        if (tag != 261 && tag != 266) return null
        val ftype = u8(b, 27)
        val kind = u16(b, 34) and 7
        val size = u64(b, 56)
        val lea: Int
        val lad: Int
        val start: Int
        if (tag == 261) { lea = u32(b, 168).toInt(); lad = u32(b, 172).toInt(); start = 176 }
        else { lea = u32(b, 208).toInt(); lad = u32(b, 212).toInt(); start = 216 }
        val ref = v.refOf(abs)
        val adStart = start + lea
        if (lea < 0 || lad < 0 || adStart > b.size) return null
        if (kind == 3) return UdfFe(ftype, size, emptyList(), b.copyOfRange(adStart, minOf(adStart + lad, b.size)), ref)
        if (kind > 2) return null
        val ads = ArrayList<UdfAd>()
        parseAds(src, v, b, adStart, lad, kind, ref, ads, 0)
        return UdfFe(ftype, size, ads, null, ref)
    }

    private fun readDirData(src: SectorSource, v: UdfVol, fe: UdfFe): ByteArray {
        fe.embedded?.let { return it }
        val bo = ByteArrayOutputStream()
        for (ad in fe.ads) {
            if (ad.type > 1) continue
            val abs = v.lba(if (ad.short) fe.ref else ad.ref, ad.blk)
            if (abs < 0) break
            var left = ad.len
            var pos = abs
            while (left > 0) {
                val n = minOf(16L, (left + 2047) / 2048).toInt()
                val d = src.read(pos, n) ?: return bo.toByteArray()
                bo.write(d, 0, minOf(left, d.size.toLong()).toInt())
                left -= n * 2048L; pos += n
                if (bo.size() > (8 shl 20)) return bo.toByteArray()
            }
        }
        return bo.toByteArray()
    }

    private fun entry(src: SectorSource, v: UdfVol, abs: Long, name: String, dirHint: Boolean): IsoEntry? {
        val fe = readFe(src, v, abs) ?: return null
        if (fe.type == 4 || dirHint) return IsoEntry(name, 0, true, abs)
        if (fe.type != 5 && fe.type != 0) return null          // 심볼릭 링크, 장치 파일 등은 건너뜀
        if (fe.embedded != null) {
            if (fe.size > 0) AppLog.w("UDF: 내장 데이터 파일은 읽을 수 없어요 — $name (${fe.size}바이트)")
            return IsoEntry(name, 0, false, 0)
        }
        var ext = -1L
        var next = -1L
        var total = 0L
        for (ad in fe.ads) {
            if (ad.type > 1) continue
            val a = v.dataLba(ad, fe.ref)
            if (a < 0) break
            if (ext < 0) ext = a
            else if (a != next) { AppLog.w("UDF: 조각난 파일은 앞부분만 읽혀요 — $name"); break }
            next = a + (ad.len + 2047) / 2048
            total += ad.len
        }
        if (ext < 0) return IsoEntry(name, 0, false, 0)
        return IsoEntry(name, minOf(total, fe.size), false, ext)
    }

    internal fun list(src: SectorSource, v: UdfVol, dirAbs: Long, limit: Int): List<IsoEntry> {
        val fe = readFe(src, v, dirAbs) ?: return emptyList()
        val data = readDirData(src, v, fe)
        val out = ArrayList<IsoEntry>()
        var p = 0
        while (p + 38 <= data.size && out.size < limit) {
            if (u16(data, p) != 257) break
            val chr = u8(data, p + 18)
            val lfi = u8(data, p + 19)
            val liu = u16(data, p + 36)
            if (p + 38 + liu + lfi > data.size) break
            if ((chr and 0x0C) == 0) {            // 삭제됨(4)·상위 폴더(8) 제외
                val name = if (lfi == 0) "" else decode(data, p + 38 + liu, lfi)
                val abs = v.lba(u16(data, p + 28), u32(data, p + 24))
                if (abs >= 0 && name.isNotEmpty()) entry(src, v, abs, name, (chr and 2) != 0)?.let { out += it }
            }
            p += (38 + liu + lfi + 3) and 3.inv()
        }
        return out.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    /** UDF 가 아니면 null. UDF 지만 못 읽는 형식이면 root == null 인 IsoInfo */
    fun open(src: SectorSource, base: Long): IsoInfo? {
        val av = src.read(base + 256, 1) ?: return null
        if (u16(av, 0) != 2) return null
        val vdsLen = u32(av, 16)
        val vdsLoc = u32(av, 20)

        val parts = HashMap<Int, LongArray>()        // 파티션 번호 → [절대 시작, 길이]
        var lvd: ByteArray? = null
        var lvdSeq = -1L
        var pvdLabel = ""
        vds@ for (i in 0 until minOf((vdsLen + 2047) / 2048, 64L).toInt()) {
            val s = src.read(base + vdsLoc + i, 1) ?: break
            when (u16(s, 0)) {
                1 -> pvdLabel = dstrField(s, 24, 32)
                5 -> parts[u16(s, 22)] = longArrayOf(base + u32(s, 188), u32(s, 192))
                6 -> { val q = u32(s, 16); if (q >= lvdSeq) { lvd = s; lvdSeq = q } }
                8 -> break@vds
            }
        }
        val lv = lvd ?: return null
        fun bad(msg: String) = IsoInfo(msg, "", 0.0, null, IsoDirFs(Charsets.ISO_8859_1), emptyList())
        if (u32(lv, 212) != 2048L) return bad("UDF (블록 크기 ${u32(lv, 212)} 미지원)")

        val rev = u16(lv, 240)
        val fsName = "UDF ${rev shr 8}.${(rev and 255).toString(16).padStart(2, '0')}"
        val maps = ArrayList<UdfMap>()
        val metaSpec = ArrayList<LongArray>()        // [맵 인덱스, 하부 파티션 시작, 메타 파일 위치, 미러 위치]
        var p = 440
        for (i in 0 until u32(lv, 268).toInt()) {
            if (p + 6 > lv.size) break
            val t = u8(lv, p)
            val n = u8(lv, p + 1)
            if (n < 6) break
            if (t == 1) {
                val pt = parts[u16(lv, p + 4)] ?: return bad("$fsName (파티션 없음)")
                maps += UdfMap(true, pt[0], emptyList())
            } else if (t == 2) {
                val id = String(lv, p + 5, 23, Charsets.ISO_8859_1)
                val pt = parts[u16(lv, p + 38)] ?: return bad("$fsName (파티션 없음)")
                when {
                    id.startsWith("*UDF Metadata Partition") -> {
                        metaSpec += longArrayOf(maps.size.toLong(), pt[0], u32(lv, p + 40), u32(lv, p + 44))
                        maps += UdfMap(false, pt[0], emptyList())
                    }
                    id.startsWith("*UDF Sparable Partition") -> maps += UdfMap(true, pt[0], emptyList())   // 읽기 전용이라 결함 매핑은 무시
                    else -> return bad("$fsName (추가 기록형 VAT 디스크: 탐색 미지원, ISO 덤프는 가능)")
                }
            } else return bad("$fsName (알 수 없는 파티션 형식)")
            p += n
        }
        if (maps.isEmpty()) return bad("$fsName (파티션 없음)")
        val vol = UdfVol(maps)

        for (m in metaSpec) {       // 메타데이터 파티션: 메타 파일의 연속 영역들로 블록 번호를 환산
            val fe = readFe(src, vol, m[1] + m[2]) ?: readFe(src, vol, m[1] + m[3]) ?: return bad("$fsName (메타데이터 파일 읽기 실패)")
            val runs = ArrayList<LongArray>()
            var mb = 0L
            for (ad in fe.ads) {
                if (ad.type > 1) continue
                val a = vol.dataLba(ad, fe.ref)
                if (a < 0) break
                val secs = (ad.len + 2047) / 2048
                runs += longArrayOf(mb, a, secs)
                mb += secs
            }
            maps[m[0].toInt()] = UdfMap(false, m[1], runs)
        }

        val fsdAbs = vol.lba(u16(lv, 256), u32(lv, 252))
        val fsd = if (fsdAbs >= 0) src.read(fsdAbs, 1) else null
        if (fsd == null || u16(fsd, 0) != 256) return bad("$fsName (File Set 읽기 실패)")
        val rootAbs = vol.lba(u16(fsd, 408), u32(fsd, 404))
        if (rootAbs < 0) return bad("$fsName (루트 폴더 없음)")

        val label = dstrField(lv, 84, 128).ifBlank { pvdLabel }
        val sizeMb = Math.round(parts.values.maxOf { it[1] } * 2048 / 1e5) / 10.0
        val root = IsoEntry("", 0, true, rootAbs)
        val dfs = UdfFs(vol)
        val entries = try { dfs.list(src, rootAbs, 0) } catch (e: Exception) { emptyList() }
        return IsoInfo(fsName, label, sizeMb, root, dfs, entries)
    }
}
