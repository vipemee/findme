package io.github.vipemee.hopmap.location

/**
 * Movement state machine (ADR 10, revised): three coarse states — STOPPED, WALKING, VEHICLE —
 * driving the adaptive sampling interval. The state is PERSISTED (SecureStore) so the foreground
 * loop and the daemon (app closed) share the same classification.
 *
 * Asymmetric hysteresis (the traffic-jam case):
 * - UPGRADE (stopped→walking→vehicle) is FAST: the candidate state must hold for
 *   [upgradeConfirmMs] (short burst of fixes, user setting).
 * - DOWNGRADE (vehicle→walking→stopped) is SLOW: the lower candidate must hold for
 *   [downgradeAfterMs] (user setting), so a red light or a 30 s crawl in a jam does not
 *   reclassify the device.
 *
 * Evidence per evaluation: last GPS speed + accelerometer "moving" flag. A speed older than
 * [speedMaxAgeMs] (user setting) is ignored (network fixes carry no speed: the last speed must
 * not pin a stale class). When a FRESH speed is available it is authoritative about ground
 * motion: below the walking threshold the candidate is STOPPED even if the accelerometer
 * reports micro-vibrations (a phone held in a still hand reads speed=0 but "moving").
 * The accelerometer is only used when no fresh speed exists.
 *
 * All thresholds are user settings passed by the caller (AGENTS.md rule: never hardcoded).
 */
enum class MovementState(val label: String) {
    STOPPED("stopped"),
    WALKING("walking"),
    VEHICLE("vehicle");

    companion object {
        fun fromLabel(label: String?): MovementState = when (label) {
            STOPPED.label -> STOPPED
            VEHICLE.label -> VEHICLE
            else -> WALKING
        }
    }
}

class MovementStateMachine(
    var state: MovementState = MovementState.WALKING,
    var candidate: MovementState? = null,
    var candidateSinceMs: Long = 0L,
    /** F2-4: time of the last fresh fix whose speed was at vehicle level (0 = never). */
    var lastVehicleSpeedAtMs: Long = 0L,
) {

    /**
     * Feeds one observation and returns the (possibly updated) state.
     *
     * @param moving       accelerometer says the device is moving right now
     * @param speedMps     last GPS speed, null when unknown
     * @param speedAgeMs   age of the speed sample (now - speed timestamp)
     * @param nowMs        current time
     * @param vehicleSpeedMps / walkingSpeedMps / speedMaxAgeMs / upgradeConfirmMs / downgradeAfterMs
     *                     user settings
     */
    fun evaluate(
        moving: Boolean,
        speedMps: Float?,
        speedAgeMs: Long,
        nowMs: Long,
        vehicleSpeedMps: Float,
        walkingSpeedMps: Float,
        speedMaxAgeMs: Long,
        upgradeConfirmMs: Long,
        downgradeAfterMs: Long,
        stepsDelta: Long? = null,
        vehicleHoldMs: Long = 0L,
        impliedSpeedMps: Float? = null,
        impliedPairs: Int = 0,
        gapSpeedMps: Float? = null,
        impliedMinPairs: Int = 3,
    ): MovementState {
        val speed = if (speedMps != null && speedMps >= 0f && speedAgeMs <= speedMaxAgeMs) speedMps else null
        if (speed != null && speed >= vehicleSpeedMps) lastVehicleSpeedAtMs = nowMs
        // F11: average speed over a gap (GPS lost, then a good fix again) at vehicle level: the
        // ride is already sustained, so the upgrade is immediate. It never downgrades.
        if (gapSpeedMps != null && gapSpeedMps >= vehicleSpeedMps) {
            lastVehicleSpeedAtMs = nowMs
            if (state != MovementState.VEHICLE) {
                state = MovementState.VEHICLE
                candidate = null
                candidateSinceMs = 0L
                return state
            }
        }
        // F11: speed between successive good fixes. Trusted only with enough pairs.
        val implied = if (impliedSpeedMps != null && impliedPairs >= impliedMinPairs) impliedSpeedMps else null
        if (speed == null && implied != null && implied >= vehicleSpeedMps) lastVehicleSpeedAtMs = nowMs
        // F2-4: GPS lost right after vehicle-speed fixes (train, tunnel): a missing speed is
        // "unknown", not "slow". Keep the vehicle evidence for vehicleHoldMs; otherwise the
        // accelerometer says "walking" and resets the pending upgrade at every cycle.
        val vehicleHeld = speed == null && vehicleHoldMs > 0 && lastVehicleSpeedAtMs > 0 &&
            nowMs - lastVehicleSpeedAtMs in 0..vehicleHoldMs
        val cand = when {
            vehicleHeld -> MovementState.VEHICLE
            speed != null && speed >= vehicleSpeedMps -> MovementState.VEHICLE
            // F11 cross-check: a GPS speed reading that the fixes do not confirm (jitter) is noise.
            speed != null && speed >= walkingSpeedMps && implied != null && implied < walkingSpeedMps -> MovementState.STOPPED
            speed != null && speed >= walkingSpeedMps -> MovementState.WALKING
            // ...and a zero speed while the fixes clearly travel is a stale reading.
            speed != null && implied != null && implied >= vehicleSpeedMps -> MovementState.VEHICLE
            // Fresh GPS speed below the walking threshold = not moving over ground;
            // the accelerometer cannot veto it (micro-vibrations of a still phone).
            speed != null -> MovementState.STOPPED
            // F11: no fresh speed (network fix, GPS lost): the speed between good fixes is upgrade evidence.
            implied != null && implied >= vehicleSpeedMps -> MovementState.VEHICLE
            implied != null && implied >= walkingSpeedMps -> MovementState.WALKING
            // Fixes that do not move (inside their accuracy circles): the accelerometer alone
            // (a hand, a pocket) does not make a walk; the step counter still does.
            implied != null && !(stepsDelta != null && stepsDelta > 0) -> MovementState.STOPPED
            // No fresh speed (coarse network fix, stale sample): hardware step counter first
            // (free read at each cycle; 0 steps in a car corroborates "not walking"),
            // then the accelerometer.
            stepsDelta != null && stepsDelta > 0 -> MovementState.WALKING
            moving -> MovementState.WALKING
            else -> MovementState.STOPPED
        }
        if (cand == state) {
            candidate = null
            candidateSinceMs = 0L
            return state
        }
        if (candidate != cand) {
            candidate = cand
            candidateSinceMs = nowMs
        }
        // Asymmetric confirmation time: fast up, slow down.
        val required = if (cand.ordinal > state.ordinal) upgradeConfirmMs else downgradeAfterMs
        if (nowMs - candidateSinceMs >= required) {
            state = cand
            candidate = null
            candidateSinceMs = 0L
        }
        return state
    }
}
