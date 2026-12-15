package com.roanyromano.rifflab.core

import kotlin.math.abs
import kotlin.math.roundToInt

/** Nota trascritta (pitch MIDI, inizio/fine in secondi). */
data class Note(val pitch: Int, val start: Double, val end: Double, val velocity: Double = 0.8)

/**
 * Da note MIDI a tablatura (porting di backend/app/tab.py): quantizzazione sulla griglia dei beat,
 * diteggiatura con Viterbi, esportazione alphaTex (spartito + TAB) e TAB ASCII.
 */
object Tab {
    val TUNINGS = mapOf(
        "guitar" to intArrayOf(64, 59, 55, 50, 45, 40),
        "guitar_drop_d" to intArrayOf(64, 59, 55, 50, 45, 38),
        "guitar_7" to intArrayOf(64, 59, 55, 50, 45, 40, 35),
        "bass" to intArrayOf(43, 38, 33, 28),
    )
    private val NAMES = Dsp.NOTE_NAMES
    private const val MAX_FRET = 22
    private const val MAX_SPAN = 4

    class Event(val slot: Int, var pitches: MutableList<Int>, val length: Int, var frets: List<Pair<Int, Int>> = emptyList())

    fun midiName(p: Int) = "${NAMES[p % 12]}${p / 12 - 1}"

    // ---------------------------------------------------------------- quantizzazione
    fun quantize(notes: List<Note>, beatTimes: DoubleArray, tempo: Double, subdiv: Int = 4, maxPoly: Int = 6): List<Event> {
        if (notes.isEmpty()) return emptyList()
        val beat = 60.0 / maxOf(tempo, 1e-3)
        val endT = notes.maxOf { it.end }
        val bt = ArrayList<Double>()
        if (beatTimes.size >= 2) {
            var t = beatTimes[0] - beat
            val pre = ArrayList<Double>()
            while (t > -beat) { pre.add(t); t -= beat }
            bt.addAll(pre.reversed()); bt.addAll(beatTimes.toList())
            t = beatTimes.last() + beat
            while (t < endT + 2 * beat) { bt.add(t); t += beat }
        } else {
            var t = 0.0
            while (t < endT + 2 * beat) { bt.add(t); t += beat }
        }
        val grid = ArrayList<Double>()
        for (k in 0 until bt.size - 1) for (s in 0 until subdiv) grid.add(bt[k] + (bt[k + 1] - bt[k]) * s / subdiv)
        var first = grid.indexOfFirst { it >= 0.0 }.coerceAtLeast(0)
        first -= first % (subdiv * 4)
        fun slot(t: Double): Int {
            var lo = 0; var hi = grid.size - 1
            while (hi - lo > 1) { val m = (lo + hi) / 2; if (grid[m] < t) lo = m else hi = m }
            val i = if (abs(grid[lo] - t) <= abs(grid[hi] - t)) lo else hi
            return maxOf(i - first, 0)
        }
        val bySlot = sortedMapOf<Int, MutableMap<Int, Int>>()
        for (n in notes) {
            val s = slot(n.start); val e = maxOf(slot(n.end), s + 1)
            val m = bySlot.getOrPut(s) { HashMap() }
            m[n.pitch] = maxOf(m[n.pitch] ?: 0, e - s)
        }
        val slots = bySlot.keys.toList()
        return slots.mapIndexed { i, s ->
            val m = bySlot.getValue(s)
            val pitches = m.keys.sortedDescending().take(maxPoly).sorted().toMutableList()
            val maxLen = m.values.max()
            val nxt = if (i + 1 < slots.size) slots[i + 1] else s + maxLen
            Event(s, pitches, maxOf(1, minOf(nxt - s, maxLen)))
        }
    }

    // ---------------------------------------------------------------- diteggiatura
    private fun position(c: List<Pair<Int, Int>>): Double {
        val fr = c.map { it.second }.filter { it > 0 }
        return if (fr.isEmpty()) 0.0 else fr.average()
    }

    private fun staticCost(c: List<Pair<Int, Int>>): Double {
        val fr = c.map { it.second }.filter { it > 0 }
        val span = if (fr.isEmpty()) 0 else fr.max() - fr.min()
        val high = fr.sumOf { maxOf(it - 12, 0) } * 0.15
        return span * 0.5 + high + 0.05 * position(c)
    }

    private fun candidates(pitches: List<Int>, tuning: IntArray, limit: Int = 40): List<List<Pair<Int, Int>>> {
        val options = pitches.map { p -> tuning.indices.mapNotNull { s -> val f = p - tuning[s]; if (f in 0..MAX_FRET) (s + 1) to f else null } }
        if (options.any { it.isEmpty() }) return emptyList()
        val res = ArrayList<List<Pair<Int, Int>>>()
        fun rec(i: Int, cur: MutableList<Pair<Int, Int>>) {
            if (i == options.size) {
                val fr = cur.map { it.second }.filter { it > 0 }
                if (fr.isEmpty() || fr.max() - fr.min() <= MAX_SPAN - 1) res.add(cur.toList())
                return
            }
            for (o in options[i]) if (cur.none { it.first == o.first }) { cur.add(o); rec(i + 1, cur); cur.removeAt(cur.size - 1) }
        }
        rec(0, ArrayList())
        return res.sortedBy { staticCost(it) }.take(limit)
    }

    fun assignFrets(events: List<Event>, tuning: IntArray): List<Event> {
        val lo = tuning.min(); val hi = tuning.max() + MAX_FRET
        val playable = ArrayList<Event>(); val cands = ArrayList<List<List<Pair<Int, Int>>>>()
        for (ev in events) {
            ev.pitches = ev.pitches.map { p ->
                when { p < lo -> p + 12 * ((lo - p + 11) / 12); p > hi -> p - 12 * ((p - hi + 11) / 12); else -> p }
            }.distinct().sorted().toMutableList()
            var c = candidates(ev.pitches, tuning)
            while (c.isEmpty() && ev.pitches.size > 1) { ev.pitches.removeAt(ev.pitches.size / 2); c = candidates(ev.pitches, tuning) }
            if (c.isNotEmpty()) { playable.add(ev); cands.add(c) }
        }
        if (playable.isEmpty()) return emptyList()
        val cost = ArrayList<DoubleArray>(); val back = ArrayList<IntArray>()
        cost.add(DoubleArray(cands[0].size) { staticCost(cands[0][it]) }); back.add(IntArray(cands[0].size) { -1 })
        for (i in 1 until playable.size) {
            val row = DoubleArray(cands[i].size); val brow = IntArray(cands[i].size)
            for ((ci, c) in cands[i].withIndex()) {
                val pos = position(c)
                var best = Double.MAX_VALUE; var arg = 0
                for ((j, pc) in cands[i - 1].withIndex()) {
                    val ppos = position(pc)
                    val move = if (pos != 0.0 && ppos != 0.0) abs(pos - ppos) else 0.0
                    val t = cost[i - 1][j] + move
                    if (t < best) { best = t; arg = j }
                }
                row[ci] = best + staticCost(c); brow[ci] = arg
            }
            cost.add(row); back.add(brow)
        }
        var k = cost.last().indices.minByOrNull { cost.last()[it] }!!
        for (i in playable.indices.reversed()) { playable[i].frets = cands[i][k].sortedBy { it.first }; k = back[i][k] }
        return playable
    }

    // ---------------------------------------------------------------- esportazione
    private val DUR = listOf(Triple(16, "1", false), Triple(12, "2", true), Triple(8, "2", false), Triple(6, "4", true),
        Triple(4, "4", false), Triple(3, "8", true), Triple(2, "8", false), Triple(1, "16", false))

    private fun splitLen(n0: Int): List<Triple<Int, String, Boolean>> {
        var n = n0; val out = ArrayList<Triple<Int, String, Boolean>>()
        while (n > 0) { val d = DUR.first { it.first <= n }; out.add(d); n -= d.first }
        return out
    }

    class BarItem(val note: Event?, val slots: Int, val dur: String, val dotted: Boolean)

    fun bars(events: List<Event>, barLen: Int = 16): List<List<BarItem>> {
        val timeline = ArrayList<Pair<Event?, Int>>()
        var cursor = 0
        for (ev in events) {
            if (ev.slot > cursor) timeline.add(null to ev.slot - cursor)
            timeline.add(ev to ev.length); cursor = ev.slot + ev.length
        }
        val bars = ArrayList<List<BarItem>>(); var cur = ArrayList<BarItem>(); var pos = 0
        for ((ev, len0) in timeline) {
            var len = len0; var first = true
            while (len > 0) {
                val take = minOf(len, barLen - pos)
                splitLen(take).forEachIndexed { i, (s, d, dot) ->
                    cur.add(BarItem(if (ev != null && first && i == 0) ev else null, s, d, dot))
                }
                first = false; len -= take; pos += take
                if (pos == barLen) { bars.add(cur); cur = ArrayList(); pos = 0 }
            }
        }
        if (cur.isNotEmpty()) { splitLen(barLen - pos).forEach { (s, d, dot) -> cur.add(BarItem(null, s, d, dot)) }; bars.add(cur) }
        return bars
    }

    fun toAlphaTex(events: List<Event>, tuning: IntArray, tempo: Double, title: String, track: String, tabs: Boolean): String {
        val esc = { s: String -> s.replace("\"", "'") }
        val lines = arrayListOf("\\title \"${esc(title)}\"", "\\tempo ${tempo.roundToInt()}", ".",
            "\\track \"${esc(track)}\"", "\\staff " + if (tabs) "{score tabs}" else "{score}")
        if (tabs) lines.add("\\tuning " + tuning.joinToString(" ") { midiName(it) })
        val body = bars(events).map { bar ->
            bar.joinToString(" ") { b ->
                val eff = if (b.dotted) "{d}" else ""
                val ev = b.note
                if (ev == null) "r.${b.dur}$eff" else {
                    val notes = if (tabs) ev.frets.map { (s, f) -> "$f.$s" } else ev.pitches.map { midiName(it) }
                    if (notes.size == 1) "${notes[0]}.${b.dur}$eff" else "(${notes.joinToString(" ")}).${b.dur}$eff"
                }
            }
        }
        // ":4" esplicito: un accordo in apertura verrebbe letto come continuazione di \tuning (alphaTab 1.9)
        lines.add(":4 " + body.joinToString(" |\n") + " |")
        return lines.joinToString("\n")
    }

    fun toAscii(events: List<Event>, tuning: IntArray, barsPerLine: Int = 4, cell: Int = 3): String {
        if (events.isEmpty()) return ""
        val names = tuning.mapIndexed { i, p -> if (i == 0) NAMES[p % 12].lowercase() else NAMES[p % 12] }
        var total = events.maxOf { it.slot + it.length }
        total += (16 - total % 16) % 16
        val cols = Array(total) { Array(tuning.size) { "-".repeat(cell) } }
        for (ev in events) for ((s, f) in ev.frets) cols[ev.slot][s - 1] = f.toString().padEnd(cell, '-')
        val step = 16 * barsPerLine
        val blocks = ArrayList<String>()
        var start = 0
        while (start < total) {
            val rows = tuning.indices.map { s ->
                val sb = StringBuilder(names[s].padEnd(2) + "|")
                var b = start
                while (b < minOf(start + step, total)) { for (c in b until b + 16) sb.append(cols[c][s]); sb.append("|"); b += 16 }
                sb.toString()
            }
            blocks.add(rows.joinToString("\n")); start += step
        }
        return blocks.joinToString("\n\n")
    }

    /** Accordatura dalla nota più grave suonata con regolarità (come _auto_tuning del server). */
    fun autoTuning(notes: List<Note>): String {
        if (notes.isEmpty()) return "guitar"
        val low = Dsp.percentile(DoubleArray(notes.size) { notes[it].pitch.toDouble() }, 2.0)
        return when { low >= 40 -> "guitar"; low >= 38 -> "guitar_drop_d"; else -> "guitar_7" }
    }
}

/** File MIDI standard (formato 0) con una traccia. */
object Midi {
    fun write(notes: List<Note>, tempo: Double, program: Int): ByteArray {
        val tpq = 480
        val sec2tick = { s: Double -> (s * tempo / 60.0 * tpq).roundToInt().coerceAtLeast(0) }
        data class Ev(val tick: Int, val order: Int, val bytes: ByteArray)
        val evs = ArrayList<Ev>()
        val us = (60_000_000 / tempo).roundToInt()
        evs.add(Ev(0, 0, byteArrayOf(0xFF.toByte(), 0x51, 3, (us shr 16).toByte(), (us shr 8).toByte(), us.toByte())))
        evs.add(Ev(0, 1, byteArrayOf(0xC0.toByte(), program.toByte())))
        for (n in notes) {
            val vel = (n.velocity * 127).roundToInt().coerceIn(20, 127)
            evs.add(Ev(sec2tick(n.start), 3, byteArrayOf(0x90.toByte(), n.pitch.toByte(), vel.toByte())))
            evs.add(Ev(maxOf(sec2tick(n.end), sec2tick(n.start) + 1), 2, byteArrayOf(0x80.toByte(), n.pitch.toByte(), 0)))
        }
        evs.sortWith(compareBy({ it.tick }, { it.order }))
        val track = java.io.ByteArrayOutputStream()
        var last = 0
        for (e in evs) { writeVar(track, e.tick - last); track.write(e.bytes); last = e.tick }
        writeVar(track, 0); track.write(byteArrayOf(0xFF.toByte(), 0x2F, 0))
        val t = track.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        out.write("MThd".toByteArray()); out.write(int32(6)); out.write(byteArrayOf(0, 0, 0, 1, (tpq shr 8).toByte(), tpq.toByte()))
        out.write("MTrk".toByteArray()); out.write(int32(t.size)); out.write(t)
        return out.toByteArray()
    }

    private fun int32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun writeVar(o: java.io.ByteArrayOutputStream, v0: Int) {
        var v = v0; var buf = v and 0x7F
        while (v shr 7 > 0) { v = v shr 7; buf = (buf shl 8) or ((v and 0x7F) or 0x80) }
        while (true) { o.write(buf and 0xFF); if (buf and 0x80 != 0) buf = buf shr 8 else break }
    }
}
