package com.thecfg.odd

import java.io.ByteArrayOutputStream

/**
 * CD-TEXT (디스크 리드인에 기록된 앨범·아티스트·곡명) 해석.
 * READ TOC/PMA/ATIP 의 format 5 응답: 4바이트 헤더 + 18바이트 팩(타입, 트랙, 순번, 블록/위치, 텍스트 12바이트, CRC 2바이트).
 * 첫 번째 언어 블록의 제목(0x80)·아티스트(0x81)만 읽는다.
 */
object CdText {
    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 255

    private fun split(b: ByteArray, dbl: Boolean): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val cur = ByteArrayOutputStream()
        var i = 0
        if (dbl) {
            while (i + 1 < b.size) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0) { out += cur.toByteArray(); cur.reset() }
                else { cur.write(b[i].toInt()); cur.write(b[i + 1].toInt()) }
                i += 2
            }
        } else {
            while (i < b.size) {
                if (b[i].toInt() == 0) { out += cur.toByteArray(); cur.reset() } else cur.write(b[i].toInt())
                i++
            }
        }
        return out
    }

    /** 문자열 목록: 0번 = 앨범, 1번~ = 트랙. 탭 하나만 있는 항목은 '앞 항목과 같음' */
    private fun strings(b: ByteArray?, dbl: Boolean, cs: java.nio.charset.Charset): List<String> {
        if (b == null) return emptyList()
        val res = ArrayList<String>()
        for (raw in split(b, dbl)) {
            val s = String(raw, cs)
            res += if (s == "\t") res.lastOrNull() ?: "" else s.trim()
        }
        return res
    }

    fun parse(d: ByteArray, n: Int): CdInfo? {
        if (d.size < 4) return null
        val end = minOf(((u8(d, 0) shl 8) or u8(d, 1)) + 2, d.size)
        val streams = HashMap<Int, ByteArrayOutputStream>()
        var dbl = false
        var charCode = 0
        var p = 4
        while (p + 18 <= end) {
            val type = u8(d, p)
            val blk = (u8(d, p + 3) shr 4) and 7
            if (blk == 0) {
                if (type == 0x80 || type == 0x81) {
                    streams.getOrPut(type) { ByteArrayOutputStream() }.write(d, p + 4, 12)
                    if ((u8(d, p + 3) and 0x80) != 0) dbl = true
                } else if (type == 0x8F && u8(d, p + 1) == 0) {
                    charCode = u8(d, p + 4)
                }
            }
            p += 18
        }
        val cs = if (charCode == 0x80) charset("Shift_JIS") else Charsets.ISO_8859_1   // 0x80 = MS-JIS, 그 외 ISO 8859-1/ASCII
        val titles = strings(streams[0x80]?.toByteArray(), dbl, cs)
        val artists = strings(streams[0x81]?.toByteArray(), dbl, cs)
        if (titles.all { it.isBlank() }) return null
        val album = titles.getOrNull(0) ?: ""
        val artist = artists.getOrNull(0)?.takeIf { it.isNotBlank() }
            ?: artists.drop(1).firstOrNull { it.isNotBlank() } ?: ""
        val tracks = (1..n).map { titles.getOrNull(it) ?: "" }
        return CdInfo(album, artist, tracks)
    }
}
