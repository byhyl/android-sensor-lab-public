package com.sensorlab.android.core.model

import com.sensorlab.android.core.util.Csv

/**
 * One immutable record as produced by a provider and consumed by the session writer.
 *
 * Records are byte-serialised lazily by the writer thread; producers only allocate plain data
 * objects, never keep references to framework buffers.
 */
interface LabRecord {
    /** Session wide monotonically increasing sequence number (shared by every modality). */
    val seq: Long
    val modality: Modality
    /** Stable channel identifier, e.g. `accel_uncal`, `image`. */
    val channelKey: String
    /** Timestamp exactly as reported by the data source, in [clockDomain]. Never synthesised. */
    val timestampNanos: Long
    val clockDomain: ClockDomain
    /** CLOCK_BOOTTIME nanoseconds at the moment the callback was entered by the app. */
    val receiveNanos: Long
    /** `receiveNanos - sessionStartElapsedRealtimeNanos`. */
    val sessionElapsedNanos: Long
    /** Path relative to the session root, POSIX separators. */
    val relPath: String
    fun csvHeader(): String
    fun csvRow(): String
}

/** Allocates session wide sequence numbers. Thread safe. */
class Sequencer {
    private val counter = java.util.concurrent.atomic.AtomicLong(0L)
    fun next(): Long = counter.incrementAndGet()
    fun current(): Long = counter.get()
}

/**
 * Immutable context handed to every provider before it starts producing records.
 * It carries the session identity, the session start monotonic stamp and the shared sequencer.
 */
data class RecordingContext(
    val sessionId: String,
    val sessionStartElapsedRealtimeNanos: Long,
    val sequencer: Sequencer,
) {
    fun receiveNanosNow(): Long = android.os.SystemClock.elapsedRealtimeNanos()
    fun elapsedNanos(receiveNanos: Long): Long = receiveNanos - sessionStartElapsedRealtimeNanos
}

/** A raw IMU/environment sample. Values and bias arrays are copied out of the framework callback. */
data class SensorSample(
    override val seq: Long,
    override val channelKey: String,
    override val modality: Modality,
    val sensorType: Int,
    val typeName: String,
    val sensorName: String,
    override val timestampNanos: Long,
    override val clockDomain: ClockDomain,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    /**
     * Raw measurement: the first (and for all calibrated sensors only) values of SensorEvent.values.
     * For *_UNCALIBRATED sensors this holds the three "uncalibrated" axes (values[0..2]); the
     * framework bias estimate is stored separately in [biasEstimate] (values[3..5]).
     * Rotation vectors keep their original 4 (x,y,z,w) or 5 (with accuracy) components.
     */
    val values: DoubleArray,
    /**
     * Bias estimate reported by the framework for *_UNCALIBRATED sensors (values[3..5]),
     * null otherwise. This is NOT the chip ADC raw output.
     */
    val biasEstimate: DoubleArray? = null,
    val accuracy: Int = 0,
    val flags: Int = 0,
) : LabRecord {
    override val relPath: String get() = "${modality.dir}/${channelKey}.csv"

    private val valueCount = values.size

    override fun csvHeader(): String {
        val cols = ArrayList<String>(8 + valueCount + (biasEstimate?.size ?: 0))
        cols += listOf("seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos", "accuracy")
        for (i in 0 until valueCount) cols += "v$i"
        biasEstimate?.let { for (i in it.indices) cols += "b$i" }
        cols += "flags"
        return Csv.header(*cols.toTypedArray())
    }

    override fun csvRow(): String {
        val cols = ArrayList<String>(8 + valueCount + (biasEstimate?.size ?: 0))
        cols += seq.toString()
        cols += timestampNanos.toString()
        cols += receiveNanos.toString()
        cols += sessionElapsedNanos.toString()
        cols += accuracy.toString()
        for (v in values) cols += Csv.double(v)
        biasEstimate?.forEach { cols += Csv.double(it) }
        cols += flags.toString()
        return Csv.row(cols)
    }

    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

/** Flat GNSS location fix. Preserves every optional field with explicit availability flags. */
data class GnssLocationRecord(
    override val seq: Long,
    override val timestampNanos: Long,
    override val clockDomain: ClockDomain,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    val provider: String,
    val utcTimeMillis: Long,
    val elapsedRealtimeNanosNative: Long,
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val altitudeEllipsoidM: Double,
    val hasAltitude: Boolean,
    val mslAltitudeM: Double?,
    val hasMslAltitude: Boolean,
    val mslAltitudeAccuracyM: Float?,
    val speedMps: Double,
    val hasSpeed: Boolean,
    val bearingDeg: Double,
    val hasBearing: Boolean,
    val bearingAccuracyDeg: Float?,
    val hasBearingAccuracy: Boolean,
    val horizontalAccuracyM: Double,
    val hasHorizontalAccuracy: Boolean,
    val verticalAccuracyM: Double?,
    val hasVerticalAccuracy: Boolean,
    val speedAccuracyMps: Float?,
    val hasSpeedAccuracy: Boolean,
    val isMock: Boolean,
    val satelliteCount: Int,
    val satellitesUsedInFix: Int,
    val ttffMillis: Int?,
) : LabRecord {
    override val modality: Modality get() = Modality.GNSS
    override val channelKey: String get() = "location"
    override val relPath: String get() = "gnss/locations.csv"

    override fun csvHeader(): String = Csv.header(
        "seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos",
        "provider", "utc_time_millis", "elapsed_realtime_nanos_native",
        "latitude_deg", "longitude_deg", "altitude_ellipsoid_m", "has_altitude",
        "msl_altitude_m", "has_msl_altitude", "msl_altitude_accuracy_m",
        "speed_mps", "has_speed", "bearing_deg", "has_bearing",
        "bearing_accuracy_deg", "has_bearing_accuracy",
        "accuracy_horizontal_m", "has_horizontal_accuracy",
        "accuracy_vertical_m", "has_vertical_accuracy",
        "speed_accuracy_mps", "has_speed_accuracy",
        "is_mock", "satellite_count", "satellites_used_in_fix", "ttff_millis",
    )

    override fun csvRow(): String = Csv.row(listOf(
        seq.toString(), timestampNanos.toString(), receiveNanos.toString(), sessionElapsedNanos.toString(),
        provider, utcTimeMillis.toString(), elapsedRealtimeNanosNative.toString(),
        Csv.double(latitudeDeg), Csv.double(longitudeDeg), Csv.double(altitudeEllipsoidM), hasAltitude.toString(),
        Csv.doubleOrEmpty(mslAltitudeM), hasMslAltitude.toString(), Csv.doubleOrEmpty(mslAltitudeAccuracyM?.toDouble()),
        Csv.double(speedMps), hasSpeed.toString(), Csv.double(bearingDeg), hasBearing.toString(),
        Csv.doubleOrEmpty(bearingAccuracyDeg?.toDouble()), hasBearingAccuracy.toString(),
        Csv.double(horizontalAccuracyM), hasHorizontalAccuracy.toString(),
        Csv.doubleOrEmpty(verticalAccuracyM), hasVerticalAccuracy.toString(),
        Csv.doubleOrEmpty(speedAccuracyMps?.toDouble()), hasSpeedAccuracy.toString(),
        isMock.toString(), satelliteCount.toString(), satellitesUsedInFix.toString(), Csv.long(ttffMillis?.toLong()),
    ))
}

/** One GNSS satellite as reported by GnssStatus. Rows are emitted for visible and used satellites. */
data class GnssSatelliteRecord(
    override val seq: Long,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    val statusUpdateSeq: Long,
    /** elapsedRealtimeNanos at the GnssStatus callback (CLOCK_BOOTTIME). */
    val statusElapsedRealtimeNanos: Long,
    val constellationType: Int,
    val constellationName: String,
    val svid: Int,
    val cn0DbHz: Float,
    val elevationDeg: Float,
    val elevationAvailable: Boolean,
    val azimuthDeg: Float,
    val azimuthAvailable: Boolean,
    val carrierFrequencyHz: Float,
    val carrierFrequencyAvailable: Boolean,
    val usedInFix: Boolean,
    val hasEphemeris: Boolean,
    val hasAlmanac: Boolean,
    val basebandCn0DbHz: Float?,
    val hasBasebandCn0: Boolean,
) : LabRecord {
    override val modality: Modality get() = Modality.GNSS
    override val channelKey: String get() = "satellite"
    override val timestampNanos: Long get() = statusElapsedRealtimeNanos
    override val clockDomain: ClockDomain get() = ClockDomain.BOOTTIME
    override val relPath: String get() = "gnss/satellites.csv"

    override fun csvHeader(): String = Csv.header(
        "seq", "status_update_seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos",
        "constellation_type", "constellation_name", "svid", "cn0_dbhz",
        "elevation_deg", "elevation_available", "azimuth_deg", "azimuth_available",
        "carrier_frequency_hz", "carrier_frequency_available",
        "used_in_fix", "has_ephemeris", "has_almanac", "baseband_cn0_dbhz", "has_baseband_cn0",
    )

    override fun csvRow(): String = Csv.row(listOf(
        seq.toString(), statusUpdateSeq.toString(), statusElapsedRealtimeNanos.toString(),
        receiveNanos.toString(), sessionElapsedNanos.toString(),
        constellationType.toString(), constellationName, svid.toString(), Csv.double(cn0DbHz.toDouble()),
        Csv.double(elevationDeg.toDouble()), elevationAvailable.toString(),
        Csv.double(azimuthDeg.toDouble()), azimuthAvailable.toString(),
        Csv.double(carrierFrequencyHz.toDouble()), carrierFrequencyAvailable.toString(),
        usedInFix.toString(), hasEphemeris.toString(), hasAlmanac.toString(),
        Csv.doubleOrEmpty(basebandCn0DbHz?.toDouble()), hasBasebandCn0.toString(),
    ))
}

/** GNSS clock snapshot (GnssClock). All fields are raw; derived values are documented in DATA_FORMAT. */
data class GnssClockRecord(
    override val seq: Long,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    val hardwareClockDiscontinuityCount: Int,
    val hasLeapSecond: Boolean,
    val leapSecond: Int,
    val timeNanos: Long,
    val hasTimeUncertaintyNanos: Boolean,
    val timeUncertaintyNanos: Double,
    val fullBiasNanos: Long,
    val hasBiasNanos: Boolean,
    val biasNanos: Double,
    val hasBiasUncertaintyNanos: Boolean,
    val biasUncertaintyNanos: Double,
    val hasDriftNanosPerSecond: Boolean,
    val driftNanosPerSecond: Double,
    val hasDriftUncertaintyNanosPerSecond: Boolean,
    val driftUncertaintyNanosPerSecond: Double,
    val referenceCarrierFrequencyHz: Float,
    val hasReferenceCarrierFrequencyHz: Boolean,
) : LabRecord {
    override val modality: Modality get() = Modality.GNSS
    override val channelKey: String get() = "clock"
    override val timestampNanos: Long get() = receiveNanos
    override val clockDomain: ClockDomain get() = ClockDomain.GNSS
    override val relPath: String get() = "gnss/clock.csv"

    override fun csvHeader(): String = Csv.header(
        "seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos",
        "hardware_clock_discontinuity_count", "has_leap_second", "leap_second",
        "time_nanos", "has_time_uncertainty_nanos", "time_uncertainty_nanos",
        "full_bias_nanos", "has_bias_nanos", "bias_nanos", "has_bias_uncertainty_nanos",
        "bias_uncertainty_nanos", "has_drift_nanos_per_second", "drift_nanos_per_second",
        "has_drift_uncertainty_nanos_per_second", "drift_uncertainty_nanos_per_second",
        "reference_carrier_frequency_hz", "has_reference_carrier_frequency_hz",
    )

    override fun csvRow(): String = Csv.row(listOf(
        seq.toString(), receiveNanos.toString(), receiveNanos.toString(), sessionElapsedNanos.toString(),
        hardwareClockDiscontinuityCount.toString(), hasLeapSecond.toString(), leapSecond.toString(),
        timeNanos.toString(), hasTimeUncertaintyNanos.toString(), Csv.double(timeUncertaintyNanos),
        fullBiasNanos.toString(), hasBiasNanos.toString(), Csv.double(biasNanos),
        hasBiasUncertaintyNanos.toString(), Csv.double(biasUncertaintyNanos),
        hasDriftNanosPerSecond.toString(), Csv.double(driftNanosPerSecond),
        hasDriftUncertaintyNanosPerSecond.toString(), Csv.double(driftUncertaintyNanosPerSecond),
        Csv.double(referenceCarrierFrequencyHz.toDouble()), hasReferenceCarrierFrequencyHz.toString(),
    ))
}

/**
 * Per satellite GNSS measurement. Optional fields keep their availability flags so that an absent
 * value can never be mistaken for a measured zero.
 */
data class GnssMeasurementRecord(
    override val seq: Long,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    val measurementSeq: Long,
    val svid: Int,
    val constellationType: Int,
    val constellationName: String,
    val timeOffsetNanos: Double,
    val state: Int,
    val receivedSvTimeNanos: Long,
    val receivedSvTimeUncertaintyNanos: Long,
    val cn0DbHz: Double,
    val pseudorangeRateMetersPerSecond: Double,
    val pseudorangeRateUncertaintyMetersPerSecond: Double,
    val accumulatedDeltaRangeState: Int,
    val hasAccumulatedDeltaRangeMeters: Boolean,
    val accumulatedDeltaRangeMeters: Double,
    val hasAccumulatedDeltaRangeUncertaintyMeters: Boolean,
    val accumulatedDeltaRangeUncertaintyMeters: Double,
    val hasCarrierFrequencyHz: Boolean,
    val carrierFrequencyHz: Float,
    val hasCarrierPhase: Boolean,
    val carrierPhase: Double,
    val hasCarrierPhaseUncertainty: Boolean,
    val carrierPhaseUncertainty: Double,
    val multipathIndicator: Int,
    val hasSnrInDb: Boolean,
    val snrInDb: Double,
    val hasAutomaticGainControlLevelDb: Boolean,
    val automaticGainControlLevelDb: Double,
    val hasBasebandCn0DbHz: Boolean,
    val basebandCn0DbHz: Double,
    val hasFullInterSignalBiasNanos: Boolean,
    val fullInterSignalBiasNanos: Double,
    val hasFullInterSignalBiasUncertaintyNanos: Boolean,
    val fullInterSignalBiasUncertaintyNanos: Double,
    val hasSatelliteInterSignalBiasNanos: Boolean,
    val satelliteInterSignalBiasNanos: Double,
    val hasSatelliteInterSignalBiasUncertaintyNanos: Boolean,
    val satelliteInterSignalBiasUncertaintyNanos: Double,
    val hasCodeType: Boolean,
    val codeType: String,
    val hasConstellationForMeasurement: Boolean,
    val constellationForMeasurementName: String,
    /** STATE_* bits; independent copy so raw state is never lost. */
    val stateBitsValid: Boolean,
    val stateBitsTowKnown: Boolean,
    val stateBitsTowDecoded: Boolean,
    val stateBitsTowKnownFromFullBias: Boolean,
    val stateBitsMsbUnknown: Boolean,
    val stateBitsSubFrameKnown: Boolean,
    val stateBitsEphemerisKnown: Boolean,
    val stateBitsAlmanacKnown: Boolean,
    val stateBitsCodeLock: Boolean,
    val stateBitsBitSync: Boolean,
    val stateBitsSubFrameSync: Boolean,
    val stateBitsTowSync: Boolean,
    /** ADR state bits. */
    val adrStateValid: Boolean,
    val adrStateReset: Boolean,
    val adrStateCycleSlip: Boolean,
    val adrStateHalfCycleAmbiguity: Boolean,
    val adrStateMultipath: Boolean,
    /** Derived pseudorange in metres, NaN when the required fields are not usable. */
    val pseudorangeMeters: Double,
    val pseudorangeValid: Boolean,
    val pseudorangeNote: String,
) : LabRecord {
    override val modality: Modality get() = Modality.GNSS
    override val channelKey: String get() = "measurement"
    override val timestampNanos: Long get() = receiveNanos
    override val clockDomain: ClockDomain get() = ClockDomain.GNSS
    override val relPath: String get() = "gnss/measurements.csv"

    override fun csvHeader(): String = Csv.header(
        "seq", "measurement_seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos",
        "svid", "constellation_type", "constellation_name", "time_offset_nanos", "state",
        "received_sv_time_nanos", "received_sv_time_uncertainty_nanos", "cn0_dbhz",
        "pseudorange_rate_mps", "pseudorange_rate_uncertainty_mps",
        "accumulated_delta_range_state", "has_adr", "adr_meters", "has_adr_uncertainty", "adr_uncertainty_meters",
        "has_carrier_frequency", "carrier_frequency_hz", "has_carrier_phase", "carrier_phase_cycles",
        "has_carrier_phase_uncertainty", "carrier_phase_uncertainty_cycles", "multipath_indicator",
        "has_snr", "snr_db", "has_agc", "agc_level_db", "has_baseband_cn0", "baseband_cn0_dbhz",
        "has_full_inter_signal_bias", "full_inter_signal_bias_nanos",
        "has_full_inter_signal_bias_uncertainty", "full_inter_signal_bias_uncertainty_nanos",
        "has_satellite_inter_signal_bias", "satellite_inter_signal_bias_nanos",
        "has_satellite_inter_signal_bias_uncertainty", "satellite_inter_signal_bias_uncertainty_nanos",
        "has_code_type", "code_type", "has_constellation_for_measurement", "constellation_for_measurement_name",
        "state_valid", "state_tow_known", "state_tow_decoded", "state_tow_known_from_full_bias",
        "state_msb_unknown", "state_subframe_known", "state_ephemeris_known", "state_almanac_known",
        "state_code_lock", "state_bit_sync", "state_subframe_sync", "state_tow_sync",
        "adr_valid", "adr_reset", "adr_cycle_slip", "adr_half_cycle_ambiguity", "adr_multipath",
        "pseudorange_meters", "pseudorange_valid", "pseudorange_note",
    )

    override fun csvRow(): String = Csv.row(listOf(
        seq.toString(), measurementSeq.toString(), receiveNanos.toString(), receiveNanos.toString(),
        sessionElapsedNanos.toString(), svid.toString(), constellationType.toString(), constellationName,
        Csv.double(timeOffsetNanos), state.toString(), receivedSvTimeNanos.toString(),
        receivedSvTimeUncertaintyNanos.toString(), Csv.double(cn0DbHz),
        Csv.double(pseudorangeRateMetersPerSecond), Csv.double(pseudorangeRateUncertaintyMetersPerSecond),
        accumulatedDeltaRangeState.toString(), hasAccumulatedDeltaRangeMeters.toString(),
        Csv.double(accumulatedDeltaRangeMeters), hasAccumulatedDeltaRangeUncertaintyMeters.toString(),
        Csv.double(accumulatedDeltaRangeUncertaintyMeters),
        hasCarrierFrequencyHz.toString(), Csv.double(carrierFrequencyHz.toDouble()),
        hasCarrierPhase.toString(), Csv.double(carrierPhase),
        hasCarrierPhaseUncertainty.toString(), Csv.double(carrierPhaseUncertainty),
        multipathIndicator.toString(), hasSnrInDb.toString(), Csv.double(snrInDb),
        hasAutomaticGainControlLevelDb.toString(), Csv.double(automaticGainControlLevelDb),
        hasBasebandCn0DbHz.toString(), Csv.double(basebandCn0DbHz),
        hasFullInterSignalBiasNanos.toString(), Csv.double(fullInterSignalBiasNanos),
        hasFullInterSignalBiasUncertaintyNanos.toString(), Csv.double(fullInterSignalBiasUncertaintyNanos),
        hasSatelliteInterSignalBiasNanos.toString(), Csv.double(satelliteInterSignalBiasNanos),
        hasSatelliteInterSignalBiasUncertaintyNanos.toString(), Csv.double(satelliteInterSignalBiasUncertaintyNanos),
        hasCodeType.toString(), codeType,
        hasConstellationForMeasurement.toString(), constellationForMeasurementName,
        stateBitsValid.toString(), stateBitsTowKnown.toString(), stateBitsTowDecoded.toString(),
        stateBitsTowKnownFromFullBias.toString(), stateBitsMsbUnknown.toString(),
        stateBitsSubFrameKnown.toString(), stateBitsEphemerisKnown.toString(), stateBitsAlmanacKnown.toString(),
        stateBitsCodeLock.toString(), stateBitsBitSync.toString(), stateBitsSubFrameSync.toString(),
        stateBitsTowSync.toString(),
        adrStateValid.toString(), adrStateReset.toString(), adrStateCycleSlip.toString(),
        adrStateHalfCycleAmbiguity.toString(), adrStateMultipath.toString(),
        Csv.double(pseudorangeMeters), pseudorangeValid.toString(), pseudorangeNote,
    ))
}

/** Raw NMEA sentence with the UTC millis reported by the framework callback. */
data class GnssNmeaRecord(
    override val seq: Long,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    val utcTimeMillis: Long,
    val sentence: String,
) : LabRecord {
    override val modality: Modality get() = Modality.GNSS
    override val channelKey: String get() = "nmea"
    override val timestampNanos: Long get() = utcTimeMillis * 1_000_000L
    override val clockDomain: ClockDomain get() = ClockDomain.UTC
    override val relPath: String get() = "gnss/nmea.csv"

    override fun csvHeader(): String = Csv.header(
        "seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos", "utc_time_millis", "sentence",
    )

    /** NMEA sentences can carry a transport CR/LF; the CSV cell must stay single line. */
    private val sanitizedSentence: String = sentence.replace("\r", "").replace("\n", "").trim()

    override fun csvRow(): String = Csv.row(listOf(
        seq.toString(), timestampNanos.toString(), receiveNanos.toString(),
        sessionElapsedNanos.toString(), utcTimeMillis.toString(), sanitizedSentence,
    ))
}

/** Camera frame metadata. The JPEG itself is written next to the CSV under `camera/images/`. */
data class CameraFrameRecord(
    override val seq: Long,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    val cameraId: String,
    val imageTimestampNanos: Long,
    val timestampSource: String,
    val timestampSourceKnown: Boolean,
    val lensFacing: String,
    val hardwareLevel: String,
    val format: String,
    val width: Int,
    val height: Int,
    val fileRelPath: String,
    val fileBytes: Long,
    val captureResultTimestampNanos: Long,
    val captureResultTimestampAvailable: Boolean,
    val captureResultMatched: Boolean,
    val exposureTimeNanos: Long,
    val exposureTimeAvailable: Boolean,
    val sensitivityIso: Int,
    val sensitivityAvailable: Boolean,
    val frameDurationNanos: Long,
    val frameDurationAvailable: Boolean,
    val rollingShutterSkewNanos: Long,
    val rollingShutterSkewAvailable: Boolean,
    val aeState: Int,
    val afState: Int,
    val requestId: Int,
) : LabRecord {
    override val modality: Modality get() = Modality.CAMERA
    override val channelKey: String get() = "image"
    override val timestampNanos: Long get() = imageTimestampNanos
    override val clockDomain: ClockDomain get() = ClockDomain.CAMERA
    override val relPath: String get() = "camera/frames.csv"

    override fun csvHeader(): String = Csv.header(
        "seq", "receive_nanos", "session_elapsed_nanos", "camera_id",
        "image_timestamp_ns", "timestamp_source", "timestamp_source_known", "lens_facing", "hardware_level",
        "format", "width", "height", "file_rel_path", "file_bytes",
        "capture_result_timestamp_ns", "capture_result_timestamp_available", "capture_result_matched",
        "exposure_time_ns", "exposure_time_available", "sensitivity_iso", "sensitivity_available",
        "frame_duration_ns", "frame_duration_available", "rolling_shutter_skew_ns", "rolling_shutter_skew_available",
        "ae_state", "af_state", "request_id",
    )

    override fun csvRow(): String = Csv.row(listOf(
        seq.toString(), receiveNanos.toString(), sessionElapsedNanos.toString(), cameraId,
        imageTimestampNanos.toString(), timestampSource, timestampSourceKnown.toString(),
        lensFacing, hardwareLevel, format, width.toString(), height.toString(), fileRelPath, fileBytes.toString(),
        captureResultTimestampNanos.toString(), captureResultTimestampAvailable.toString(),
        captureResultMatched.toString(), exposureTimeNanos.toString(), exposureTimeAvailable.toString(),
        sensitivityIso.toString(), sensitivityAvailable.toString(), frameDurationNanos.toString(),
        frameDurationAvailable.toString(), rollingShutterSkewNanos.toString(),
        rollingShutterSkewAvailable.toString(), aeState.toString(), afState.toString(), requestId.toString(),
    ))
}

/** An integrity / lifecycle event. Never used for bulk data. */
data class EventRecord(
    override val seq: Long,
    override val receiveNanos: Long,
    override val sessionElapsedNanos: Long,
    val severity: EventSeverity,
    val code: String,
    val detail: String,
) : LabRecord {
    override val modality: Modality get() = Modality.SYSTEM
    override val channelKey: String get() = "event"
    override val timestampNanos: Long get() = receiveNanos
    override val clockDomain: ClockDomain get() = ClockDomain.BOOTTIME
    override val relPath: String get() = "system/events.csv"

    override fun csvHeader(): String = Csv.header(
        "seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos", "severity", "code", "detail",
    )

    override fun csvRow(): String = Csv.row(listOf(
        seq.toString(), receiveNanos.toString(), receiveNanos.toString(),
        sessionElapsedNanos.toString(), severity.id, code, detail,
    ))
}
