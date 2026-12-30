package com.sensorlab.android.recorder

import com.sensorlab.android.core.model.LabRecord
import com.sensorlab.android.core.model.Modality
import com.sensorlab.android.core.model.RecordingContext

/** Result of asking one provider to begin pushing records into a session. */
data class SourceStartResult(
    val started: Boolean,
    val message: String? = null,
    val activeChannels: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
)

data class SourceStopResult(
    val stopped: Boolean,
    val message: String? = null,
    val notes: List<String> = emptyList(),
)

/**
 * A provider that can feed one modality into the session writer.
 *
 * Implementations own their framework plumbing (SensorManager / LocationManager / Camera2) and must:
 *  - never block the writer thread,
 *  - fully copy callback payloads before handing them to [sink],
 *  - report an explicit error instead of silently producing no data.
 */
interface RecordingSource {
    val modality: Modality

    /** Human readable description shown in the recording UI. */
    val displayName: String

    fun start(
        context: RecordingContext,
        sink: (LabRecord) -> Unit,
        eventSink: (severity: String, code: String, detail: String) -> Unit,
    ): SourceStartResult

    fun stop(): SourceStopResult
}
