package com.kinzw.tool

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun ByteArray.u32(o: Int) = ByteBuffer.wrap(this, o, 4).int
private fun ByteArray.u64(o: Int) = ByteBuffer.wrap(this, o, 8).long
private fun ByteArray.put(o: Int, v: Int) { ByteBuffer.wrap(this, o, 4).putInt(v) }
private fun be(vararg v: Int) = ByteBuffer.allocate(v.size * 4).apply { v.forEach { putInt(it) } }.array()
private fun be64(v: Long) = ByteBuffer.allocate(8).putLong(v).array()
private fun table(b: ByteArray, start: Int, width: Int) =
    List(b.u32(start - 4)) { i -> IntArray(width) { b.u32(start + 4 * (width * i + it)) } }
private fun pack(head: ByteArray, rows: List<IntArray>) =
    head + be(rows.size) + be(*rows.flatMap { it.toList() }.toIntArray())

private class Box(val kind: String) {
    var body = ByteArray(0)
    var kids = mutableListOf<Box>()
    var pos = 0
    var size = 0
    fun build(): ByteArray {
        val b = if (kind in containers) ByteArrayOutputStream().also { o -> kids.forEach { o.write(it.build()) } }.toByteArray() else body
        return be(b.size + 8) + kind.toByteArray(Charsets.ISO_8859_1) + b
    }
    fun find(vararg path: String): Box? {
        var box: Box? = this
        for (name in path) box = box?.kids?.firstOrNull { it.kind == name }
        return box
    }
    fun need(vararg path: String) = find(*path) ?: error("ناقص: ${path.last()}")
    companion object {
        val containers = setOf("moov", "trak", "mdia", "minf", "stbl", "edts")
        fun parse(d: ByteArray): MutableList<Box> {
            var pos = 0
            val out = mutableListOf<Box>()
            while (pos + 8 <= d.size) {
                var size = d.u32(pos).toLong() and 0xFFFFFFFFL
                var head = 8
                val box = Box(String(d, pos + 4, 4, Charsets.ISO_8859_1))
                if (size == 1L) { size = d.u64(pos + 8); head = 16 } else if (size == 0L) size = (d.size - pos).toLong()
                require(size >= head && pos + size <= d.size) { "Damaged file" }
                val body = d.copyOfRange(pos + head, (pos + size).toInt())
                if (box.kind in containers) box.kids = parse(body) else box.body = body
                box.pos = pos; box.size = size.toInt()
                out += box
                pos += size.toInt()
            }
            return out
        }
    }
}

object Patcher {
    private val altEntry = hex("000000716d703461000000000000000100000000000000000002001000000000bb8000000000003965736473000000000380808028000200048080801a401500000000029374000293740580808008118004c0400020000680808001020000001462747274000000000002937400029374")
    private val silence = hex("211004608c1c")
    private const val EXTRA = 17
    private const val LAST = 992

    fun patch(src: File, dst: File) {
        val data = src.readBytes()
        val top = Box.parse(data)
        val moov = top.firstOrNull { it.kind == "moov" } ?: error("No moov")
        require(top.none { it.kind == "moof" }) { "Need a normal (not fragmented) MP4" }
        val traks = moov.kids.filter { it.kind == "trak" }
        fun type(t: Box) = String(t.need("mdia", "hdlr").body, 8, 4)
        require(traks.map { type(it) }.sorted() == listOf("soun", "vide")) { "Need exactly one video and one audio track" }
        val audio = traks.first { type(it) == "soun" }
        val video = traks.first { type(it) == "vide" }
        val stbl = audio.need("mdia", "minf", "stbl")
        val mvhd = moov.need("mvhd")
        val tkhd = audio.need("tkhd")
        val mdhd = audio.need("mdia", "mdhd")
        val stsd = stbl.need("stsd")
        require(mvhd.body[0].toInt() == 0 && tkhd.body[0].toInt() == 0 && mdhd.body[0].toInt() == 0 &&
            mdhd.body.u32(12) == 48000 && String(stsd.body, 12, 4) == "mp4a" &&
            (0 until stsd.body.size - 1).any { stsd.body[it] == 0x11.toByte() && stsd.body[it + 1] == 0x90.toByte() }
        ) { "Audio must be AAC 48kHz stereo" }

        var mediaTime = 2048
        audio.find("edts", "elst")?.takeIf { it.body[0].toInt() == 0 }?.let { e ->
            table(e.body, 8, 3).firstOrNull { it[1] != -1 }?.let { mediaTime = it[1] }
        }
        val elst = Box("elst").apply { body = be(0, 1, 0, mediaTime, 0x10000) }
        audio.kids.removeAll { it.kind == "edts" }
        audio.kids.add(1, Box("edts").apply { kids = mutableListOf(elst) })

        val head = ByteArrayOutputStream()
        val moved = mutableListOf<Triple<Int, Int, Int>>()
        for (b in top) if (b.kind != "moov") {
            moved += Triple(b.pos, b.pos + b.size, head.size() - b.pos)
            head.write(data, b.pos, b.size)
        }
        val firstNew = head.size() + 8
        head.write(be(8 + EXTRA * silence.size)); head.write("mdat".toByteArray())
        repeat(EXTRA) { head.write(silence) }

        for (t in traks) for (box in t.need("mdia", "minf", "stbl").kids) {
            if (box.kind != "stco" && box.kind != "co64") continue
            val step = if (box.kind == "stco") 4 else 8
            for (i in 0 until box.body.u32(4)) {
                val o = 8 + i * step
                val old = if (step == 4) box.body.u32(o).toLong() and 0xFFFFFFFFL else box.body.u64(o)
                val m = moved.firstOrNull { old >= it.first && old < it.second } ?: error("Bad offset")
                if (step == 4) box.body.put(o, (old + m.third).toInt()) else be64(old + m.third).copyInto(box.body, o)
            }
        }

        val stsz = stbl.need("stsz")
        val count = stsz.body.u32(8)
        val fixed = stsz.body.u32(4)
        val sizes = IntArray(count + EXTRA) { if (it >= count) silence.size else if (fixed != 0) fixed else stsz.body.u32(12 + 4 * it) }
        stsz.body = be(0, 0, sizes.size) + be(*sizes)

        val sttsBox = stbl.need("stts")
        val stts = table(sttsBox.body, 8, 2).toMutableList()
        val oldLast = stts.last()[1]
        stts.last()[0] -= 1
        sttsBox.body = pack(be(0), stts.filter { it[0] != 0 } + listOf(intArrayOf(1, LAST), intArrayOf(EXTRA, 1024)))
        val duration = mdhd.body.u32(16) - oldLast + LAST + EXTRA * 1024
        mdhd.body.put(16, duration)

        val chunks = stbl.find("stco") ?: stbl.need("co64")
        val n = chunks.body.u32(4)
        val second = firstNew + 9 * silence.size
        chunks.body += if (chunks.kind == "stco") be(firstNew, second) else be64(firstNew.toLong()) + be64(second.toLong())
        chunks.body.put(4, n + 2)
        val stscBox = stbl.need("stsc")
        val stsc = table(stscBox.body, 8, 3)
        stbl.find("sbgp")?.takeIf { it.body[0].toInt() == 0 }?.let {
            it.body = pack(it.body.copyOfRange(0, 8), table(it.body, 12, 2) + listOf(intArrayOf(EXTRA, 0)))
        }

        val movie = ((duration - mediaTime).toDouble() * mvhd.body.u32(12) / 48000).roundToInt()
        mvhd.body.put(16, maxOf(movie, mvhd.body.u32(16)))
        tkhd.body.put(20, movie)
        elst.body.put(8, movie)

        val clone = Box.parse(audio.build())[0]
        clone.need("tkhd").body.put(12, 3)
        clone.need("mdia", "minf", "stbl", "stsc").body =
            pack(be(0), stsc + listOf(intArrayOf(n + 1, 9, 1), intArrayOf(n + 2, 8, 1)))
        tkhd.body.put(12, 2)
        video.need("tkhd").body.put(12, 1)
        stscBox.body = pack(be(0), stsc + listOf(intArrayOf(n + 1, 9, 1), intArrayOf(n + 2, 8, 2)))
        stsd.body = be(0, 2) + stsd.body.copyOfRange(8, stsd.body.size) + altEntry
        mvhd.body.put(mvhd.body.size - 4, 4)

        val others = moov.kids.filter { it.kind != "trak" }.toMutableList()
        others.addAll(minOf(1, others.size), listOf(video, audio, clone))
        moov.kids = others
        dst.outputStream().use { it.write(head.toByteArray()); it.write(moov.build()) }
    }
}
