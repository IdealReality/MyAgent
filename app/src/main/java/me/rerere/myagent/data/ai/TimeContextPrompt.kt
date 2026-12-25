package me.rerere.myagent.data.ai

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 「现在」块 —— 每轮注入到 volatile 段最后（recency 最高）。
 *
 * 为什么需要它：默认提示词里没有任何时间占位符（`{{cur_date}}` 只在用户主动写进提示词时
 * 才替换），模型回答「今天/最近/还有几天」只能靠训练先验，经常给出错误日期并按错误日期
 * 推理。这里注入本机时区的真实时间，成本约 20 token。
 *
 * 纯函数（ZonedDateTime 由调用方传入），可 JVM 单测。
 */
object TimeContextPrompt {

    private val FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

    private fun weekdayCn(day: java.time.DayOfWeek): String = when (day) {
        java.time.DayOfWeek.MONDAY -> "周一"
        java.time.DayOfWeek.TUESDAY -> "周二"
        java.time.DayOfWeek.WEDNESDAY -> "周三"
        java.time.DayOfWeek.THURSDAY -> "周四"
        java.time.DayOfWeek.FRIDAY -> "周五"
        java.time.DayOfWeek.SATURDAY -> "周六"
        java.time.DayOfWeek.SUNDAY -> "周日"
    }

    fun render(now: ZonedDateTime = ZonedDateTime.now()): String {
        val offset = now.offset.id.let { if (it == "Z") "+00:00" else it } // "Z" -> "+00:00"
        return "[Now] ${now.format(FORMAT)}（${weekdayCn(now.dayOfWeek)}，时区 ${now.zone.id}，UTC$offset）" +
            " — 用户说「今天/昨天/最近/还有几天」时以这个时间为准。"
    }
}
