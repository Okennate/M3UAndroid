package com.m3u.data.parser.epg

import com.m3u.data.database.model.Programme
import java.time.LocalDateTime
import java.time.ZoneOffset

data class EpgProgramme(
    val channel: String,
    // use [readEpochMilliseconds]
    val start: String? = null,
    // use [readEpochMilliseconds]
    val stop: String? = null,
    val title: String? = null,
    val desc: String? = null,
    val icon: String? = null,
    val categories: List<String>,
    // XMLTV display names support playlists that do not provide tvg-id.
    val channelNames: List<String> = emptyList()
) {
    companion object {
        /**
         * Parses XMLTV timestamps with optional date/time components and timezone offsets.
         * When the offset is omitted, UTC is assumed.
         */
        fun readEpochMilliseconds(time: String): Long {
            val match = EPG_DATE_TIME_REGEX.matchEntire(time.trim())
                ?: throw IllegalArgumentException("Unsupported XMLTV time: $time")
            val groups = match.groupValues
            fun part(index: Int, default: Int): Int =
                groups[index].takeIf(String::isNotEmpty)?.toInt() ?: default

            val offset = if (groups[8].isEmpty()) {
                ZoneOffset.UTC
            } else {
                val sign = if (groups[8] == "-") -1 else 1
                ZoneOffset.ofTotalSeconds(
                    sign * (groups[9].toInt() * 3600 + groups[10].toInt() * 60)
                )
            }
            return LocalDateTime
                .of(
                    part(1, 0),
                    part(2, 1),
                    part(3, 1),
                    part(4, 0),
                    part(5, 0),
                    part(6, 0)
                )
                .toInstant(offset)
                .toEpochMilli()
        }

        // 1:year 2:month 3:day 4:hour 5:minute 6:second 7:Z/UTC/GMT 8:sign 9:hh 10:mm
        private val EPG_DATE_TIME_REGEX = Regex(
            """^(\d{4})(\d{2})?(\d{2})?(\d{2})?(\d{2})?(\d{2})?\s*(?:(Z|UTC|GMT)|([+-])(\d{2}):?(\d{2}))?$""",
            RegexOption.IGNORE_CASE
        )
    }
}

fun EpgProgramme.toProgramme(
    epgUrl: String
): Programme = Programme(
    epgUrl = epgUrl,
    start = start?.let {
        EpgProgramme.readEpochMilliseconds(it)
    } ?: 0L,
    end = stop?.let {
        EpgProgramme.readEpochMilliseconds(it)
    } ?: 0L,
    title = title.orEmpty(),
    description = desc.orEmpty(),
    icon = icon,
    categories = categories,
    channelId = channel
)
