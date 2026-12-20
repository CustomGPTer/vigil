// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.settings

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import uk.jj.vigil.core.ArmWindow
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.DeterrentAction
import uk.jj.vigil.core.EventType
import uk.jj.vigil.core.Modes
import uk.jj.vigil.core.Placement

/**
 * Everything about one camera. The same screen is used on the camera phone itself and on a viewer
 * phone changing a camera from a distance; [onChange] decides where the change goes.
 */
@Composable
fun CameraSettingsScreen(
    config: CameraConfig,
    onChange: (CameraConfig) -> Unit,
    still: Bitmap?,
    onBack: () -> Unit,
    /** Shown above the sections, for example "Changes reach the camera within a few seconds". */
    notice: String? = null,
    /** Saves or sends a newly recorded warning; returns true once done. Null hides the feature. */
    onVoiceRecorded: (suspend (java.io.File) -> Boolean)? = null,
) {
    var recordingVoice by remember { mutableStateOf(false) }
    if (recordingVoice && onVoiceRecorded != null) {
        VoiceRecorderDialog(
            onUse = { file -> onVoiceRecorded(file).also { sent -> if (sent) onChange(config.copy(ownVoice = true)) } },
            onDismiss = { recordingVoice = false },
        )
    }
    var editingAreas by remember { mutableStateOf(false) }
    if (editingAreas) {
        AreaEditor(config = config, still = still, onChange = onChange, onBack = { editingAreas = false })
        return
    }

    SettingsScaffold(title = config.name, onBack = onBack) {
        if (notice != null) {
            Text(notice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 6.dp))
        }

        SettingsSection("Camera") {
            TextRow("Name", config.name, onChange = { onChange(config.copy(name = it)) })
            RowDivider()
            ChoiceRow(
                "What is it for?", Placement.entries.map { it to it.label }, config.placement,
                onChange = { if (it != config.placement) onChange(config.withPlacement(it)) },
                subtitle = Modes.summary(config.placement) + " Choosing one resets detection and alert choices to suit; anything you have drawn is kept.",
            )
        }

        SettingsSection("What to detect", note = "Everything is recognised on the camera phone. Nothing is sent away to be analysed.") {
            SliderRow("Sensitivity", config.sensitivity, 1..100, { onChange(config.copy(sensitivity = it)) }, low = "Big movement only", high = "Slightest movement")
            RowDivider()
            SwitchRow(
                "Any movement", config.anyMovement, { onChange(config.copy(anyMovement = it)) },
                subtitle = "Off means only the things ticked below make a clip.",
            )
            RowDivider()
            CheckRow("People", config.detectPerson, { onChange(config.copy(detectPerson = it)) })
            CheckRow("Pets and animals", config.detectPet, { onChange(config.copy(detectPet = it)) })
            CheckRow("Vehicles", config.detectVehicle, { onChange(config.copy(detectVehicle = it)) })
        }

        SettingsSection("Sounds to listen for") {
            EventType.defaultSounds.sortedBy { it.ordinal }.forEach { sound ->
                CheckRow(sound.label, sound in config.sounds, { on ->
                    onChange(config.copy(sounds = if (on) config.sounds + sound else config.sounds - sound))
                })
            }
        }

        SettingsSection("Zones, tripwires and privacy masks") {
            ActionRow(
                "Draw on the picture", onClick = { editingAreas = true },
                subtitle = "Watch or ignore areas, add tripwires, and black out anything that must never be recorded.",
                value = areaSummary(config),
            )
        }

        SettingsSection("Behaviour alerts") {
            ChoiceRow(
                "Person lingering", listOf(0 to "Off", 30 to "30 s", 60 to "1 min", 120 to "2 min", 300 to "5 min"),
                config.lingerSeconds, { onChange(config.copy(lingerSeconds = it)) },
                subtitle = "Tell me when someone stays in view this long.",
            )
            RowDivider()
            ChoiceRow(
                "Nobody seen", listOf(0 to "Off", 6 to "6 h", 12 to "12 h", 24 to "24 h"),
                config.absentHours, { onChange(config.copy(absentHours = it)) },
                subtitle = "Tell me when nothing has been seen for this long while armed.",
            )
            RowDivider()
            ChoiceRow(
                "Movement stopped", listOf(0 to "Off", 5 to "5 min", 15 to "15 min", 30 to "30 min"),
                config.stoppedMinutes, { onChange(config.copy(stoppedMinutes = it)) },
                subtitle = "Tell me when steady movement stops for this long.",
            )
        }

        SettingsSection("Arming", note = "The switch on the camera overrides these until the timetable or your location next changes.") {
            SwitchRow("Timetable", config.scheduleEnabled, { onChange(config.copy(scheduleEnabled = it)) }, subtitle = "Arm at set times each week.")
            if (config.scheduleEnabled) {
                RowDivider()
                ScheduleEditor(config.schedule) { onChange(config.copy(schedule = it)) }
            }
            RowDivider()
            SwitchRow(
                "Arm when I am away", config.armWhenAway, { onChange(config.copy(armWhenAway = it)) },
                subtitle = "Arms when your phone leaves home and disarms when it returns. Set your home in the viewer app's settings.",
            )
        }

        SettingsSection("Alerts", note = "Unticked types are still recorded; you are just not told about them.") {
            AlertTypeRows(config, onChange)
        }

        SettingsSection("Recording") {
            SwitchRow(
                "Record sound in clips", config.audioInClips, { onChange(config.copy(audioInClips = it)) },
                subtitle = "Recording conversations is more intrusive than pictures. Leave off outdoors and at work unless you need it.",
            )
            RowDivider()
            SwitchRow("Date and time on the picture", config.timestampOverlay, { onChange(config.copy(timestampOverlay = it)) })
            RowDivider()
            SwitchRow(
                "Daily time-lapse", config.timelapse, { onChange(config.copy(timelapse = it)) },
                subtitle = "One picture a minute, made into a one-minute film of each day.",
            )
            RowDivider()
            ChoiceRow(
                "Keep clips in Drive for", listOf(7 to "7 days", 14 to "14 days", 30 to "30 days", 60 to "60 days", 90 to "90 days"),
                config.retentionDays, { onChange(config.copy(retentionDays = it)) }, subtitle = "Clips you star in Drive are kept.",
            )
            RowDivider()
            ChoiceRow(
                "Largest clip size",
                listOf(50 to "50 MB", 100 to "100 MB", 200 to "200 MB"),
                config.maxClipMb, { onChange(config.copy(maxClipMb = it)) },
                subtitle = "Most clips are far smaller. A long event carries on in a new clip with no gap. " +
                    "Smaller clips reach Drive sooner and open faster on the viewer.",
            )
            RowDivider()
            SwitchRow(
                "Upload on Wi-Fi only", config.uploadWifiOnly, { onChange(config.copy(uploadWifiOnly = it)) },
                subtitle = "Clips wait on the camera phone until it is on Wi-Fi. Alerts are still sent straight away.",
            )
            RowDivider()
            ChoiceRow(
                "Rolling recording on this camera",
                listOf(0 to "Off", 4 to "4 GB", 8 to "8 GB", 16 to "16 GB", 32 to "32 GB", 64 to "64 GB"),
                config.rollingStorageGb, { onChange(config.copy(rollingStorageGb = it)) },
                subtitle = "Non-stop recording kept on the camera phone and never sent to Drive. The oldest is overwritten. " +
                    "Clips of events are saved whether this is on or off.",
            )
        }

        SettingsSection("Privacy", note = "A printable CCTV sign is in the app's main settings.") {
            SwitchRow(
                "Pause when I am home", config.pauseWhenHome, { onChange(config.copy(pauseWhenHome = it)) },
                subtitle = "Nothing is detected or recorded while your phone is at home. Live view still works when you ask for it. Set your home in the viewer app's settings.",
            )
            RowDivider()
            ActionRow(
                "Privacy masks", onClick = { editingAreas = true },
                subtitle = "Black out a neighbour's window or garden so it is never recorded.",
                value = if (config.masks.isEmpty()) "None" else "${config.masks.size}",
            )
        }

        SettingsSection("Night") {
            SwitchRow("Brighten the picture in the dark", config.lowLightBoost, { onChange(config.copy(lowLightBoost = it)) })
            RowDivider()
            SwitchRow(
                "Slow-shutter night mode", config.nightMode, { onChange(config.copy(nightMode = it)) },
                subtitle = "In the dark the camera holds each frame open longer. The picture is brighter and cleaner, but movement blurs and looks less smooth. How much it helps depends on the phone.",
            )
            RowDivider()
            SwitchRow("Torch on when something is detected", config.torchOnDetection, { onChange(config.copy(torchOnDetection = it)) }, subtitle = "Only when it is dark.")
        }

        SettingsSection("Automatic deterrent", note = "At most once every two minutes. You can always use the siren, torch and voice by hand from live view.") {
            SwitchRow("React automatically", config.autoDeterrent, { onChange(config.copy(autoDeterrent = it)) }, subtitle = "Only while armed.")
            if (config.autoDeterrent) {
                RowDivider()
                listOf(EventType.PERSON, EventType.VEHICLE, EventType.PET, EventType.LINE_CROSSED, EventType.GLASS_BREAK).forEach { type ->
                    CheckRow(type.label, type in config.autoDeterrentTypes, { on ->
                        onChange(config.copy(autoDeterrentTypes = if (on) config.autoDeterrentTypes + type else config.autoDeterrentTypes - type))
                    })
                }
                RowDivider()
                ChoiceRow("What to do", DeterrentAction.entries.map { it to it.label }, config.autoDeterrentAction, { onChange(config.copy(autoDeterrentAction = it)) })
                RowDivider()
                SwitchRow("Only when it is dark", config.autoDeterrentNightOnly, { onChange(config.copy(autoDeterrentNightOnly = it)) })
                if (config.autoDeterrentAction == DeterrentAction.VOICE && onVoiceRecorded == null) {
                    RowDivider()
                    TextRow("What the camera says", config.warningText, { onChange(config.copy(warningText = it)) }, maxLength = 160, singleLine = false)
                }
            }
        }

        if (onVoiceRecorded != null) {
            SettingsSection(
                "Spoken warning",
                note = "Played by the automatic deterrent when it is set to a spoken warning, and from live view under Phrases.",
            ) {
                ActionRow(
                    if (config.ownVoice) "Record a new warning" else "Record your own warning",
                    onClick = { recordingVoice = true },
                    subtitle = "In your own voice, up to 12 seconds.",
                )
                if (config.ownVoice) {
                    RowDivider()
                    SwitchRow(
                        "Use my recording", true, { onChange(config.copy(ownVoice = false)) },
                        subtitle = "Switch off to go back to the built-in voice.",
                    )
                } else {
                    RowDivider()
                    TextRow("What the built-in voice says", config.warningText, { onChange(config.copy(warningText = it)) }, maxLength = 160, singleLine = false)
                }
            }
        }

        SettingsSection("Tamper and phone health") {
            SwitchRow("Alert if the camera is moved", config.tamperMoved, { onChange(config.copy(tamperMoved = it)) })
            RowDivider()
            SwitchRow(
                "Alert if the lens is covered", config.tamperCovered, { onChange(config.copy(tamperCovered = it)) },
                subtitle = "A camera cannot tell a covered lens from a light being switched off, so leave this off for a room where the lights go out each night.",
            )
            RowDivider()
            SwitchRow(
                "Alert about the camera phone itself", config.healthAlerts, { onChange(config.copy(healthAlerts = it)) },
                subtitle = "Unplugged, battery low, overheating, storage nearly full.",
            )
        }
    }
}

private fun areaSummary(config: CameraConfig): String {
    val count = config.zones.size + config.tripwires.size + config.masks.size
    return if (count == 0) "None" else "$count drawn"
}

@Composable
private fun AlertTypeRows(config: CameraConfig, onChange: (CameraConfig) -> Unit) {
    val groups = listOf(
        "Seen and heard" to EventType.entries.filter { it.group == EventType.Group.DETECTION },
        "Behaviour" to EventType.entries.filter { it.group == EventType.Group.BEHAVIOUR },
        "Tamper" to EventType.entries.filter { it.group == EventType.Group.TAMPER },
        "Camera phone" to EventType.entries.filter { it.group == EventType.Group.HEALTH },
    )
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Type", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Tell me", Modifier.width(COLUMN), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Even on silent", Modifier.width(COLUMN), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    groups.forEachIndexed { index, (title, types) ->
        if (index > 0) RowDivider()
        Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 18.dp, top = 10.dp, bottom = 2.dp))
        types.forEach { type ->
            val alerts = type in config.alertTypes
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(type.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Box(Modifier.width(COLUMN), contentAlignment = Alignment.Center) {
                    Checkbox(checked = alerts, onCheckedChange = { on ->
                        onChange(config.copy(alertTypes = if (on) config.alertTypes + type else config.alertTypes - type))
                    })
                }
                Box(Modifier.width(COLUMN), contentAlignment = Alignment.Center) {
                    Checkbox(
                        checked = alerts && type in config.criticalTypes, enabled = alerts,
                        onCheckedChange = { on ->
                            onChange(config.copy(criticalTypes = if (on) config.criticalTypes + type else config.criticalTypes - type))
                        },
                    )
                }
            }
        }
    }
}

private val COLUMN = 84.dp

private val DAY_LETTERS = listOf(1 to "Mon", 2 to "Tue", 3 to "Wed", 4 to "Thu", 5 to "Fri", 6 to "Sat", 7 to "Sun")

private fun clock(minute: Int): String = "%02d:%02d".format((minute / 60) % 24, minute % 60)

private fun describe(window: ArmWindow): String {
    val days = when {
        window.days.size == 7 -> "Every day"
        window.days == setOf(1, 2, 3, 4, 5) -> "Weekdays"
        window.days == setOf(6, 7) -> "Weekends"
        else -> DAY_LETTERS.filter { it.first in window.days }.joinToString(", ") { it.second }
    }
    val overnight = if (window.endMinute <= window.startMinute) " (next day)" else ""
    return "$days  ·  ${clock(window.startMinute)} to ${clock(window.endMinute)}$overnight"
}

@Composable
private fun ScheduleEditor(schedule: List<ArmWindow>, onChange: (List<ArmWindow>) -> Unit) {
    var adding by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (schedule.isEmpty()) {
            Text("No armed times yet. The camera stays disarmed until you add one.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        schedule.forEachIndexed { index, window ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(describe(window), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                IconButton(onClick = { onChange(schedule.filterIndexed { i, _ -> i != index }) }) {
                    Icon(Icons.Rounded.Delete, contentDescription = "Remove this time")
                }
            }
        }
        TextButton(onClick = { adding = true }) { Text("Add an armed time") }
    }
    if (adding) {
        WindowDialog(onDismiss = { adding = false }, onAdd = { onChange(schedule + it); adding = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WindowDialog(onDismiss: () -> Unit, onAdd: (ArmWindow) -> Unit) {
    var days by remember { mutableStateOf(setOf(1, 2, 3, 4, 5, 6, 7)) }
    var step by remember { mutableIntStateOf(0) } // 0 days, 1 start, 2 end
    val start = rememberTimePickerState(initialHour = 22, initialMinute = 0, is24Hour = true)
    val end = rememberTimePickerState(initialHour = 6, initialMinute = 0, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(listOf("Which days?", "Arm at", "Disarm at")[step]) },
        text = {
            when (step) {
                0 -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DAY_LETTERS.chunked(4).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { (day, label) ->
                                FilterChip(selected = day in days, onClick = { days = if (day in days) days - day else days + day }, label = { Text(label) })
                            }
                        }
                    }
                    Text("A time that ends before it starts runs into the next morning.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                1 -> TimePicker(state = start)
                else -> TimePicker(state = end)
            }
        },
        confirmButton = {
            TextButton(enabled = days.isNotEmpty(), onClick = {
                if (step < 2) step++ else onAdd(ArmWindow(days, start.hour * 60 + start.minute, end.hour * 60 + end.minute))
            }) { Text(if (step < 2) "Next" else "Add") }
        },
        dismissButton = { TextButton(onClick = { if (step == 0) onDismiss() else step-- }) { Text(if (step == 0) "Cancel" else "Back") } },
    )
}
