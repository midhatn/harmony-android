// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Installed app entry used for safe label/package resolution (no shell, no Accessibility,
 * no `QUERY_ALL_PACKAGES`).
 */
data class LaunchableAppEntry(
    val packageName: String,
    val label: String,
)

/**
 * Pure JVM-testable descriptor of a standard Android Intent constructed by [SafeAndroidIntents].
 *
 * Every action opens the user's native Android app for explicit review/confirmation
 * (`requiresUserConfirmation == true`), with ZERO Accessibility Service, ZERO shell commands,
 * and ZERO dangerous runtime permissions (`SEND_SMS`, `CALL_PHONE`, `QUERY_ALL_PACKAGES`, etc.).
 */
data class SafeIntentSpec(
    val toolName: String,
    val action: String,
    val dataUri: String? = null,
    val targetPackage: String? = null,
    val extras: Map<String, Any> = emptyMap(),
    val flags: Int = Intent.FLAG_ACTIVITY_NEW_TASK,
    val requiresUserConfirmation: Boolean = true,
    val humanSummary: String,
)

/**
 * Outcome of building or dispatching a safe Android Intent tool call.
 */
data class SafeIntentResult(
    val ok: Boolean,
    val toolName: String,
    val message: String,
    val spec: SafeIntentSpec? = null,
)

/**
 * Zero-Accessibility, zero-dangerous-permission Android Intent tool dispatcher supporting:
 * 1. `open_app` — safe package launch via `PackageManager.getLaunchIntentForPackage` matching
 *    installed package name or app label (no shell, no Accessibility).
 * 2. `set_timer` — `AlarmClock.ACTION_SET_TIMER` with `EXTRA_SKIP_UI = false`.
 * 3. `set_alarm` — `AlarmClock.ACTION_SET_ALARM` with `EXTRA_SKIP_UI = false`.
 * 4. `add_calendar_event` — `Intent.ACTION_INSERT` + `CalendarContract.Events.CONTENT_URI`.
 * 5. `draft_sms` — `Intent.ACTION_SENDTO` + `smsto:<recipient>` + `sms_body` (NEVER sends silently,
 *    ALWAYS opens Android's native Messaging app for explicit user review and confirmation).
 */
object SafeAndroidIntents {

    const val TOOL_OPEN_APP: String = "open_app"
    const val TOOL_SET_TIMER: String = "set_timer"
    const val TOOL_SET_ALARM: String = "set_alarm"
    const val TOOL_ADD_CALENDAR_EVENT: String = "add_calendar_event"
    const val TOOL_DRAFT_SMS: String = "draft_sms"

    // Stable string constants mirroring Android framework values so JVM unit tests work even with
    // `unitTests.isReturnDefaultValues = true` where framework static fields can be null.
    const val ACTION_SET_TIMER_SAFE: String = "android.intent.action.SET_TIMER"
    const val ACTION_SET_ALARM_SAFE: String = "android.intent.action.SET_ALARM"
    const val ACTION_INSERT_SAFE: String = "android.intent.action.INSERT"
    const val ACTION_SENDTO_SAFE: String = "android.intent.action.SENDTO"
    const val ACTION_LAUNCH_PACKAGE_SAFE: String = "android.intent.action.MAIN"
    const val CALENDAR_EVENTS_URI_SAFE: String = "content://com.android.calendar/events"

    const val EXTRA_LENGTH_SAFE: String = "android.intent.extra.alarm.LENGTH"
    const val EXTRA_HOUR_SAFE: String = "android.intent.extra.alarm.HOUR"
    const val EXTRA_MINUTES_SAFE: String = "android.intent.extra.alarm.MINUTES"
    const val EXTRA_MESSAGE_SAFE: String = "android.intent.extra.alarm.MESSAGE"
    const val EXTRA_SKIP_UI_SAFE: String = "android.intent.extra.alarm.SKIP_UI"
    const val EXTRA_DAYS_SAFE: String = "android.intent.extra.alarm.DAYS"
    const val EXTRA_CALENDAR_TITLE_SAFE: String = "title"
    const val EXTRA_CALENDAR_DESCRIPTION_SAFE: String = "description"
    const val EXTRA_CALENDAR_LOCATION_SAFE: String = "eventLocation"
    const val EXTRA_CALENDAR_BEGIN_TIME_SAFE: String = "beginTime"
    const val EXTRA_CALENDAR_END_TIME_SAFE: String = "endTime"
    const val EXTRA_CALENDAR_ALL_DAY_SAFE: String = "allDay"
    const val EXTRA_SMS_BODY: String = "sms_body"

    const val MIN_TIMER_SECONDS: Int = 1
    const val MAX_TIMER_SECONDS: Int = 86_400
    const val MAX_TEXT_LENGTH: Int = 500
    const val MAX_LABEL_LENGTH: Int = 120

    private val PACKAGE_NAME_RE = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""")
    private val PHONE_ALLOWED_RE = Regex("""^\+?[0-9][0-9()\-.\s]{0,30}$""")
    private val PHONE_DIGIT_RE = Regex("""[0-9]""")

    val SUPPORTED_TOOLS: Set<String> = setOf(
        TOOL_OPEN_APP,
        TOOL_SET_TIMER,
        TOOL_SET_ALARM,
        TOOL_ADD_CALENDAR_EVENT,
        TOOL_DRAFT_SMS,
    )

    fun isValidPackageName(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        return trimmed.length in 3..160 && PACKAGE_NAME_RE.matches(trimmed)
    }

    /**
     * Resolves an app request cleanly by validated package name or case-insensitive installed app
     * label. Rejects shell metacharacters, URIs, and unknown/uninstalled apps.
     */
    fun resolveInstalledPackage(
        packageName: String? = null,
        appLabel: String? = null,
        installedApps: List<LaunchableAppEntry> = emptyList(),
    ): String? {
        val cleanPkg = packageName?.trim().orEmpty()
        if (cleanPkg.isNotEmpty()) {
            if (!isValidPackageName(cleanPkg)) return null
            if (installedApps.isEmpty()) return cleanPkg
            installedApps.firstOrNull { it.packageName.equals(cleanPkg, ignoreCase = true) }
                ?.let { return it.packageName }
            return null
        }

        val cleanLabel = appLabel?.trim().orEmpty()
        if (cleanLabel.isEmpty() || cleanLabel.length > MAX_LABEL_LENGTH) return null
        val normQuery = cleanLabel.lowercase(Locale.ROOT)
        // Exact label match first, then unambiguous prefix/contains match
        installedApps.firstOrNull { it.label.trim().lowercase(Locale.ROOT) == normQuery }
            ?.let { return it.packageName.takeIf(::isValidPackageName) }
        val partial = installedApps.filter { it.label.trim().lowercase(Locale.ROOT).contains(normQuery) }
        if (partial.size == 1) {
            return partial[0].packageName.takeIf(::isValidPackageName)
        }
        return null
    }

    /** Tool 1: `open_app` — safe package launch via `PackageManager.getLaunchIntentForPackage`. */
    fun buildOpenAppSpec(
        packageName: String? = null,
        appLabel: String? = null,
        installedApps: List<LaunchableAppEntry> = emptyList(),
    ): SafeIntentResult {
        val resolvedPkg = resolveInstalledPackage(packageName, appLabel, installedApps)
            ?: return SafeIntentResult(
                ok = false,
                toolName = TOOL_OPEN_APP,
                message = "Could not match a valid installed app for the requested package or label.",
            )
        val spec = SafeIntentSpec(
            toolName = TOOL_OPEN_APP,
            action = ACTION_LAUNCH_PACKAGE_SAFE,
            targetPackage = resolvedPkg,
            requiresUserConfirmation = true,
            humanSummary = "Open app $resolvedPkg",
        )
        return SafeIntentResult(ok = true, toolName = TOOL_OPEN_APP, message = spec.humanSummary, spec = spec)
    }

    /** Tool 2: `set_timer` — `AlarmClock.ACTION_SET_TIMER` with `EXTRA_SKIP_UI = false`. */
    fun buildSetTimerSpec(
        seconds: Int,
        label: String? = null,
    ): SafeIntentResult {
        if (seconds < MIN_TIMER_SECONDS) {
            return SafeIntentResult(
                ok = false,
                toolName = TOOL_SET_TIMER,
                message = "Timer duration must be at least $MIN_TIMER_SECONDS second.",
            )
        }
        val clamped = seconds.coerceIn(MIN_TIMER_SECONDS, MAX_TIMER_SECONDS)
        val cleanLabel = sanitizeInlineText(label, MAX_LABEL_LENGTH)
        val extras = linkedMapOf<String, Any>(
            EXTRA_LENGTH_SAFE to clamped,
            EXTRA_SKIP_UI_SAFE to false,
        )
        if (cleanLabel.isNotEmpty()) {
            extras[EXTRA_MESSAGE_SAFE] = cleanLabel
        }
        val summary = "Open Clock to confirm ${clamped}s timer" +
            if (cleanLabel.isNotEmpty()) " ($cleanLabel)" else ""
        val spec = SafeIntentSpec(
            toolName = TOOL_SET_TIMER,
            action = ACTION_SET_TIMER_SAFE,
            extras = extras,
            requiresUserConfirmation = true,
            humanSummary = summary,
        )
        return SafeIntentResult(ok = true, toolName = TOOL_SET_TIMER, message = summary, spec = spec)
    }

    /** Tool 3: `set_alarm` — `AlarmClock.ACTION_SET_ALARM` with `EXTRA_SKIP_UI = false`. */
    fun buildSetAlarmSpec(
        hour: Int,
        minute: Int,
        label: String? = null,
        days: List<Int> = emptyList(),
    ): SafeIntentResult {
        if (hour !in 0..23) {
            return SafeIntentResult(
                ok = false,
                toolName = TOOL_SET_ALARM,
                message = "Alarm hour must be between 0 and 23.",
            )
        }
        if (minute !in 0..59) {
            return SafeIntentResult(
                ok = false,
                toolName = TOOL_SET_ALARM,
                message = "Alarm minute must be between 0 and 59.",
            )
        }
        val cleanLabel = sanitizeInlineText(label, MAX_LABEL_LENGTH)
        val validDays = days.filter { it in Calendar.SUNDAY..Calendar.SATURDAY }.distinct()
        val extras = linkedMapOf<String, Any>(
            EXTRA_HOUR_SAFE to hour,
            EXTRA_MINUTES_SAFE to minute,
            EXTRA_SKIP_UI_SAFE to false,
        )
        if (cleanLabel.isNotEmpty()) {
            extras[EXTRA_MESSAGE_SAFE] = cleanLabel
        }
        if (validDays.isNotEmpty()) {
            extras[EXTRA_DAYS_SAFE] = ArrayList(validDays)
        }
        val timeText = String.format(Locale.US, "%02d:%02d", hour, minute)
        val summary = "Open Clock to confirm alarm for $timeText" +
            if (cleanLabel.isNotEmpty()) " ($cleanLabel)" else ""
        val spec = SafeIntentSpec(
            toolName = TOOL_SET_ALARM,
            action = ACTION_SET_ALARM_SAFE,
            extras = extras,
            requiresUserConfirmation = true,
            humanSummary = summary,
        )
        return SafeIntentResult(ok = true, toolName = TOOL_SET_ALARM, message = summary, spec = spec)
    }

    /** Tool 4: `add_calendar_event` — `Intent.ACTION_INSERT` + `CalendarContract.Events.CONTENT_URI`. */
    fun buildAddCalendarEventSpec(
        title: String,
        description: String? = null,
        location: String? = null,
        beginTimeMs: Long? = null,
        endTimeMs: Long? = null,
        allDay: Boolean = false,
    ): SafeIntentResult {
        val cleanTitle = sanitizeInlineText(title, MAX_LABEL_LENGTH)
        if (cleanTitle.isEmpty()) {
            return SafeIntentResult(
                ok = false,
                toolName = TOOL_ADD_CALENDAR_EVENT,
                message = "Calendar event title is required.",
            )
        }
        if (beginTimeMs != null && endTimeMs != null && endTimeMs < beginTimeMs) {
            return SafeIntentResult(
                ok = false,
                toolName = TOOL_ADD_CALENDAR_EVENT,
                message = "Calendar event end time cannot be earlier than start time.",
            )
        }
        val extras = linkedMapOf<String, Any>(
            EXTRA_CALENDAR_TITLE_SAFE to cleanTitle,
        )
        sanitizeMultilineText(description, MAX_TEXT_LENGTH).takeIf { it.isNotEmpty() }?.let {
            extras[EXTRA_CALENDAR_DESCRIPTION_SAFE] = it
        }
        sanitizeInlineText(location, MAX_LABEL_LENGTH).takeIf { it.isNotEmpty() }?.let {
            extras[EXTRA_CALENDAR_LOCATION_SAFE] = it
        }
        if (beginTimeMs != null) extras[EXTRA_CALENDAR_BEGIN_TIME_SAFE] = beginTimeMs
        if (endTimeMs != null) extras[EXTRA_CALENDAR_END_TIME_SAFE] = endTimeMs
        if (allDay) extras[EXTRA_CALENDAR_ALL_DAY_SAFE] = true

        val summary = "Open Calendar draft for '$cleanTitle'"
        val spec = SafeIntentSpec(
            toolName = TOOL_ADD_CALENDAR_EVENT,
            action = ACTION_INSERT_SAFE,
            dataUri = CALENDAR_EVENTS_URI_SAFE,
            extras = extras,
            requiresUserConfirmation = true,
            humanSummary = summary,
        )
        return SafeIntentResult(ok = true, toolName = TOOL_ADD_CALENDAR_EVENT, message = summary, spec = spec)
    }

    /**
     * Tool 5: `draft_sms` — `Intent.ACTION_SENDTO` with `smsto:<recipient>` + `sms_body`.
     *
     * NEVER sends silently and NEVER requires `SEND_SMS` permission: strictly opens Android's
     * native Messaging app pre-filled with the draft so the user explicitly reviews and taps Send.
     */
    fun buildDraftSmsSpec(
        recipient: String,
        body: String = "",
    ): SafeIntentResult {
        val rawRecipient = recipient.trim()
        if (!PHONE_ALLOWED_RE.matches(rawRecipient) || !PHONE_DIGIT_RE.containsMatchIn(rawRecipient)) {
            return SafeIntentResult(
                ok = false,
                toolName = TOOL_DRAFT_SMS,
                message = "Recipient must be a valid phone number (digits and optional leading +).",
            )
        }
        val hasLeadingPlus = rawRecipient.startsWith('+')
        val digitsOnly = rawRecipient.filter { it in '0'..'9' }
        if (digitsOnly.isEmpty()) {
            return SafeIntentResult(
                ok = false,
                toolName = TOOL_DRAFT_SMS,
                message = "Recipient must contain at least one phone digit.",
            )
        }
        val normalizedRecipient = if (hasLeadingPlus) "+$digitsOnly" else digitsOnly
        val cleanBody = sanitizeMultilineText(body, MAX_TEXT_LENGTH)
        val extras = linkedMapOf<String, Any>(
            EXTRA_SMS_BODY to cleanBody,
        )
        val summary = "Open Messaging app to confirm SMS draft"
        val spec = SafeIntentSpec(
            toolName = TOOL_DRAFT_SMS,
            action = ACTION_SENDTO_SAFE,
            dataUri = "smsto:$normalizedRecipient",
            extras = extras,
            requiresUserConfirmation = true,
            humanSummary = summary,
        )
        return SafeIntentResult(ok = true, toolName = TOOL_DRAFT_SMS, message = summary, spec = spec)
    }

    /**
     * Parses a JSON tool call (`open_app`, `set_timer`, `set_alarm`, `add_calendar_event`,
     * `draft_sms`), builds its [SafeIntentSpec], and optionally executes it via [executor].
     */
    fun dispatchToolCall(
        toolName: String,
        argsJson: String,
        installedApps: List<LaunchableAppEntry> = emptyList(),
        executor: ((SafeIntentSpec) -> Boolean)? = null,
    ): SafeIntentResult {
        val normalized = toolName.trim().lowercase(Locale.ROOT)
        if (normalized !in SUPPORTED_TOOLS) {
            return SafeIntentResult(
                ok = false,
                toolName = normalized,
                message = "Unsupported Android intent tool '$toolName'.",
            )
        }
        val obj = runCatching {
            if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
        }.getOrNull() ?: return SafeIntentResult(
            ok = false,
            toolName = normalized,
            message = "Malformed JSON arguments for '$normalized'.",
        )

        val built = when (normalized) {
            TOOL_OPEN_APP -> buildOpenAppSpec(
                packageName = obj.optNonNullString("package_name").ifBlank { obj.optNonNullString("packageName") }.ifBlank { null },
                appLabel = obj.optNonNullString("app_name").ifBlank { obj.optNonNullString("label") }.ifBlank { null },
                installedApps = installedApps,
            )
            TOOL_SET_TIMER -> {
                val secs = obj.optNonNullInt("seconds")
                    ?: obj.optNonNullInt("duration_seconds")
                    ?: -1
                buildSetTimerSpec(
                    seconds = secs,
                    label = obj.optNonNullString("label").ifBlank { obj.optNonNullString("message") }.ifBlank { null },
                )
            }
            TOOL_SET_ALARM -> {
                val hour = obj.optNonNullInt("hour") ?: -1
                val minute = obj.optNonNullInt("minute") ?: 0
                val daysArr = obj.optJSONArray("days")
                val days = buildList {
                    if (daysArr != null) {
                        for (i in 0 until daysArr.length()) {
                            if (daysArr.isNull(i)) continue
                            val v = daysArr.optInt(i, -1)
                            if (v in Calendar.SUNDAY..Calendar.SATURDAY) add(v)
                        }
                    }
                }
                buildSetAlarmSpec(
                    hour = hour,
                    minute = minute,
                    label = obj.optNonNullString("label").ifBlank { obj.optNonNullString("message") }.ifBlank { null },
                    days = days,
                )
            }
            TOOL_ADD_CALENDAR_EVENT -> buildAddCalendarEventSpec(
                title = obj.optNonNullString("title"),
                description = obj.optNonNullString("description").ifBlank { obj.optNonNullString("body") }.ifBlank { null },
                location = obj.optNonNullString("location").ifBlank { null },
                beginTimeMs = obj.optNonNullLong("begin_time_ms") ?: obj.optNonNullLong("start_epoch_ms"),
                endTimeMs = obj.optNonNullLong("end_time_ms") ?: obj.optNonNullLong("end_epoch_ms"),
                allDay = !obj.isNull("all_day") && obj.optBoolean("all_day", false),
            )
            TOOL_DRAFT_SMS -> buildDraftSmsSpec(
                recipient = obj.optNonNullString("recipient").ifBlank { obj.optNonNullString("phone_number") },
                body = obj.optNonNullString("body").ifBlank { obj.optNonNullString("message") },
            )
            else -> SafeIntentResult(ok = false, toolName = normalized, message = "Unsupported tool.")
        }

        if (!built.ok || built.spec == null || executor == null) return built
        var securityBlocked = false
        val launched = try {
            executor(built.spec)
        } catch (_: SecurityException) {
            securityBlocked = true
            false
        } catch (_: Throwable) {
            false
        }
        return if (launched) {
            built
        } else if (securityBlocked) {
            built.copy(
                ok = false,
                message = "Missing Android permission to handle '${built.toolName}'.",
            )
        } else {
            built.copy(
                ok = false,
                message = "No Android app available to handle '${built.toolName}'.",
            )
        }
    }

    /**
     * Converts a validated [SafeIntentSpec] into a real Android [Intent] and launches it via
     * `context.startActivity`. Uses `PackageManager.getLaunchIntentForPackage` for `open_app`.
     */
    fun launch(context: Context, spec: SafeIntentSpec): Boolean {
        val intent = buildAndroidIntent(context, spec) ?: return false
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    internal fun launchPropagatingSecurity(context: Context, spec: SafeIntentSpec): Boolean {
        val intent = buildAndroidIntent(context, spec) ?: return false
        return try {
            context.startActivity(intent)
            true
        } catch (se: SecurityException) {
            throw se
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Builds the concrete Android [Intent] for [spec] using only standard Android framework actions.
     */
    fun buildAndroidIntent(context: Context, spec: SafeIntentSpec): Intent? {
        return when (spec.toolName) {
            TOOL_OPEN_APP -> {
                val pkg = spec.targetPackage?.takeIf(::isValidPackageName) ?: return null
                context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            TOOL_SET_TIMER -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
                (spec.extras[EXTRA_LENGTH_SAFE] as? Int)?.let { putExtra(AlarmClock.EXTRA_LENGTH, it) }
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                (spec.extras[EXTRA_MESSAGE_SAFE] as? String)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            TOOL_SET_ALARM -> Intent(AlarmClock.ACTION_SET_ALARM).apply {
                (spec.extras[EXTRA_HOUR_SAFE] as? Int)?.let { putExtra(AlarmClock.EXTRA_HOUR, it) }
                (spec.extras[EXTRA_MINUTES_SAFE] as? Int)?.let { putExtra(AlarmClock.EXTRA_MINUTES, it) }
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                (spec.extras[EXTRA_MESSAGE_SAFE] as? String)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                @Suppress("UNCHECKED_CAST")
                (spec.extras[EXTRA_DAYS_SAFE] as? ArrayList<Int>)?.let { putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            TOOL_ADD_CALENDAR_EVENT -> Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                (spec.extras[EXTRA_CALENDAR_TITLE_SAFE] as? String)?.let { putExtra(CalendarContract.Events.TITLE, it) }
                (spec.extras[EXTRA_CALENDAR_DESCRIPTION_SAFE] as? String)?.let { putExtra(CalendarContract.Events.DESCRIPTION, it) }
                (spec.extras[EXTRA_CALENDAR_LOCATION_SAFE] as? String)?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
                (spec.extras[EXTRA_CALENDAR_BEGIN_TIME_SAFE] as? Long)?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it) }
                (spec.extras[EXTRA_CALENDAR_END_TIME_SAFE] as? Long)?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) }
                (spec.extras[EXTRA_CALENDAR_ALL_DAY_SAFE] as? Boolean)?.let { putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            TOOL_DRAFT_SMS -> {
                val uriStr = spec.dataUri?.takeIf { it.startsWith("smsto:") } ?: return null
                val rawNum = uriStr.removePrefix("smsto:")
                val encodedNum = Uri.encode(rawNum, "+")
                Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$encodedNum")).apply {
                    (spec.extras[EXTRA_SMS_BODY] as? String)?.let { putExtra(EXTRA_SMS_BODY, it) }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            else -> null
        }
    }

    /**
     * Queries launcher-visible apps using the standard `ACTION_MAIN` + `CATEGORY_LAUNCHER` intent
     * (ZERO `QUERY_ALL_PACKAGES` permission).
     */
    fun queryVisibleLauncherApps(context: Context): List<LaunchableAppEntry> = runCatching {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(mainIntent, 0).mapNotNull { info ->
            val pkg = info.activityInfo?.packageName?.trim().orEmpty()
            if (!isValidPackageName(pkg)) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            LaunchableAppEntry(packageName = pkg, label = label.ifEmpty { pkg })
        }.distinctBy { it.packageName }
    }.getOrDefault(emptyList())

    /** Convenience live dispatcher on Android [Context]. */
    fun dispatchOnAndroid(
        context: Context,
        toolName: String,
        argsJson: String,
    ): SafeIntentResult {
        val visibleApps = if (toolName.trim().equals(TOOL_OPEN_APP, ignoreCase = true)) {
            queryVisibleLauncherApps(context)
        } else {
            emptyList()
        }
        return dispatchToolCall(
            toolName = toolName,
            argsJson = argsJson,
            installedApps = visibleApps,
            executor = { spec -> launchPropagatingSecurity(context, spec) },
        )
    }

    /** OpenAI function-calling schema descriptors for all 5 zero-Accessibility safe intents. */
    fun toolSchemas(): JSONArray = JSONArray().apply {
        put(
            functionTool(
                name = TOOL_OPEN_APP,
                description = "Launch an installed Android app by package name or app label using PackageManager.",
                properties = JSONObject()
                    .put("package_name", JSONObject().put("type", "string").put("description", "Android package name, e.g. com.android.deskclock"))
                    .put("app_name", JSONObject().put("type", "string").put("description", "Installed app display label, e.g. Clock")),
            ),
        )
        put(
            functionTool(
                name = TOOL_SET_TIMER,
                description = "Open the Android Clock app to confirm a countdown timer (never skips confirmation UI).",
                properties = JSONObject()
                    .put("seconds", JSONObject().put("type", "integer").put("description", "Timer length in seconds (1..86400)"))
                    .put("label", JSONObject().put("type", "string").put("description", "Optional timer label")),
                required = listOf("seconds"),
            ),
        )
        put(
            functionTool(
                name = TOOL_SET_ALARM,
                description = "Open the Android Clock app to confirm an alarm (never skips confirmation UI).",
                properties = JSONObject()
                    .put("hour", JSONObject().put("type", "integer").put("description", "24-hour clock hour (0..23)"))
                    .put("minute", JSONObject().put("type", "integer").put("description", "Minute (0..59)"))
                    .put("label", JSONObject().put("type", "string").put("description", "Optional alarm label")),
                required = listOf("hour", "minute"),
            ),
        )
        put(
            functionTool(
                name = TOOL_ADD_CALENDAR_EVENT,
                description = "Open the Android Calendar app to create and confirm a calendar event.",
                properties = JSONObject()
                    .put("title", JSONObject().put("type", "string").put("description", "Event title"))
                    .put("description", JSONObject().put("type", "string").put("description", "Optional event notes"))
                    .put("location", JSONObject().put("type", "string").put("description", "Optional event location"))
                    .put("begin_time_ms", JSONObject().put("type", "integer").put("description", "Optional start timestamp in epoch ms"))
                    .put("end_time_ms", JSONObject().put("type", "integer").put("description", "Optional end timestamp in epoch ms"))
                    .put("all_day", JSONObject().put("type", "boolean").put("description", "True for all-day events")),
                required = listOf("title"),
            ),
        )
        put(
            functionTool(
                name = TOOL_DRAFT_SMS,
                description = "Open Android's native Messaging app with an SMS draft for user confirmation (never sends automatically).",
                properties = JSONObject()
                    .put("recipient", JSONObject().put("type", "string").put("description", "Recipient phone number"))
                    .put("body", JSONObject().put("type", "string").put("description", "Draft SMS message text")),
                required = listOf("recipient"),
            ),
        )
    }

    private fun functionTool(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList(),
    ): JSONObject = JSONObject().apply {
        put("type", "function")
        put(
            "function",
            JSONObject().apply {
                put("name", name)
                put("description", description)
                put(
                    "parameters",
                    JSONObject().apply {
                        put("type", "object")
                        put("properties", properties)
                        if (required.isNotEmpty()) {
                            put("required", JSONArray(required))
                        }
                    },
                )
            },
        )
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (!has(key) || isNull(key)) "" else optString(key, "").trim()

    private fun JSONObject.optNonNullLong(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
    }

    private fun JSONObject.optNonNullInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) ?: return null
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun sanitizeInlineText(raw: String?, maxLen: Int): String =
        raw.orEmpty()
            .replace(Regex("""[\r\n\t\u0000-\u001F]"""), " ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
            .take(maxLen)

    private fun sanitizeMultilineText(raw: String?, maxLen: Int): String =
        raw.orEmpty()
            .filter { it == '\n' || it.code >= 0x20 }
            .trim()
            .take(maxLen)
}
