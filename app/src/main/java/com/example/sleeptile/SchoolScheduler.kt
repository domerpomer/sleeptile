package com.example.sleeptile

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * Главный «движок» школьного режима.
 * Ставит привилегированный AlarmClock на ближайшее событие (чтобы OriginOS и
 * режим энергосбережения не откладывали будильник) + резервные будильники на весь день.
 */
object SchoolScheduler {
    private const val REQ_ALARM = 7000
    private const val REQ_DAY_BASE = 7100
    private const val MAX_DAY_ALARMS = 30

    private val SILENT_RULE = Rule(900001, RuleAction.SILENT, 0, -1, ALL_DAYS, true)
    private val DND_RULE = Rule(900002, RuleAction.DND, 0, -1, ALL_DAYS, true)
    private val VIBRATE_RULE = Rule(900003, RuleAction.VIBRATE, 0, -1, ALL_DAYS, true)

    /** Активен, если школьный режим включён и заданы уроки, либо идёт проверка. */
    fun isActive(ctx: Context): Boolean =
        (SchoolSettings.enabled(ctx) && SchoolData.hasAnyLocalLessons(ctx)) || SchoolData.testActive(ctx)

    private fun alarmPi(ctx: Context, reqCode: Int = REQ_ALARM): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, reqCode, Intent(ctx, SchoolReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun hms(ms: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

    /** Вызывается из будильника, из приложения и после перезагрузки. */
    @Synchronized
    fun tick(ctx: Context) {
        val now = System.currentTimeMillis()
        val data = SchoolData.load(ctx)
        applyState(ctx, data, now)
        if (isActive(ctx)) runDue(ctx, data, now)
        if (isActive(ctx)) SchoolWallpaper.autoCheck(ctx, data, now)
        reschedule(ctx, data, now)
    }

    /** Беззвучный режим (или вибрация) и «Не беспокоить» — только пока идёт урок. */
    private fun applyState(ctx: Context, data: SchoolDataSet, now: Long) {
        val lessons = if (isActive(ctx)) {
            SchoolData.lessonsForDay(ctx, data, LocalDate.now())
        } else {
            emptyList()
        }
        val t = now + 1000L
        val windows = SchoolData.windows(lessons, SchoolSettings.keepGapMinutes(ctx))
        val inWindow = windows.any { t >= it[0] && t < it[1] }

        val soundOn = inWindow && SchoolSettings.silent(ctx)
        val wantSilent = soundOn && SchoolSettings.ringMode(ctx) == 0
        val wantVibrate = soundOn && SchoolSettings.ringMode(ctx) == 1
        val wantDnd = inWindow && SchoolSettings.dnd(ctx)

        if (!wantDnd) RuleExecutor.end(ctx, DND_RULE)
        if (!wantSilent) RuleExecutor.end(ctx, SILENT_RULE)
        if (!wantVibrate) RuleExecutor.end(ctx, VIBRATE_RULE)
        if (wantSilent) RuleExecutor.start(ctx, SILENT_RULE)
        if (wantVibrate) RuleExecutor.start(ctx, VIBRATE_RULE)
        if (wantDnd) RuleExecutor.start(ctx, DND_RULE)
    }

    /**
     * Уведомления для событий, время которых наступило (догоняет пропущенные за последние 3 часа
     * текущего дня, если телефон усыплял будильники из-за энергосбережения).
     */
    private fun runDue(ctx: Context, data: SchoolDataSet, now: Long) {
        val today = LocalDate.now()
        val startOfDay = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val from = maxOf(SchoolSettings.lastRun(ctx), startOfDay, now - 3 * 3600_000L)
        val until = now + 1000L
        val due = SchoolData.eventsForDay(ctx, data, today)
            .sortedBy { it.at }
            .filter { it.at > from && it.at <= until }

        if (due.isNotEmpty()) {
            for (ev in due) {
                val what = when (ev.type) {
                    EvType.PRE -> "напоминание перед уроком ${ev.lesson.n}"
                    EvType.START -> "начало урока ${ev.lesson.n}"
                    EvType.END -> "конец урока ${ev.lesson.n}"
                }
                val delayMin = ((now - ev.at) / 60_000L).toInt()
                val lag = if (delayMin >= 2) " (опоздание ${delayMin}м)" else ""
                EventLog.add(ctx, "Школа: $what, план ${hms(ev.at)}$lag, ${EventLog.screenState(ctx)}")
            }
            // Показываем самое актуальное из наступивших событий, чтобы не спамить старыми
            SchoolNotifier.post(ctx, due.last())
        }
        SchoolSettings.setLastRun(ctx, until)
    }

    private fun reschedule(ctx: Context, data: SchoolDataSet, now: Long) {
        for (i in 0 until MAX_DAY_ALARMS) {
            Alarms.cancel(ctx, alarmPi(ctx, REQ_DAY_BASE + i))
        }
        if (!isActive(ctx)) {
            Alarms.cancel(ctx, alarmPi(ctx, REQ_ALARM))
            return
        }

        val today = LocalDate.now()
        val todayRemaining = SchoolData.eventsForDay(ctx, data, today)
            .map { it.at }
            .filter { it > now + 500L }
            .distinct()
            .sorted()

        var next = now + 6 * 3600_000L // страховка: не реже чем раз в 6 часов
        for (d in 0..7) {
            val events = SchoolData.eventsForDay(ctx, data, today.plusDays(d.toLong()))
            val candidate = events.map { it.at }.filter { it > now + 500L }.minOrNull()
            if (candidate != null) {
                if (candidate < next) next = candidate
                break
            }
        }

        // Главное ближайшее событие ставим через setAlarmClock (не глушится энергосбережением OriginOS),
        // а все остальные события на сегодня — как резервные точные будильники, чтобы цепочка не рвалась.
        Alarms.setAlarmClock(ctx, next, alarmPi(ctx, REQ_ALARM))
        todayRemaining
            .filter { it > next + 1000L }
            .take(MAX_DAY_ALARMS)
            .forEachIndexed { idx, at ->
                Alarms.setExact(ctx, at, alarmPi(ctx, REQ_DAY_BASE + idx))
            }
    }
}
