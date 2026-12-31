package com.alayshoo.nuo.ui.longnotes

import com.alayshoo.nuo.server.LongNote
import com.alayshoo.nuo.server.MemoryLongNotesServer
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.sha256
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Made-up long notes, for the demo and for screenshots. */
object DemoLongNotes {
    fun server(now: LocalDateTime): MemoryLongNotesServer {
        val picture = hills()
        val hash = sha256(picture)
        return MemoryLongNotesServer(notes(now, hash)).apply { files[hash] = picture }
    }

    private fun notes(now: LocalDateTime, hills: String): List<LongNote> {
        fun at(hoursAgo: Long) = now.minusHours(hoursAgo).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun note(name: String, folder: String, hoursAgo: Long, body: String, files: List<NoteFile> = emptyList(), trashed: Boolean = false) =
            LongNote("demo-${name.lowercase().replace(' ', '-')}", name, folder, body.trimIndent(), files, trashed, at(hoursAgo))
        return listOf(
            note("Douro weekend", "Travel", 2, Douro, listOf(NoteFile("attachments/hills.png", hills))),
            note("Lisbon in spring", "Travel", 24 * 9, "Miradouros first, museums if it rains."),
            note("Press maintenance", "Work", 5, Press),
            note("Quotes for the new cutter", "Work/Suppliers", 27, "| Supplier | Price | Delivery |\n| --- | ---: | :---: |\n| Ferro & Filhos | 4 200 € | 3 weeks |\n| Norte Papel | 3 950 € | 6 weeks |\n\nAsk both about **training** and spare blades."),
            note("Paper stock", "Work/Suppliers", 24 * 4, "- 120 g matte: 14 reams\n- 300 g card: 3 reams, order more"),
            note("Reading list", "", 50, "- [x] The Book of Disquiet\n- [ ] Baltasar and Blimunda\n- [ ] The Maias"),
            note("Old packing list", "Travel", 24 * 20, "- passport\n- charger", trashed = true),
        )
    }

    private const val Douro = """
        Two nights near **Pinhão**, by train from São Bento. The line follows the river the *whole* way, so sit on the right.

        ![Terraces above Pinhão](attachments/hills.png)

        ## Before we go

        - [x] Book the train
        - [x] Room with a view of the river
        - [ ] Ask the quinta about lunch on Sunday
          - they answer faster by phone
        - [ ] Print the tickets

        ## Things to remember

        > Trains back on Sunday fill up by noon.

        1. Tasting at 11:00, about ==two hours==
        2. Boat to Tua, `12 €` each
        3. Dinner at the station

        More on the [railway's page](https://www.cp.pt).
        """

    private const val Press = """
        Every **Monday** before the first job.

        ## Weekly

        - [x] Clean the rollers
        - [ ] Check the ink levels
        - [ ] Oil the feeder

        ## If it jams

        1. Stop the press and lift the guard
        2. Pull the sheet *towards* you, never sideways
        3. Run it slowly for ten sheets

        ```
        speed: 40%
        pressure: 2.1 bar
        ```

        ---

        Last service: ~~March~~ September.
        """

    /** Hills over a river, as a PNG: something to show that's nobody's picture. */
    private fun hills(w: Int = 1200, h: Int = 640): ByteArray {
        val rows = ByteArray((w * 3 + 1) * h)
        fun wave(x: Double, a: Double, b: Double, c: Double) = Math.sin(x * a + c) * b + Math.sin(x * a * 2.3 + c * 2) * b / 3
        for (y in 0 until h) for (x in 0 until w) {
            val u = x.toDouble() / w
            val v = y.toDouble() / h
            val sun = Math.hypot((u - 0.72) * w / h, v - 0.24)
            var c = mix(0xF6D7A7, 0xF2A97E, v * 1.8)
            if (sun < 0.075) c = 0xFFF4D6 else if (sun < 0.2) c = mix(0xFBE3B5, c, (sun - 0.075) / 0.125)
            val far = 0.46 + wave(u, 5.0, 0.05, 0.6)
            val mid = 0.58 + wave(u, 4.0, 0.06, 2.2)
            val near = 0.74 + wave(u, 3.2, 0.07, 4.4)
            if (v > far) c = 0xB98A8E
            if (v > mid) c = if (((v - mid) * 34).toInt() % 2 == 0) 0x7F7F63 else 0x74755A
            if (v > near) c = if (((v - near) * 26).toInt() % 2 == 0) 0x4F6148 else 0x465740
            if (v > 0.9) c = mix(0x6C93A3, 0x4C7386, (v - 0.9) * 10)
            val i = y * (w * 3 + 1) + 1 + x * 3
            rows[i] = (c shr 16).toByte(); rows[i + 1] = (c shr 8).toByte(); rows[i + 2] = c.toByte()
        }
        val out = ByteArrayOutputStream()
        fun int(n: Int) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
        fun chunk(type: String, data: ByteArray) {
            val body = type.toByteArray() + data
            out.write(int(data.size)); out.write(body); out.write(int(CRC32().apply { update(body) }.value.toInt()))
        }
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        chunk("IHDR", int(w) + int(h) + byteArrayOf(8, 2, 0, 0, 0))
        val z = Deflater().apply { setInput(rows); finish() }
        val packed = ByteArrayOutputStream()
        val buf = ByteArray(65536)
        while (!z.finished()) packed.write(buf, 0, z.deflate(buf))
        z.end()
        chunk("IDAT", packed.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun mix(a: Int, b: Int, t: Double): Int {
        val k = t.coerceIn(0.0, 1.0)
        fun part(s: Int) = ((a shr s and 255) * (1 - k) + (b shr s and 255) * k).toInt() shl s
        return part(16) or part(8) or part(0)
    }
}
