package com.drishti.lite.core.rid

/**
 * Which aircraft have been here, and how often.
 *
 * A single sighting answers "is something up now". This answers the question
 * that matters more on a second visit: "has this one been here before, and how
 * many times". An aircraft that passes the same place every day is a different
 * problem from one seen once.
 *
 * Identity is the UAS ID, so an aircraft heard on Bluetooth one day and Wi-Fi
 * the next is one record. A *pass* is one visit: it ends after [quietMs] of
 * silence, so an aircraft circling for twenty minutes is one pass, not four
 * hundred sightings.
 *
 * Pure Kotlin, no Android types, so the whole thing is testable without a radio.
 */
class RidHistory(
    /** Silence after which the next sighting starts a new pass. */
    private val quietMs: Long = 120_000,
    /** How long a record is kept. */
    private val retainMs: Long = 14L * 24 * 3600 * 1000,
    /** Most aircraft remembered. Oldest last-seen is dropped first. */
    private val maxRecords: Int = 200,
) {
    /** One visit by one aircraft. */
    data class Pass(
        val startMs: Long,
        var endMs: Long,
        /** Closest it came during this pass, when a range was ever known. */
        var closestM: Double?,
        var sightings: Int,
    ) {
        val durationMs: Long get() = endMs - startMs
    }

    /** Everything remembered about one aircraft. */
    data class Record(
        val uasId: String,
        var model: String?,
        var maker: String?,
        var operatorRegistration: String?,
        val passes: MutableList<Pass>,
        var firstMs: Long,
        var lastMs: Long,
    ) {
        val passCount: Int get() = passes.size

        /** Closest approach across every pass. */
        fun closestEverM(): Double? = passes.mapNotNull { it.closestM }.minOrNull()
    }

    private val records = LinkedHashMap<String, Record>()

    /** Folds one current contact into the history. */
    fun observe(contact: RidContact, nowMs: Long) {
        val id = contact.uasId?.takeIf { it.isNotEmpty() } ?: return
        val rec = records.getOrPut(id) {
            Record(id, contact.model, contact.maker, contact.operatorRegistration,
                   ArrayList(2), nowMs, nowMs)
        }
        contact.model?.let { rec.model = it }
        contact.maker?.let { rec.maker = it }
        contact.operatorRegistration?.let { rec.operatorRegistration = it }

        val open = rec.passes.lastOrNull()
        if (open == null || nowMs - open.endMs > quietMs) {
            rec.passes += Pass(nowMs, nowMs, contact.distanceM, 1)
        } else {
            open.endMs = nowMs
            open.sightings++
            val d = contact.distanceM
            if (d != null && (open.closestM == null || d < open.closestM!!)) open.closestM = d
        }
        rec.lastMs = nowMs
        prune(nowMs)
    }

    /** Records still retained, most recently heard first. */
    fun records(nowMs: Long = Long.MAX_VALUE): List<Record> =
        records.values.filter { nowMs == Long.MAX_VALUE || nowMs - it.lastMs <= retainMs }
            .sortedByDescending { it.lastMs }

    /** How many separate visits this aircraft has made. */
    fun passCount(uasId: String): Int = records[uasId]?.passCount ?: 0

    /** True when this aircraft has been here on an earlier, separate visit. */
    fun isReturning(uasId: String): Boolean = passCount(uasId) > 1

    private fun prune(nowMs: Long) {
        records.entries.removeAll { nowMs - it.value.lastMs > retainMs }
        while (records.size > maxRecords) {
            val oldest = records.values.minByOrNull { it.lastMs } ?: break
            records.remove(oldest.uasId)
        }
    }

    val size: Int get() = records.size
}
