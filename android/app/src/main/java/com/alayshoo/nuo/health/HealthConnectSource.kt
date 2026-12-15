package com.alayshoo.nuo.health

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalBodyTemperatureRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.IntermenstrualBleedingRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.MenstruationFlowRecord
import androidx.health.connect.client.records.MenstruationPeriodRecord
import androidx.health.connect.client.records.MindfulnessSessionRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.OvulationTestRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SexualActivityRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.request.ChangesTokenRequest
import java.time.Duration
import kotlin.reflect.KClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One call that takes longer than this is given up on, and the read waits before the next. */
private const val CallTimeoutMs = 60_000L

/** A guard against a page token that never ends: a month of one kind is never this many pages. */
private const val MaxPages = 200

private const val Tag = "NuoHealth"

/**
 * Reads Health Connect, one call at a time, for the engine that decides what to read. Cumulative
 * types (steps, energy, water) go through Health Connect's own daily aggregation, which removes the
 * overlap when two apps record the same walk; measured types are read as records, newest first, and
 * folded into days here. Every call hands over what it brought before the next is made.
 */
@OptIn(androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi::class)
class HealthConnectSource(private val context: Context) : HealthSource {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val client by lazy { HealthConnectClient.getOrCreate(context) }
    /** The permissions as last asked, so a kind made of several types reads only those it may. */
    @Volatile private var granted: Set<String> = emptySet()

    override suspend fun availability(): HealthAvailability = if (android.os.Build.VERSION.SDK_INT < 28) HealthAvailability.Unsupported else when (HealthConnectClient.getSdkStatus(context)) {
        HealthConnectClient.SDK_AVAILABLE -> HealthAvailability.Available
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthAvailability.UpdateNeeded
        else -> HealthAvailability.Missing
    }

    override suspend fun granted(): Set<String> = call("permissions") { client.permissionController.getGrantedPermissions() }.also { granted = it }

    override suspend fun wanted(): Set<String> {
        fun available(feature: Int) = runCatching {
            client.features.getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        }.getOrDefault(false)
        val types = BaseTypes.toMutableList()
        if (available(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE)) types += SkinTemperatureRecord::class
        if (available(HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION)) types += MindfulnessSessionRecord::class
        val history = if (available(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)) setOf(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY) else emptySet()
        return types.map { HealthPermission.getReadPermission(it) }.toSet() + history
    }

    private fun can(type: KClass<out Record>) = HealthPermission.getReadPermission(type) in granted

    /** Health Connect lives in another process and a call to it can't be called back: one that doesn't answer is given up on, and said so. */
    private suspend fun <T : Any> call(what: String, block: suspend () -> T): T {
        val t0 = System.nanoTime()
        val result = withTimeoutOrNull(CallTimeoutMs) { block() }
            ?: throw HealthTimeout("Health Connect didn't answer ($what) within ${CallTimeoutMs / 1000} s")
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (ms > 5_000) Log.w(Tag, "$what took $ms ms")
        return result
    }

    override suspend fun read(source: Source, from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) = withContext(Dispatchers.Default) {
        Log.i(Tag, "${source.id}: reading $from to $to")
        try {
            Sums.firstOrNull { it.id == source.id }?.let { return@withContext sum(it, from, to, page) }
            Measures.firstOrNull { it.id == source.id }?.let { return@withContext measure(it, from, to, page) }
            when (source.id) {
                HealthMetric.HeartRate.key -> heart(from, to, page)
                HealthBackup.Nights -> nights(from, to, page)
                HealthBackup.Workouts -> workouts(from, to, page)
                HealthMetric.Mindfulness.key -> mindfulness(from, to, page)
                HealthBackup.Cycle -> cycle(from, to, page)
                else -> page(Page(emptyList(), from))
            }
        } catch (e: Exception) {
            Log.w(Tag, "${source.id}: $from to $to: $e")
            throw e
        }
    }

    override suspend fun changesToken(sources: List<Source>): String {
        val types = sources.flatMap { typesOf(it.id) }.filter(::can).toSet()
        return call("changes token") { client.getChangesToken(ChangesTokenRequest(types)) }
    }

    override suspend fun changes(token: String, sources: List<Source>): Changes {
        val r = call("changes") { client.getChanges(token) }
        if (r.changesTokenExpired) return Changes(emptyList(), deletions = false, next = token, more = false, expired = true)
        val ids = sources.map { it.id }.toSet()
        val dirty = r.changes.filterIsInstance<UpsertionChange>().mapNotNull { c ->
            val id = sourceOf(c.record::class)?.takeIf { it in ids } ?: return@mapNotNull null
            val (start, end) = span(c.record) ?: return@mapNotNull null
            Dirty(id, date(start), maxOf(date(start), date(end)))
        }
        Log.i(Tag, "changes: ${r.changes.size}, ${dirty.size} to read again, more: ${r.hasMore}")
        return Changes(dirty, r.changes.any { it is DeletionChange }, r.nextChangesToken, r.hasMore)
    }

    /** Every record of [type] between the two days, newest first, a page at a time. */
    private suspend fun <T : Record> records(type: KClass<T>, from: LocalDate, to: LocalDate, pageSize: Int, onPage: suspend (List<T>, Boolean) -> Unit) {
        val filter = TimeRangeFilter.between(from.atStartOfDay(zone).toInstant(), to.plusDays(1).atStartOfDay(zone).toInstant())
        var token: String? = null
        var pages = 0
        do {
            val asked = token
            val response = call("${type.simpleName}") { client.readRecords(ReadRecordsRequest(type, filter, ascendingOrder = false, pageSize = pageSize, pageToken = asked)) }
            // The last page can come with an empty token rather than none.
            token = response.pageToken?.takeIf { it.isNotEmpty() }
            // Never taken as the whole stretch when it isn't: what's missing would be taken as deleted.
            if (token != null && token == asked) throw IllegalStateException("${type.simpleName}: the same page again")
            if (token != null && ++pages >= MaxPages) throw IllegalStateException("${type.simpleName}: over $MaxPages pages in one read")
            onPage(response.records, token != null)
        } while (token != null)
    }

    internal fun date(at: Instant): LocalDate = at.atZone(zone).toLocalDate()

    /**
     * [days] before [from], for records that start before the day they count for; without the history
     * permission, not past the last 30 days, which Health Connect turns down (the engine doesn't take
     * the days that cuts short as whole).
     */
    private fun back(from: LocalDate, days: Long): LocalDate {
        val wanted = from.minusDays(days)
        if (HealthSource.HistoryPermission in granted) return wanted
        return maxOf(wanted, minOf(from, LocalDate.now(zone).minusDays(29)))
    }

    private suspend fun sum(s: Sum, from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        val groups = daily(s.metrics.map { it.second }.toSet(), from, to)
        val rows = groups.flatMap { (d, r) ->
            s.metrics.mapNotNull { (metric, aggregate, convert) -> r[aggregate]?.let { convert(it) }?.takeIf { it > 0 }?.let { HealthBackup.row(metric, DayValue(d, it)) } }
        }
        page(Page(rows, from))
    }

    private suspend fun heart(from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        val groups = daily(setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX), from, to)
        val rows = groups.mapNotNull { (d, r) ->
            r[HeartRateRecord.BPM_AVG]?.let { HealthBackup.row(HealthMetric.HeartRate, DayValue(d, it.toDouble(), r[HeartRateRecord.BPM_MIN]?.toDouble(), r[HeartRateRecord.BPM_MAX]?.toDouble())) }
        }
        page(Page(rows, from))
    }

    /** One aggregation result per day, from [start] to [end], both whole days in local time. */
    private suspend fun daily(metrics: Set<AggregateMetric<*>>, start: LocalDate, end: LocalDate): List<Pair<LocalDate, AggregationResult>> =
        call("aggregate") {
            client.aggregateGroupByPeriod(
                AggregateGroupByPeriodRequest(metrics, TimeRangeFilter.between(start.atStartOfDay(), end.plusDays(1).atStartOfDay()), java.time.Period.ofDays(1)),
            )
        }.map { it.startTime.toLocalDate() to it.result }.filter { (d, _) -> !d.isBefore(start) && !d.isAfter(end) }

    /**
     * Readings folded into a value a day, a page at a time: records come newest first, so every
     * day after the oldest one a page reached is whole, and goes to the store; that oldest day
     * waits for the next page. A type read by when it ends ([Measure.byEnd]) waits for the last page.
     */
    private suspend fun measure(m: Measure, from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        val readings = sortedMapOf<LocalDate, MutableList<Reading>>()
        // A type dated by when it ends: one that began the day before is read too.
        records(m.type, if (m.byEnd) back(from, 1) else from, to, pageSize = 1000) { recs, more ->
            recs.forEach { r -> m.read(r).forEach { (metric, at, v) -> readings.getOrPut(date(at)) { mutableListOf() } += Reading(metric, at, v) } }
            val oldest = recs.minOfOrNull { date(m.order(it)) }
            val doneFrom = if (!more) from else if (m.byEnd || oldest == null) null else oldest.plusDays(1)
            if (doneFrom == null) { page(Page(emptyList(), null)); return@records }
            val whole = readings.keys.filter { !it.isBefore(doneFrom) }
            val rows = whole.flatMap { d ->
                readings.getValue(d).groupBy { it.metric }.map { (metric, rs) -> HealthBackup.row(metric, foldDay(metric, d, rs.map { it.at to it.value })) }
            }.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }
            whole.forEach { readings.remove(it) }
            page(Page(rows, doneFrom))
        }
    }

    private suspend fun nights(from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        // A night belongs to the day it ends: one that began the evening before is read too.
        records(SleepSessionRecord::class, back(from, 1), to, pageSize = 100) { recs, more ->
            val rows = recs.map { s ->
                Night(s.startTime, s.endTime, date(s.endTime), s.stages.sortedBy { it.startTime }.map { SleepSpan(it.startTime, it.endTime, stage(it.stage)) })
            }.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }.map { HealthBackup.row(it) }
            page(Page(rows, if (more) null else from))
        }
    }

    private suspend fun workouts(from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        records(ExerciseSessionRecord::class, from, to, pageSize = 500) { recs, more ->
            val rows = recs.map { Workout(it.startTime, it.endTime, date(it.startTime), exerciseName(it.exerciseType), it.title?.takeIf(String::isNotBlank)) }
                .filter { !it.date.isBefore(from) && !it.date.isAfter(to) }.map { HealthBackup.row(it) }
            page(Page(rows, if (more) null else from))
        }
    }

    private suspend fun mindfulness(from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        val minutes = sortedMapOf<LocalDate, Double>()
        records(MindfulnessSessionRecord::class, from, to, pageSize = 1000) { recs, more ->
            recs.forEach { minutes.merge(date(it.startTime), Duration.between(it.startTime, it.endTime).seconds / 60.0, Double::plus) }
            if (more) page(Page(emptyList(), null))
            else page(Page(minutes.filterKeys { !it.isBefore(from) && !it.isAfter(to) }.map { (d, v) -> HealthBackup.row(HealthMetric.Mindfulness, DayValue(d, v)) }, from))
        }
    }

    /** The cycle comes from several types: each read in full, then the days put together. */
    private suspend fun cycle(from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        val days = sortedMapOf<LocalDate, CycleDay>()
        fun update(d: LocalDate, f: (CycleDay) -> CycleDay) { days[d] = f(days[d] ?: CycleDay(d)) }
        suspend fun <T : Record> each(type: KClass<T>, lookBack: Long = 0, f: (T) -> Unit) {
            if (!can(type)) return
            records(type, back(from, lookBack), to, pageSize = 1000) { recs, _ -> recs.forEach(f); page(Page(emptyList(), null)) }
        }
        // A period that began before the stretch still covers its first days.
        each(MenstruationPeriodRecord::class, lookBack = 14) { p ->
            var d = date(p.startTime)
            val last = date(p.endTime.minusMillis(1))
            while (!d.isAfter(last)) { update(d) { it.copy(period = true) }; d = d.plusDays(1) }
        }
        each(MenstruationFlowRecord::class) { r -> update(date(r.time)) { it.copy(period = true, flow = r.flow) } }
        each(IntermenstrualBleedingRecord::class) { r -> update(date(r.time)) { it.copy(spotting = true) } }
        each(OvulationTestRecord::class) { r ->
            val positive = when (r.result) {
                OvulationTestRecord.RESULT_POSITIVE, OvulationTestRecord.RESULT_HIGH -> true
                OvulationTestRecord.RESULT_NEGATIVE -> false
                else -> null
            }
            if (positive != null) update(date(r.time)) { it.copy(ovulation = (it.ovulation == true) || positive) }
        }
        each(SexualActivityRecord::class) { r -> update(date(r.time)) { it.copy(intimacy = true) } }
        page(Page(days.values.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }.map { HealthBackup.row(it) }, from))
    }

    private fun stage(type: Int): SleepStage = when (type) {
        SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> SleepStage.Awake
        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> SleepStage.OutOfBed
        SleepSessionRecord.STAGE_TYPE_LIGHT -> SleepStage.Light
        SleepSessionRecord.STAGE_TYPE_DEEP -> SleepStage.Deep
        SleepSessionRecord.STAGE_TYPE_REM -> SleepStage.Rem
        else -> SleepStage.Asleep
    }

    /** A cumulative record type and the daily totals it gives, each turned into the metric's unit. */
    private class Sum(val type: KClass<out Record>, val id: String, val metrics: List<Triple<HealthMetric, AggregateMetric<*>, (Any) -> Double>>)

    /** One reading: of [metric], at [at]. */
    private data class Reading(val metric: HealthMetric, val at: Instant, val value: Double)

    /**
     * A measured record type, read as records: [read] gives each record's readings (metric, when,
     * value), [order] when Health Connect sorts it by. [byEnd]: its day is when it ends, so a page
     * can't tell which days are whole.
     */
    private class Measure(
        val type: KClass<out Record>,
        val id: String,
        val byEnd: Boolean = false,
        val order: (Record) -> Instant,
        val read: (Record) -> List<Triple<HealthMetric, Instant, Double>>,
    )

    private companion object {
        val Sums = listOf(
            Sum(StepsRecord::class, HealthMetric.Steps.key, listOf(Triple(HealthMetric.Steps, StepsRecord.COUNT_TOTAL) { (it as Long).toDouble() })),
            Sum(DistanceRecord::class, HealthMetric.Distance.key, listOf(Triple(HealthMetric.Distance, DistanceRecord.DISTANCE_TOTAL) { (it as androidx.health.connect.client.units.Length).inKilometers })),
            Sum(ActiveCaloriesBurnedRecord::class, HealthMetric.ActiveEnergy.key, listOf(Triple(HealthMetric.ActiveEnergy, ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL) { (it as androidx.health.connect.client.units.Energy).inKilocalories })),
            Sum(TotalCaloriesBurnedRecord::class, HealthMetric.TotalEnergy.key, listOf(Triple(HealthMetric.TotalEnergy, TotalCaloriesBurnedRecord.ENERGY_TOTAL) { (it as androidx.health.connect.client.units.Energy).inKilocalories })),
            Sum(FloorsClimbedRecord::class, HealthMetric.Floors.key, listOf(Triple(HealthMetric.Floors, FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL) { it as Double })),
            Sum(ElevationGainedRecord::class, HealthMetric.Elevation.key, listOf(Triple(HealthMetric.Elevation, ElevationGainedRecord.ELEVATION_GAINED_TOTAL) { (it as androidx.health.connect.client.units.Length).inMeters })),
            Sum(WheelchairPushesRecord::class, HealthMetric.WheelchairPushes.key, listOf(Triple(HealthMetric.WheelchairPushes, WheelchairPushesRecord.COUNT_TOTAL) { (it as Long).toDouble() })),
            Sum(HydrationRecord::class, HealthMetric.Water.key, listOf(Triple(HealthMetric.Water, HydrationRecord.VOLUME_TOTAL) { (it as androidx.health.connect.client.units.Volume).inLiters })),
            Sum(
                NutritionRecord::class,
                "nutrition",
                listOf(
                    Triple(HealthMetric.Calories, NutritionRecord.ENERGY_TOTAL) { (it as androidx.health.connect.client.units.Energy).inKilocalories },
                    Triple(HealthMetric.Protein, NutritionRecord.PROTEIN_TOTAL) { (it as androidx.health.connect.client.units.Mass).inGrams },
                    Triple(HealthMetric.Carbs, NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL) { (it as androidx.health.connect.client.units.Mass).inGrams },
                    Triple(HealthMetric.Fat, NutritionRecord.TOTAL_FAT_TOTAL) { (it as androidx.health.connect.client.units.Mass).inGrams },
                ),
            ),
        )

        /** Readings at a moment, of one metric. */
        @Suppress("UNCHECKED_CAST")
        fun <T : Record> point(type: KClass<T>, metric: HealthMetric, value: (T) -> Double?) =
            Measure(type, metric.key, order = { span(it)!!.first }) { r -> listOfNotNull(value(r as T)?.let { Triple(metric, span(r)!!.first, it) }) }

        /**
         * When a record starts and ends (the same moment for a reading): Health Connect's own
         * interfaces for this aren't public, so each type Nuo reads is named.
         */
        fun span(r: Record): Pair<Instant, Instant>? = when (r) {
            is RestingHeartRateRecord -> r.time to r.time
            is HeartRateVariabilityRmssdRecord -> r.time to r.time
            is BloodPressureRecord -> r.time to r.time
            is OxygenSaturationRecord -> r.time to r.time
            is RespiratoryRateRecord -> r.time to r.time
            is BodyTemperatureRecord -> r.time to r.time
            is BasalBodyTemperatureRecord -> r.time to r.time
            is BloodGlucoseRecord -> r.time to r.time
            is WeightRecord -> r.time to r.time
            is HeightRecord -> r.time to r.time
            is BodyFatRecord -> r.time to r.time
            is LeanBodyMassRecord -> r.time to r.time
            is BoneMassRecord -> r.time to r.time
            is BodyWaterMassRecord -> r.time to r.time
            is BasalMetabolicRateRecord -> r.time to r.time
            is MenstruationFlowRecord -> r.time to r.time
            is IntermenstrualBleedingRecord -> r.time to r.time
            is OvulationTestRecord -> r.time to r.time
            is SexualActivityRecord -> r.time to r.time
            is StepsRecord -> r.startTime to r.endTime
            is DistanceRecord -> r.startTime to r.endTime
            is ActiveCaloriesBurnedRecord -> r.startTime to r.endTime
            is TotalCaloriesBurnedRecord -> r.startTime to r.endTime
            is FloorsClimbedRecord -> r.startTime to r.endTime
            is ElevationGainedRecord -> r.startTime to r.endTime
            is WheelchairPushesRecord -> r.startTime to r.endTime
            is HydrationRecord -> r.startTime to r.endTime
            is NutritionRecord -> r.startTime to r.endTime
            is HeartRateRecord -> r.startTime to r.endTime
            is SleepSessionRecord -> r.startTime to r.endTime
            is ExerciseSessionRecord -> r.startTime to r.endTime
            is MindfulnessSessionRecord -> r.startTime to r.endTime
            is MenstruationPeriodRecord -> r.startTime to r.endTime
            is SkinTemperatureRecord -> r.startTime to r.endTime
            else -> null
        }

        val Measures: List<Measure> = listOf(
            point(RestingHeartRateRecord::class, HealthMetric.RestingHeartRate) { it.beatsPerMinute.toDouble() },
            point(HeartRateVariabilityRmssdRecord::class, HealthMetric.Hrv) { it.heartRateVariabilityMillis },
            Measure(BloodPressureRecord::class, "blood-pressure", order = { (it as BloodPressureRecord).time }) { r ->
                r as BloodPressureRecord
                listOf(Triple(HealthMetric.Systolic, r.time, r.systolic.inMillimetersOfMercury), Triple(HealthMetric.Diastolic, r.time, r.diastolic.inMillimetersOfMercury))
            },
            point(OxygenSaturationRecord::class, HealthMetric.Oxygen) { it.percentage.value },
            point(RespiratoryRateRecord::class, HealthMetric.Respiratory) { it.rate },
            point(BodyTemperatureRecord::class, HealthMetric.BodyTemperature) { it.temperature.inCelsius },
            point(BasalBodyTemperatureRecord::class, HealthMetric.BasalTemperature) { it.temperature.inCelsius },
            point(BloodGlucoseRecord::class, HealthMetric.Glucose) { it.level.inMillimolesPerLiter },
            point(WeightRecord::class, HealthMetric.Weight) { it.weight.inKilograms },
            point(HeightRecord::class, HealthMetric.Height) { it.height.inMeters * 100 },
            point(BodyFatRecord::class, HealthMetric.BodyFat) { it.percentage.value },
            point(LeanBodyMassRecord::class, HealthMetric.LeanMass) { it.mass.inKilograms },
            point(BoneMassRecord::class, HealthMetric.BoneMass) { it.mass.inKilograms },
            point(BodyWaterMassRecord::class, HealthMetric.BodyWater) { it.mass.inKilograms },
            point(BasalMetabolicRateRecord::class, HealthMetric.Bmr) { it.basalMetabolicRate.inKilocaloriesPerDay },
            // Read through the night, it belongs to the morning it ends.
            Measure(SkinTemperatureRecord::class, HealthMetric.SkinTemperature.key, byEnd = true, order = { (it as SkinTemperatureRecord).startTime }) { r ->
                r as SkinTemperatureRecord
                listOfNotNull(r.deltas.takeIf { it.isNotEmpty() }?.map { it.delta.inCelsius }?.average()?.let { Triple(HealthMetric.SkinTemperature, r.endTime, it) })
            },
        )

        val CycleTypes: List<KClass<out Record>> = listOf(
            MenstruationPeriodRecord::class,
            MenstruationFlowRecord::class,
            IntermenstrualBleedingRecord::class,
            OvulationTestRecord::class,
            SexualActivityRecord::class,
        )

        /** The record types behind each kind Nuo reads. */
        fun typesOf(id: String): List<KClass<out Record>> = Sums.filter { it.id == id }.map { it.type } + Measures.filter { it.id == id }.map { it.type } + when (id) {
            HealthMetric.HeartRate.key -> listOf(HeartRateRecord::class)
            HealthBackup.Nights -> listOf(SleepSessionRecord::class)
            HealthBackup.Workouts -> listOf(ExerciseSessionRecord::class)
            HealthMetric.Mindfulness.key -> listOf(MindfulnessSessionRecord::class)
            HealthBackup.Cycle -> CycleTypes
            else -> emptyList()
        }

        fun sourceOf(type: KClass<out Record>): String? = HealthSources.all.firstOrNull { type in typesOf(it.id) }?.id

        /** Every type Nuo reads that Health Connect has on any version this library supports. */
        val BaseTypes: List<KClass<out Record>> = Sums.map { it.type } + Measures.map { it.type }.filter { it != SkinTemperatureRecord::class } + listOf(
            HeartRateRecord::class,
            SleepSessionRecord::class,
            ExerciseSessionRecord::class,
        ) + CycleTypes

        /** Workout names, as people say them. */
        fun exerciseName(type: Int): String = when (type) {
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "Run"
            ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "Walk"
            ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "Hike"
            ExerciseSessionRecord.EXERCISE_TYPE_BIKING, ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "Ride"
            ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL, ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "Swim"
            ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "Strength"
            ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "Intervals"
            ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "Yoga"
            ExerciseSessionRecord.EXERCISE_TYPE_PILATES -> "Pilates"
            ExerciseSessionRecord.EXERCISE_TYPE_ROWING, ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "Rowing"
            ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "Elliptical"
            ExerciseSessionRecord.EXERCISE_TYPE_DANCING -> "Dance"
            ExerciseSessionRecord.EXERCISE_TYPE_TENNIS -> "Tennis"
            ExerciseSessionRecord.EXERCISE_TYPE_SOCCER -> "Football"
            ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL -> "Basketball"
            ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING -> "Stretching"
            ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS -> "Martial arts"
            ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING -> "Climbing"
            ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING, ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE -> "Stairs"
            else -> "Workout"
        }
    }
}

/**
 * A day's value from its readings (when, value), in any order: the last by time for what changes
 * slowly (weight), the average otherwise, with the day's extremes where there's more than one.
 */
internal fun foldDay(metric: HealthMetric, d: LocalDate, readings: List<Pair<Instant, Double>>): DayValue {
    val v = readings.sortedBy { it.first }.map { it.second }
    return DayValue(d, if (metric.daily == Daily.Last) v.last() else v.average(), v.min().takeIf { v.size > 1 }, v.max().takeIf { v.size > 1 })
}

/**
 * Two apps can write the same night or workout (a watch and a sleep app, say).
 * Where sessions overlap, keep the one that holds the most, so a day isn't counted twice.
 */
internal fun <T> List<T>.distinctSpans(start: (T) -> Instant, end: (T) -> Instant, weight: (T) -> java.time.Duration): List<T> {
    val kept = mutableListOf<T>()
    sortedByDescending(weight).forEach { s ->
        if (kept.none { k -> start(s) < end(k) && start(k) < end(s) }) kept += s
    }
    return kept
}
