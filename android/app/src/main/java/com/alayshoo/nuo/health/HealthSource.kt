package com.alayshoo.nuo.health

import java.time.LocalDate

/** Whether Health Connect is on this phone. */
enum class HealthAvailability { Available, UpdateNeeded, Missing, Unsupported }

/**
 * One thing Nuo reads from Health Connect on its own: steps, a type of measurement, the nights.
 * It's read when any of [permissions] is granted, and makes rows of [kinds] (as the backup names
 * them): nutrition makes calories, protein, carbs and fat; sleep makes nights.
 */
data class Source(
    val id: String,
    val label: String,
    val area: HealthArea,
    /** What its rows count, for the screen that shows a read: days, nights, workouts. */
    val unit: String,
    val kinds: Set<String>,
    val permissions: Set<String>,
    /**
     * For a kind whose rows bring several types together (the cycle), each field's permission: a
     * field no longer allowed isn't read as gone, its last value is carried over.
     */
    val fields: Map<String, String> = emptyMap(),
    /**
     * Days before a read's first that it reaches back to, for records that start earlier than the
     * day they count for (a night, a period). Without the history permission Health Connect won't
     * go past the last 30 days, so the first days of those aren't known whole.
     */
    val lookBack: Long = 0,
)

object HealthSources {
    private const val P = "android.permission.health."
    private fun metric(m: HealthMetric, permission: String) = Source(m.key, m.label, m.area, "days", setOf(m.key), setOf(P + permission))

    val all: List<Source> = listOf(
        metric(HealthMetric.Steps, "READ_STEPS"),
        metric(HealthMetric.Distance, "READ_DISTANCE"),
        metric(HealthMetric.ActiveEnergy, "READ_ACTIVE_CALORIES_BURNED"),
        metric(HealthMetric.TotalEnergy, "READ_TOTAL_CALORIES_BURNED"),
        metric(HealthMetric.Floors, "READ_FLOORS_CLIMBED"),
        metric(HealthMetric.Elevation, "READ_ELEVATION_GAINED"),
        metric(HealthMetric.WheelchairPushes, "READ_WHEELCHAIR_PUSHES"),
        metric(HealthMetric.HeartRate, "READ_HEART_RATE"),
        metric(HealthMetric.RestingHeartRate, "READ_RESTING_HEART_RATE"),
        metric(HealthMetric.Hrv, "READ_HEART_RATE_VARIABILITY"),
        Source("blood-pressure", "Blood pressure", HealthArea.Heart, "days", setOf(HealthMetric.Systolic.key, HealthMetric.Diastolic.key), setOf(P + "READ_BLOOD_PRESSURE")),
        Source(HealthBackup.Nights, "Sleep", HealthArea.Sleep, "nights", setOf(HealthBackup.Nights), setOf(P + "READ_SLEEP"), lookBack = 1),
        Source(HealthBackup.Workouts, "Workouts", HealthArea.Activity, "workouts", setOf(HealthBackup.Workouts), setOf(P + "READ_EXERCISE")),
        metric(HealthMetric.Weight, "READ_WEIGHT"),
        metric(HealthMetric.Height, "READ_HEIGHT"),
        metric(HealthMetric.BodyFat, "READ_BODY_FAT"),
        metric(HealthMetric.LeanMass, "READ_LEAN_BODY_MASS"),
        metric(HealthMetric.BoneMass, "READ_BONE_MASS"),
        metric(HealthMetric.BodyWater, "READ_BODY_WATER_MASS"),
        metric(HealthMetric.Bmr, "READ_BASAL_METABOLIC_RATE"),
        metric(HealthMetric.Oxygen, "READ_OXYGEN_SATURATION"),
        metric(HealthMetric.Respiratory, "READ_RESPIRATORY_RATE"),
        metric(HealthMetric.BodyTemperature, "READ_BODY_TEMPERATURE"),
        metric(HealthMetric.BasalTemperature, "READ_BASAL_BODY_TEMPERATURE"),
        metric(HealthMetric.SkinTemperature, "READ_SKIN_TEMPERATURE").copy(lookBack = 1),
        metric(HealthMetric.Glucose, "READ_BLOOD_GLUCOSE"),
        metric(HealthMetric.Water, "READ_HYDRATION"),
        Source(
            "nutrition", "Nutrition", HealthArea.Nutrition, "days",
            setOf(HealthMetric.Calories.key, HealthMetric.Protein.key, HealthMetric.Carbs.key, HealthMetric.Fat.key), setOf(P + "READ_NUTRITION"),
        ),
        metric(HealthMetric.Mindfulness, "READ_MINDFULNESS"),
        Source(
            HealthBackup.Cycle, "Cycle", HealthArea.Cycle, "days", setOf(HealthBackup.Cycle),
            setOf(P + "READ_MENSTRUATION", P + "READ_INTERMENSTRUAL_BLEEDING", P + "READ_OVULATION_TEST", P + "READ_SEXUAL_ACTIVITY"),
            mapOf(
                "period" to P + "READ_MENSTRUATION", "flow" to P + "READ_MENSTRUATION", "spotting" to P + "READ_INTERMENSTRUAL_BLEEDING",
                "ovulation" to P + "READ_OVULATION_TEST", "intimacy" to P + "READ_SEXUAL_ACTIVITY",
            ),
            lookBack = 14,
        ),
    )

    fun granted(granted: Set<String>): List<Source> = all.filter { s -> s.permissions.any { it in granted } }

    fun of(id: String): Source? = all.firstOrNull { it.id == id }
}

/**
 * What one call to Health Connect brought in a read: [rows], each whole (a day with all its
 * readings, a night with its stages). From [doneFrom] to the end of the read, every day is read
 * in full, so what isn't there is gone; null when no day is whole yet.
 */
class Page(val rows: List<BackupRow>, val doneFrom: LocalDate?)

/** Days of one source that changed in Health Connect, and want reading again. */
data class Dirty(val source: String, val from: LocalDate, val to: LocalDate)

/**
 * One page of what changed in Health Connect since a token was taken. Deletions only name the
 * record, not what it was or when: [deletions] says some came, for the caller to read again around them.
 */
class Changes(val dirty: List<Dirty>, val deletions: Boolean, val next: String, val more: Boolean, val expired: Boolean = false)

/** A call to Health Connect that didn't answer in time: it may still be working, so the caller should wait before the next. */
class HealthTimeout(message: String) : Exception(message)

/** Where health data comes from: Health Connect on a phone, a made-up year in the screenshots. */
interface HealthSource {
    /** The day a stand-in's data ends on, so it reads the same whenever it's shown; null for the real calendar. */
    val today: java.time.LocalDate? get() = null
    /** Every permission Nuo would like: read access to each type it knows, and history past 30 days. */
    suspend fun wanted(): Set<String>
    suspend fun availability(): HealthAvailability
    suspend fun granted(): Set<String>

    /**
     * Reads [source] for the days [from] to [to], newest first where it can, telling [page] after
     * each call to Health Connect what it brought, so nothing read waits on the rest of the read.
     */
    suspend fun read(source: Source, from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit)

    /** A token for what changes from now on, in what [sources] read. */
    suspend fun changesToken(sources: List<Source>): String

    /** What changed since [token], one page of it, in terms of [sources]. */
    suspend fun changes(token: String, sources: List<Source>): Changes

    companion object {
        /** A year, which the longest range on the toggle shows. */
        const val FullDays = 366
        const val HistoryPermission = "android.permission.health.READ_HEALTH_DATA_HISTORY"
    }
}
