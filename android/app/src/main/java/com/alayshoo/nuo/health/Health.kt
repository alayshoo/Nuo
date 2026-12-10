package com.alayshoo.nuo.health

import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * Where a reading belongs. Each area has its own colour across the Health tab,
 * so sleep always reads purple and the heart always red, whatever the widget.
 */
enum class HealthArea(val label: String) {
    Activity("Activity"),
    Heart("Heart"),
    Sleep("Sleep"),
    Body("Body"),
    Vitals("Vitals"),
    Nutrition("Nutrition"),
    Cycle("Cycle"),
    Mind("Mindfulness"),
}

/** How one day's readings become that day's value. */
enum class Daily {
    /** Added up: steps, water, minutes of exercise. */
    Sum,
    /** Averaged: heart rate, blood oxygen. */
    Mean,
    /** The day's last reading: weight, height. */
    Last,
}

/**
 * Everything Nuo reads from Health Connect that comes down to one number a day.
 * These are Health Connect's own standard types; the free-form records the
 * model will keep later (blood tests and the like) live elsewhere.
 */
enum class HealthMetric(
    val key: String,
    val label: String,
    val area: HealthArea,
    val unit: String,
    val daily: Daily,
    val decimals: Int = 0,
) {
    Steps("steps", "Steps", HealthArea.Activity, "steps", Daily.Sum),
    Distance("distance", "Distance", HealthArea.Activity, "km", Daily.Sum, 1),
    ActiveEnergy("active-energy", "Active energy", HealthArea.Activity, "kcal", Daily.Sum),
    TotalEnergy("total-energy", "Energy burned", HealthArea.Activity, "kcal", Daily.Sum),
    Exercise("exercise", "Exercise", HealthArea.Activity, "min", Daily.Sum),
    Floors("floors", "Floors climbed", HealthArea.Activity, "floors", Daily.Sum),
    Elevation("elevation", "Elevation gained", HealthArea.Activity, "m", Daily.Sum),
    WheelchairPushes("pushes", "Wheelchair pushes", HealthArea.Activity, "pushes", Daily.Sum),

    HeartRate("heart-rate", "Heart rate", HealthArea.Heart, "bpm", Daily.Mean),
    RestingHeartRate("resting-heart-rate", "Resting heart rate", HealthArea.Heart, "bpm", Daily.Mean),
    Hrv("hrv", "Heart rate variability", HealthArea.Heart, "ms", Daily.Mean),
    Systolic("systolic", "Systolic", HealthArea.Heart, "mmHg", Daily.Mean),
    Diastolic("diastolic", "Diastolic", HealthArea.Heart, "mmHg", Daily.Mean),

    Sleep("sleep", "Sleep", HealthArea.Sleep, "h", Daily.Sum, 1),

    Weight("weight", "Weight", HealthArea.Body, "kg", Daily.Last, 1),
    Height("height", "Height", HealthArea.Body, "cm", Daily.Last),
    BodyFat("body-fat", "Body fat", HealthArea.Body, "%", Daily.Last, 1),
    LeanMass("lean-mass", "Lean mass", HealthArea.Body, "kg", Daily.Last, 1),
    BoneMass("bone-mass", "Bone mass", HealthArea.Body, "kg", Daily.Last, 1),
    BodyWater("body-water", "Body water", HealthArea.Body, "kg", Daily.Last, 1),
    Bmr("bmr", "Basal metabolic rate", HealthArea.Body, "kcal", Daily.Mean),

    Oxygen("oxygen", "Blood oxygen", HealthArea.Vitals, "%", Daily.Mean),
    Respiratory("respiratory", "Respiratory rate", HealthArea.Vitals, "/min", Daily.Mean, 1),
    BodyTemperature("body-temp", "Body temperature", HealthArea.Vitals, "°C", Daily.Mean, 1),
    BasalTemperature("basal-temp", "Basal body temperature", HealthArea.Vitals, "°C", Daily.Mean, 2),
    SkinTemperature("skin-temp", "Skin temperature", HealthArea.Vitals, "°C", Daily.Mean, 1),
    Glucose("glucose", "Blood glucose", HealthArea.Vitals, "mmol/L", Daily.Mean, 1),

    Water("water", "Water", HealthArea.Nutrition, "L", Daily.Sum, 1),
    Calories("calories", "Calories eaten", HealthArea.Nutrition, "kcal", Daily.Sum),
    Protein("protein", "Protein", HealthArea.Nutrition, "g", Daily.Sum),
    Carbs("carbs", "Carbohydrates", HealthArea.Nutrition, "g", Daily.Sum),
    Fat("fat", "Fat", HealthArea.Nutrition, "g", Daily.Sum),

    Mindfulness("mindfulness", "Mindful minutes", HealthArea.Mind, "min", Daily.Sum),
    ;

    /** For cards too narrow for [label]. */
    val shortLabel: String get() = when (this) {
        ActiveEnergy -> "Active"
        TotalEnergy -> "Burned"
        Floors -> "Floors"
        Elevation -> "Elevation"
        WheelchairPushes -> "Pushes"
        RestingHeartRate -> "Resting HR"
        Hrv -> "HRV"
        Bmr -> "BMR"
        Respiratory -> "Breathing"
        BodyTemperature -> "Temperature"
        BasalTemperature -> "Basal temp"
        SkinTemperature -> "Skin temp"
        Glucose -> "Glucose"
        Calories -> "Eaten"
        Carbs -> "Carbs"
        Mindfulness -> "Mindful"
        else -> label
    }

    /** Skin temperature is read as the change from the wearer's own baseline. */
    val signed: Boolean get() = this == SkinTemperature

    companion object {
        fun of(key: String): HealthMetric? = entries.firstOrNull { it.key == key }
    }
}

/** One day of one metric. [low] and [high] are the day's extremes where they mean something (heart rate). */
data class DayValue(val date: LocalDate, val value: Double, val low: Double? = null, val high: Double? = null)

enum class SleepStage(val label: String) {
    Awake("Awake"),
    Rem("REM"),
    Light("Light"),
    Deep("Deep"),
    /** Asleep, with no stage given. */
    Asleep("Asleep"),
    OutOfBed("Out of bed"),
    ;

    val sleeping: Boolean get() = this != Awake && this != OutOfBed
}

data class SleepSpan(val start: Instant, val end: Instant, val stage: SleepStage) {
    val length: Duration get() = Duration.between(start, end)
}

/** One night, or a nap. Without stages, the whole session counts as asleep. */
data class Night(val start: Instant, val end: Instant, val date: LocalDate, val stages: List<SleepSpan>) {
    val asleep: Duration
        get() = if (stages.isEmpty()) Duration.between(start, end)
        else stages.filter { it.stage.sleeping }.fold(Duration.ZERO) { a, s -> a + s.length }

    fun time(stage: SleepStage): Duration = stages.filter { it.stage == stage }.fold(Duration.ZERO) { a, s -> a + s.length }
}

data class Workout(
    val start: Instant,
    val end: Instant,
    val date: LocalDate,
    val type: String,
    val title: String? = null,
) {
    val length: Duration get() = Duration.between(start, end)
}

/** One day of the menstrual cycle, as far as anything was logged. [flow]: 1 light to 3 heavy, 0 unknown. */
data class CycleDay(
    val date: LocalDate,
    val period: Boolean = false,
    val flow: Int? = null,
    val spotting: Boolean = false,
    val ovulation: Boolean? = null,
    val intimacy: Boolean = false,
)

/**
 * What Health Connect knows, as Nuo has read it: a value a day per metric
 * (days with nothing are simply absent), the nights, the workouts and the cycle.
 */
data class HealthData(
    val today: LocalDate,
    val days: Map<HealthMetric, List<DayValue>>,
    val nights: List<Night> = emptyList(),
    val workouts: List<Workout> = emptyList(),
    val cycle: List<CycleDay> = emptyList(),
    val readAt: Instant = Instant.now(),
    /**
     * The kinds (as the backup names them) that a read of Health Connect finished, from [readFrom]
     * to [today]: for these, what's missing in that stretch is gone from Health Connect too.
     * Null where that isn't known (data rebuilt from the server, the demo).
     */
    val complete: Set<String>? = null,
    val readFrom: LocalDate? = null,
    /** Whether the read that made this left anything out: too many records of a type, or one that failed. */
    val missed: Boolean = false,
) {
    fun has(metric: HealthMetric) = !days[metric].isNullOrEmpty()

    /** Whether there's anything at all. */
    val hasAny: Boolean get() = days.values.any { it.isNotEmpty() } || nights.isNotEmpty() || workouts.isNotEmpty() || cycle.isNotEmpty()

    /** The metrics with anything in them, in their natural order. */
    val metrics: List<HealthMetric> get() = HealthMetric.entries.filter(::has)

    fun latest(metric: HealthMetric): DayValue? = days[metric]?.lastOrNull()

    fun on(metric: HealthMetric, date: LocalDate): DayValue? = days[metric]?.lastOrNull { it.date == date }

    /** The last night, if it ended recently enough to still be "last night". */
    val lastNight: Night? get() = nights.lastOrNull { !it.date.isBefore(today.minusDays(1)) }

    companion object {
        fun empty(today: LocalDate) = HealthData(today, emptyMap())
    }
}
