package com.example.workout30m.data

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class Slot30MinMetric(
    val slotStart: Instant,
    val label: String,
    val steps: Long = 0L,
    val distanceMeters: Double = 0.0,
    val activeCaloriesKcal: Double = 0.0,
    val activeMinutes: Double = 0.0,
    val hasSamsungHealth: Boolean = false,
    val hasOtherSource: Boolean = false
)

object HealthPermissions {
    val REQUIRED = setOf(
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(DistanceRecord::class),
        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    )
}

class Workout30MinAggregator(
    private val client: HealthConnectClient,
    private val zoneId: ZoneId = ZoneId.systemDefault()
) {
    private val slotMillis = 30L * 60L * 1000L
    private val formatter = DateTimeFormatter.ofPattern("HH:mm").withZone(zoneId)

    suspend fun getChangesToken(): String {
        return client.getChangesToken(
            ChangesTokenRequest(
                recordTypes = setOf(
                    StepsRecord::class,
                    DistanceRecord::class,
                    ActiveCaloriesBurnedRecord::class,
                    ExerciseSessionRecord::class
                )
            )
        )
    }

    suspend fun aggregateRange(start: Instant, end: Instant): List<Slot30MinMetric> {
        val filter = TimeRangeFilter.between(start, end)

        val stepsRecords = client.readRecords(
            ReadRecordsRequest(StepsRecord::class, filter)
        ).records

        val distanceRecords = client.readRecords(
            ReadRecordsRequest(DistanceRecord::class, filter)
        ).records

        val calorieRecords = client.readRecords(
            ReadRecordsRequest(ActiveCaloriesBurnedRecord::class, filter)
        ).records

        val exerciseRecords = client.readRecords(
            ReadRecordsRequest(ExerciseSessionRecord::class, filter)
        ).records

        val slots = linkedMapOf<Long, MutableSlot>()

        fun slotOf(instant: Instant): MutableSlot {
            val key = (instant.toEpochMilli() / slotMillis) * slotMillis
            return slots.getOrPut(key) { MutableSlot(Instant.ofEpochMilli(key)) }
        }

        for (r in stepsRecords) {
            val pkg = r.metadata.dataOrigin.packageName
            val isSamsung = pkg == "com.sec.android.app.shealth"
            distributeByOverlap(r.startTime, r.endTime, r.count.toDouble()) { sStart, part ->
                val slot = slotOf(sStart)
                slot.markSource(isSamsung)
                // 동일 슬롯에 삼성 헬스와 타 소스 값이 겹칠 때 중복 합산을 피하기 위해 소스별 최대값 유지
                if (isSamsung) {
                    slot.samsungSteps = maxOf(slot.samsungSteps, part.toLong())
                } else {
                    slot.otherSteps += part.toLong()
                }
            }
        }

        for (r in distanceRecords) {
            val pkg = r.metadata.dataOrigin.packageName
            val isSamsung = pkg == "com.sec.android.app.shealth"
            distributeByOverlap(r.startTime, r.endTime, r.distance.inMeters) { sStart, part ->
                val slot = slotOf(sStart)
                slot.markSource(isSamsung)
                if (isSamsung) {
                    slot.samsungDistance = maxOf(slot.samsungDistance, part)
                } else {
                    slot.otherDistance += part
                }
            }
        }

        for (r in calorieRecords) {
            val pkg = r.metadata.dataOrigin.packageName
            val isSamsung = pkg == "com.sec.android.app.shealth"
            distributeByOverlap(r.startTime, r.endTime, r.energy.inKilocalories) { sStart, part ->
                val slot = slotOf(sStart)
                slot.markSource(isSamsung)
                if (isSamsung) {
                    slot.samsungCalories = maxOf(slot.samsungCalories, part)
                } else {
                    slot.otherCalories += part
                }
            }
        }

        for (ex in exerciseRecords) {
            val pkg = ex.metadata.dataOrigin.packageName
            val isSamsung = pkg == "com.sec.android.app.shealth"
            val totalMinutes = (ex.endTime.toEpochMilli() - ex.startTime.toEpochMilli()) / 60_000.0
            if (totalMinutes > 0.0) {
                distributeByOverlap(ex.startTime, ex.endTime, totalMinutes) { sStart, part ->
                    val slot = slotOf(sStart)
                    slot.markSource(isSamsung)
                    if (isSamsung) {
                        slot.samsungMinutes = maxOf(slot.samsungMinutes, part)
                    } else {
                        slot.otherMinutes += part
                    }
                }
            }
        }

        return slots.values
            .sortedBy { it.start }
            .map { m ->
                val mergedSteps = if (m.samsungSteps > 0L) m.samsungSteps else m.otherSteps
                val mergedDist = if (m.samsungDistance > 0.0) m.samsungDistance else m.otherDistance
                val mergedCal = if (m.samsungCalories > 0.0) m.samsungCalories else m.otherCalories
                val mergedMin = if (m.samsungMinutes > 0.0) m.samsungMinutes else m.otherMinutes

                Slot30MinMetric(
                    slotStart = m.start,
                    label = formatter.format(m.start),
                    steps = mergedSteps,
                    distanceMeters = mergedDist,
                    activeCaloriesKcal = mergedCal,
                    activeMinutes = mergedMin,
                    hasSamsungHealth = m.hasSamsung,
                    hasOtherSource = m.hasOther
                )
            }
    }

    private fun distributeByOverlap(
        recordStart: Instant,
        recordEnd: Instant,
        totalValue: Double,
        onSlice: (sliceStart: Instant, sliceValue: Double) -> Unit
    ) {
        val sMs = recordStart.toEpochMilli()
        val eMs = recordEnd.toEpochMilli()
        if (eMs <= sMs) {
            onSlice(recordStart, totalValue)
            return
        }
        val duration = (eMs - sMs).toDouble()
        var cursor = (sMs / slotMillis) * slotMillis
        while (cursor < eMs) {
            val next = cursor + slotMillis
            val overlapStart = maxOf(sMs, cursor)
            val overlapEnd = minOf(eMs, next)
            if (overlapEnd > overlapStart) {
                val ratio = (overlapEnd - overlapStart) / duration
                onSlice(Instant.ofEpochMilli(cursor), totalValue * ratio)
            }
            cursor = next
        }
    }

    private class MutableSlot(val start: Instant) {
        var hasSamsung = false
        var hasOther = false
        var samsungSteps = 0L
        var otherSteps = 0L
        var samsungDistance = 0.0
        var otherDistance = 0.0
        var samsungCalories = 0.0
        var otherCalories = 0.0
        var samsungMinutes = 0.0
        var otherMinutes = 0.0

        fun markSource(isSamsung: Boolean) {
            if (isSamsung) hasSamsung = true else hasOther = true
        }
    }
}
