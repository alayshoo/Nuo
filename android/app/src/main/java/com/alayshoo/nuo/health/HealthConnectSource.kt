package com.alayshoo.nuo.health

import android.content.Context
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
import android.util.Log
import kotlin.reflect.KClass
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.coroutineScope

/** A guard against runaway paging on very busy types: the newest 50,000 records of each. */
private const val MaxPages = 10

/** Past this one type is given up on, so a stuck read can't hold the rest. */
private const val ReadTimeoutMs = 30_000L

private const val Tag = "NuoHealth"

/**
 * Reads Health Connect. Cumulative types (steps, energy, water) go through
 * Health Connect's own daily aggregation, which removes the overlap when two
 * apps record the same walk; measured types are read as records and averaged
 * per day here. Each type is read on its own, so one that fails or isn't
 * shared doesn't stop the rest.
 */
@OptIn(androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi::class)
class HealthConnectSource(private val context: Context) : HealthSource {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val client by lazy { HealthConnectClient.getOrCreate(context) }

    override suspend fun availability(): HealthAvailability = if (android.os.Build.VERSION.SDK_INT < 28) HealthAvailability.Unsupported else when (HealthConnectClient.getSdkStatus(context)) {
        HealthConnectClient.SDK_AVAILABLE -> HealthAvailability.Available
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthAvailability.UpdateNeeded
        else -> HealthAvailability.Missing
    }

    override suspend fun granted(): Set<String> = client.permissionController.getGrantedPermissions()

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

    /** While a read runs: told of each page of records as it comes in, by record type. */
    @Volatile private var onPage: ((KClass<*>, Int) -> Unit)? = null

    override suspend fun read(granted: Set<String>, today: LocalDate, days: Int, progress: (List<KindProgress>) -> Unit): HealthData =
        // Off the main thread: folding tens of thousands of records there would stall the screen, and the timeouts with it.
        withContext(Dispatchers.Default) {
            try { readAll(granted, today, days, progress) } finally { onPage = null }
        }

    private suspend fun readAll(granted: Set<String>, today: LocalDate, days: Int, progress: (List<KindProgress>) -> Unit): HealthData = coroutineScope {
        val start = today.minusDays(days - 1L)
        val began = System.nanoTime()
        short.clear()
        failed.clear()
        fun can(type: KClass<out Record>) = HealthPermission.getReadPermission(type) in granted
        val values = mutableMapOf<HealthMetric, List<DayValue>>()

        // Every kind is a step, all listed before any starts, so the screen can show each one as it goes.
        val kinds = LinkedHashMap<String, KindProgress>()
        fun update(label: String, f: (KindProgress) -> KindProgress) {
            synchronized(kinds) { kinds[label] = f(kinds.getValue(label)) }
            progress(synchronized(kinds) { kinds.values.toList() })
        }
        val labelOf = mutableMapOf<KClass<*>, String>()
        onPage = { type, n -> labelOf[type]?.let { label -> update(label) { it.copy(count = it.count + n) } } }
        val steps = mutableListOf<Deferred<*>>()
        // A few at a time: Health Connect serves one app's calls in turn, and a timeout should only count a call's own time.
        val gate = Semaphore(4)
        fun now() = android.os.SystemClock.elapsedRealtime()

        /**
         * One kind: [types] are the record types whose pages count towards it; for an aggregate,
         * [size] says how many days came back instead.
         */
        fun <T : Any> step(label: String, area: HealthArea, unit: String, types: List<KClass<*>> = emptyList(), size: ((T) -> Int)? = null, block: suspend () -> T): Deferred<T?> {
            kinds[label] = KindProgress(label, area, unit)
            types.forEach { labelOf[it] = label }
            return async(start = CoroutineStart.LAZY) {
                gate.withPermit {
                    val t0 = now()
                    Log.i(Tag, "$label: reading")
                    update(label) { it.copy(status = KindStatus.Reading, startedAt = t0) }
                    try {
                        val result = withTimeoutOrNull(ReadTimeoutMs) { block() }
                        if (result == null) Log.w(Tag, "$label: gave up after ${ReadTimeoutMs / 1000} s") else Log.i(Tag, "$label: done in ${now() - t0} ms")
                        update(label) {
                            it.copy(
                                status = if (result == null) KindStatus.TimedOut else KindStatus.Done,
                                count = if (result != null && size != null) size(result) else it.count,
                                tookMs = now() - t0,
                            )
                        }
                        result
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(Tag, "$label: $e")
                        update(label) { it.copy(status = KindStatus.Failed, tookMs = now() - t0, error = e.message ?: e.javaClass.simpleName) }
                        null
                    }
                }
            }.also { steps += it }
        }

        // Cumulative types, one aggregation per record type: Health Connect gives days, not records.
        val sums = Sums.filter { can(it.type) }.map { s ->
            step(s.label, s.metrics.first().first.area, "days", size = { r: List<Pair<LocalDate, AggregationResult>> -> r.size }) {
                daily(s.metrics.map { it.second }.toSet(), start, today)
            }
        }
        val heart = if (can(HeartRateRecord::class)) step("Heart rate", HealthArea.Heart, "days", size = { r: List<Pair<LocalDate, AggregationResult>> -> r.size }) {
            daily(setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX), start, today)
        } else null

        // Measured types, read as records.
        val measured = Measures.filter { can(it.type) }.map { m ->
            step(m.label, m.area, "records", listOf(m.type)) { m.read(this@HealthConnectSource, start, today) }
        }
        val sleep = if (can(SleepSessionRecord::class)) step("Sleep", HealthArea.Sleep, "nights", listOf(SleepSessionRecord::class), size = { n: List<Night> -> n.size }) { nights(start, today) } else null
        val workouts = if (can(ExerciseSessionRecord::class)) step("Workouts", HealthArea.Activity, "workouts", listOf(ExerciseSessionRecord::class), size = { w: List<Workout> -> w.size }) { workouts(start, today) } else null
        val mindful = if (can(MindfulnessSessionRecord::class)) step("Mindfulness", HealthArea.Mind, "sessions", listOf(MindfulnessSessionRecord::class)) {
            records(MindfulnessSessionRecord::class, start, today)
                .groupBy { date(it.startTime) }
                .map { (d, s) -> DayValue(d, s.sumOf { java.time.Duration.between(it.startTime, it.endTime).seconds } / 60.0) }
                .sortedBy { it.date }
        } else null
        val cycle = if (CycleTypes.any(::can)) step("Cycle", HealthArea.Cycle, "records", CycleTypes) { cycle(granted, start, today) } else null
        progress(kinds.values.toList())
        steps.forEach { it.start() }

        val sumResults = sums.map { it.await() }
        Sums.filter { can(it.type) }.zip(sumResults).forEach { (s, groups) ->
            if (groups == null) return@forEach
            s.metrics.forEach { (metric, aggregate, convert) ->
                values[metric] = groups.mapNotNull { (d, r) -> r[aggregate]?.let { convert(it) }?.takeIf { it > 0 }?.let { DayValue(d, it) } }
            }
        }
        heart?.await()?.let { groups ->
            values[HealthMetric.HeartRate] = groups.mapNotNull { (d, r) ->
                r[HeartRateRecord.BPM_AVG]?.let { DayValue(d, it.toDouble(), r[HeartRateRecord.BPM_MIN]?.toDouble(), r[HeartRateRecord.BPM_MAX]?.toDouble()) }
            }
        }
        Measures.filter { can(it.type) }.zip(measured).forEach { (m, d) ->
            d.await()?.let { found ->
                // Cut off part way through its oldest day: that day is only part read, so leave it out.
                values.putAll(if (m.type in short) found.mapValues { (_, v) -> v.minByOrNull { it.date }?.date?.let { oldest -> v.filter { it.date != oldest } } ?: v } else found)
            }
        }
        val nights = sleep?.await().orEmpty()
        if (nights.isNotEmpty()) {
            values[HealthMetric.Sleep] = nights.groupBy { it.date }.map { (d, n) -> DayValue(d, n.sumOf { it.asleep.seconds } / 3600.0) }.sortedBy { it.date }
        }
        val sessions = workouts?.await().orEmpty()
        // Exercise minutes come from the sessions themselves, so they agree with the workout list.
        if (sessions.isNotEmpty()) {
            values[HealthMetric.Exercise] = sessions.groupBy { it.date }.map { (d, w) -> DayValue(d, w.sumOf { it.length.seconds } / 60.0) }.sortedBy { it.date }
        }
        mindful?.await()?.takeIf { it.isNotEmpty() }?.let { values[HealthMetric.Mindfulness] = it }

        val cycleDays = cycle?.await().orEmpty()
        Log.i(Tag, "read $days days in ${(System.nanoTime() - began) / 1_000_000} ms")
        // The kinds this read finished, as the backup names them: for these, what it found is all there is.
        val complete = buildSet {
            Sums.filter { can(it.type) }.zip(sumResults).forEach { (s, r) -> if (r != null) s.metrics.forEach { add(it.first.key) } }
            if (heart?.await() != null) add(HealthMetric.HeartRate.key)
            // Not a kind whose records ran past what a read takes, nor the cycle unless every type of it came in.
            Measures.filter { can(it.type) }.zip(measured).forEach { (m, d) -> if (m.type !in short) d.await()?.keys?.forEach { add(it.key) } }
            if (sleep?.await() != null && SleepSessionRecord::class !in short) add(HealthBackup.Nights)
            if (workouts?.await() != null && ExerciseSessionRecord::class !in short) add(HealthBackup.Workouts)
            if (mindful?.await() != null && MindfulnessSessionRecord::class !in short) add(HealthMetric.Mindfulness.key)
            if (cycle?.await() != null && CycleTypes.all { can(it) && it !in short }) add(HealthBackup.Cycle)
        }
        HealthData(today, values.filterValues { it.isNotEmpty() }, nights, sessions, cycleDays, complete = complete, readFrom = start, missed = failed.isNotEmpty())
    }

    /** One aggregation result per day, from [start] to [end], both whole days in local time. */
    private suspend fun daily(metrics: Set<AggregateMetric<*>>, start: LocalDate, end: LocalDate): List<Pair<LocalDate, AggregationResult>> =
        client.aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                metrics,
                TimeRangeFilter.between(start.atStartOfDay(), end.plusDays(1).atStartOfDay()),
                java.time.Period.ofDays(1),
            ),
        ).map { it.startTime.toLocalDate() to it.result }

    /** Record types the current read didn't get all of: too many records, or a read that failed. */
    private val short: MutableSet<KClass<*>> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Of those, the ones that failed: a read worth doing again, unlike one that's simply too big. */
    private val failed: MutableSet<KClass<*>> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Every record of a type between the two days, newest first so a cut-off drops the oldest. */
    internal suspend fun <T : Record> records(type: KClass<T>, start: LocalDate, end: LocalDate): List<T> {
        val filter = TimeRangeFilter.between(start.atStartOfDay(zone).toInstant(), end.plusDays(1).atStartOfDay(zone).toInstant())
        val out = mutableListOf<T>()
        var token: String? = null
        var pages = 0
        do {
            val response = client.readRecords(ReadRecordsRequest(type, filter, ascendingOrder = false, pageSize = 5000, pageToken = token))
            out += response.records
            onPage?.invoke(type, response.records.size)
            token = response.pageToken
        } while (token != null && ++pages < MaxPages)
        // Stopped with more to come: the oldest records of the stretch weren't read.
        if (token != null) short += type
        return out
    }

    internal fun date(at: Instant): LocalDate = at.atZone(zone).toLocalDate()

    private suspend fun nights(start: LocalDate, end: LocalDate): List<Night> =
        records(SleepSessionRecord::class, start.minusDays(1), end).map { s ->
            Night(
                s.startTime, s.endTime, date(s.endTime),
                s.stages.sortedBy { it.startTime }.map { SleepSpan(it.startTime, it.endTime, stage(it.stage)) },
            )
        }.filter { !it.date.isBefore(start) }.distinctSpans({ it.start }, { it.end }, { it.asleep }).sortedBy { it.end }

    private fun stage(type: Int): SleepStage = when (type) {
        SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> SleepStage.Awake
        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> SleepStage.OutOfBed
        SleepSessionRecord.STAGE_TYPE_LIGHT -> SleepStage.Light
        SleepSessionRecord.STAGE_TYPE_DEEP -> SleepStage.Deep
        SleepSessionRecord.STAGE_TYPE_REM -> SleepStage.Rem
        else -> SleepStage.Asleep
    }

    private suspend fun workouts(start: LocalDate, end: LocalDate): List<Workout> =
        records(ExerciseSessionRecord::class, start, end)
            .map { Workout(it.startTime, it.endTime, date(it.startTime), exerciseName(it.exerciseType), it.title?.takeIf(String::isNotBlank)) }
            .distinctSpans({ it.start }, { it.end }, { it.length })
            .sortedBy { it.start }

    private suspend fun cycle(granted: Set<String>, start: LocalDate, end: LocalDate): List<CycleDay> {
        fun can(type: KClass<out Record>) = HealthPermission.getReadPermission(type) in granted
        val days = sortedMapOf<LocalDate, CycleDay>()
        fun update(d: LocalDate, f: (CycleDay) -> CycleDay) { days[d] = f(days[d] ?: CycleDay(d)) }
        // Each type on its own: one that fails doesn't take the others with it.
        suspend fun <T : Record> each(type: KClass<T>, f: (T) -> Unit) {
            if (can(type)) (attempt { records(type, start, end) } ?: run { short += type; failed += type; null })?.forEach(f)
        }
        each(MenstruationPeriodRecord::class) { p ->
            var d = date(p.startTime)
            val last = date(p.endTime.minusMillis(1))
            while (!d.isAfter(last)) { update(d) { it.copy(period = true) }; d = d.plusDays(1) }
        }
        each(MenstruationFlowRecord::class) { r ->
            update(date(r.time)) { it.copy(period = true, flow = r.flow) }
        }
        each(IntermenstrualBleedingRecord::class) { r ->
            update(date(r.time)) { it.copy(spotting = true) }
        }
        each(OvulationTestRecord::class) { r ->
            val positive = when (r.result) {
                OvulationTestRecord.RESULT_POSITIVE, OvulationTestRecord.RESULT_HIGH -> true
                OvulationTestRecord.RESULT_NEGATIVE -> false
                else -> null
            }
            if (positive != null) update(date(r.time)) { it.copy(ovulation = (it.ovulation == true) || positive) }
        }
        each(SexualActivityRecord::class) { r ->
            update(date(r.time)) { it.copy(intimacy = true) }
        }
        return days.values.toList()
    }

    /** A cumulative record type and the daily totals it gives, each turned into the metric's unit. */
    private class Sum(val type: KClass<out Record>, val label: String, val metrics: List<Triple<HealthMetric, AggregateMetric<*>, (Any) -> Double>>)

    /** A measured record type: read as records and folded into days. */
    private class Measure(val type: KClass<out Record>, val label: String, val area: HealthArea, val read: suspend (HealthConnectSource, LocalDate, LocalDate) -> Map<HealthMetric, List<DayValue>>)

    private companion object {
        val Sums = listOf(
            Sum(StepsRecord::class, HealthMetric.Steps.label, listOf(Triple(HealthMetric.Steps, StepsRecord.COUNT_TOTAL) { (it as Long).toDouble() })),
            Sum(DistanceRecord::class, HealthMetric.Distance.label, listOf(Triple(HealthMetric.Distance, DistanceRecord.DISTANCE_TOTAL) { (it as androidx.health.connect.client.units.Length).inKilometers })),
            Sum(ActiveCaloriesBurnedRecord::class, HealthMetric.ActiveEnergy.label, listOf(Triple(HealthMetric.ActiveEnergy, ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL) { (it as androidx.health.connect.client.units.Energy).inKilocalories })),
            Sum(TotalCaloriesBurnedRecord::class, HealthMetric.TotalEnergy.label, listOf(Triple(HealthMetric.TotalEnergy, TotalCaloriesBurnedRecord.ENERGY_TOTAL) { (it as androidx.health.connect.client.units.Energy).inKilocalories })),
            Sum(FloorsClimbedRecord::class, HealthMetric.Floors.label, listOf(Triple(HealthMetric.Floors, FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL) { it as Double })),
            Sum(ElevationGainedRecord::class, HealthMetric.Elevation.label, listOf(Triple(HealthMetric.Elevation, ElevationGainedRecord.ELEVATION_GAINED_TOTAL) { (it as androidx.health.connect.client.units.Length).inMeters })),
            Sum(WheelchairPushesRecord::class, HealthMetric.WheelchairPushes.label, listOf(Triple(HealthMetric.WheelchairPushes, WheelchairPushesRecord.COUNT_TOTAL) { (it as Long).toDouble() })),
            Sum(HydrationRecord::class, HealthMetric.Water.label, listOf(Triple(HealthMetric.Water, HydrationRecord.VOLUME_TOTAL) { (it as androidx.health.connect.client.units.Volume).inLiters })),
            Sum(
                NutritionRecord::class,
                "Nutrition",
                listOf(
                    Triple(HealthMetric.Calories, NutritionRecord.ENERGY_TOTAL) { (it as androidx.health.connect.client.units.Energy).inKilocalories },
                    Triple(HealthMetric.Protein, NutritionRecord.PROTEIN_TOTAL) { (it as androidx.health.connect.client.units.Mass).inGrams },
                    Triple(HealthMetric.Carbs, NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL) { (it as androidx.health.connect.client.units.Mass).inGrams },
                    Triple(HealthMetric.Fat, NutritionRecord.TOTAL_FAT_TOTAL) { (it as androidx.health.connect.client.units.Mass).inGrams },
                ),
            ),
        )

        /** Readings at a moment, folded into one value per local day. */
        fun <T : Record> point(type: KClass<T>, metric: HealthMetric, time: (T) -> Instant, value: (T) -> Double?) =
            Measure(type, metric.label, metric.area) { src, start, end ->
                mapOf(metric to fold(metric, src.records(type, start, end).mapNotNull { r -> value(r)?.let { src.date(time(r)) to it } }))
            }

        fun fold(metric: HealthMetric, readings: List<Pair<LocalDate, Double>>): List<DayValue> =
            readings.groupBy({ it.first }, { it.second }).map { (d, v) ->
                DayValue(d, if (metric.daily == Daily.Last) v.last() else v.average(), v.min().takeIf { v.size > 1 }, v.max().takeIf { v.size > 1 })
            }.sortedBy { it.date }

        val Measures = listOf(
            point(RestingHeartRateRecord::class, HealthMetric.RestingHeartRate, { it.time }) { it.beatsPerMinute.toDouble() },
            point(HeartRateVariabilityRmssdRecord::class, HealthMetric.Hrv, { it.time }) { it.heartRateVariabilityMillis },
            Measure(BloodPressureRecord::class, "Blood pressure", HealthArea.Heart) { src, start, end ->
                val r = src.records(BloodPressureRecord::class, start, end)
                mapOf(
                    HealthMetric.Systolic to fold(HealthMetric.Systolic, r.map { src.date(it.time) to it.systolic.inMillimetersOfMercury }),
                    HealthMetric.Diastolic to fold(HealthMetric.Diastolic, r.map { src.date(it.time) to it.diastolic.inMillimetersOfMercury }),
                )
            },
            point(OxygenSaturationRecord::class, HealthMetric.Oxygen, { it.time }) { it.percentage.value },
            point(RespiratoryRateRecord::class, HealthMetric.Respiratory, { it.time }) { it.rate },
            point(BodyTemperatureRecord::class, HealthMetric.BodyTemperature, { it.time }) { it.temperature.inCelsius },
            point(BasalBodyTemperatureRecord::class, HealthMetric.BasalTemperature, { it.time }) { it.temperature.inCelsius },
            point(BloodGlucoseRecord::class, HealthMetric.Glucose, { it.time }) { it.level.inMillimolesPerLiter },
            point(WeightRecord::class, HealthMetric.Weight, { it.time }) { it.weight.inKilograms },
            point(HeightRecord::class, HealthMetric.Height, { it.time }) { it.height.inMeters * 100 },
            point(BodyFatRecord::class, HealthMetric.BodyFat, { it.time }) { it.percentage.value },
            point(LeanBodyMassRecord::class, HealthMetric.LeanMass, { it.time }) { it.mass.inKilograms },
            point(BoneMassRecord::class, HealthMetric.BoneMass, { it.time }) { it.mass.inKilograms },
            point(BodyWaterMassRecord::class, HealthMetric.BodyWater, { it.time }) { it.mass.inKilograms },
            point(BasalMetabolicRateRecord::class, HealthMetric.Bmr, { it.time }) { it.basalMetabolicRate.inKilocaloriesPerDay },
            point(SkinTemperatureRecord::class, HealthMetric.SkinTemperature, { it.endTime }) { r ->
                r.deltas.takeIf { it.isNotEmpty() }?.map { it.delta.inCelsius }?.average()
            },
        )

        val CycleTypes: List<KClass<out Record>> = listOf(
            MenstruationPeriodRecord::class,
            MenstruationFlowRecord::class,
            IntermenstrualBleedingRecord::class,
            OvulationTestRecord::class,
            SexualActivityRecord::class,
        )

        /** Every type Nuo reads that Health Connect has on any version this library supports. */
        val BaseTypes: List<KClass<out Record>> = Sums.map { it.type } + Measures.map { it.type }.filter { it != SkinTemperatureRecord::class } + listOf(
            HeartRateRecord::class,
            SleepSessionRecord::class,
            ExerciseSessionRecord::class,
            MenstruationPeriodRecord::class,
            MenstruationFlowRecord::class,
            IntermenstrualBleedingRecord::class,
            OvulationTestRecord::class,
            SexualActivityRecord::class,
        )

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

/** A failed or stuck read gives nothing, but a cancelled one still stops. */
private suspend fun <T> attempt(block: suspend () -> T): T? = try {
    kotlinx.coroutines.withTimeoutOrNull(ReadTimeoutMs) { block() }
        ?: null.also { Log.w(Tag, "a read took over ${ReadTimeoutMs / 1000} s, skipped") }
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w(Tag, "a read failed: $e")
    null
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
