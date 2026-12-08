package com.m3u.data.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.core.graphics.drawable.toBitmapOrNull
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.m3u.data.R
import com.m3u.data.database.model.Programme
import com.m3u.data.repository.media.MediaRepository
import com.m3u.data.repository.programme.ProgrammeRepository
import com.m3u.i18n.R.string
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.Objects
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock

@HiltWorker
class ProgrammeReminder @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val programmeRepository: ProgrammeRepository,
    private val notificationManager: NotificationManager,
    private val mediaRepository: MediaRepository
) : CoroutineWorker(context, params) {
    private val programmeId = inputData.getInt(PROGRAMME_ID, -1)
    private val epgUrl = inputData.getString(EPG_URL)
    private val channelId = inputData.getString(CHANNEL_ID_KEY)
    private val programmeStart = inputData.getLong(PROGRAMME_START, -1L)
    private val notificationId: Int by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ATOMIC_NOTIFICATION_ID.incrementAndGet()
    }

    override suspend fun doWork(): Result {
        createChannel()
        // Reminders created by this version carry the programme's stable identity, because the
        // row id changes on every EPG import. Older reminders only have the row id.
        val found: Programme? = when {
            epgUrl != null && channelId != null && programmeStart >= 0L ->
                programmeRepository.getByKey(epgUrl, channelId, programmeStart)

            programmeId != -1 -> programmeRepository.getById(programmeId)
            else -> null
        }
        val programme = found ?: return Result.failure()
        val drawable = mediaRepository.loadDrawable(programme.icon.orEmpty())
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(programme.title)
            .setContentText(programme.description)
            .setSmallIcon(R.drawable.baseline_notifications_none_24)
        if (drawable != null) {
            builder.setLargeIcon(drawable.toBitmapOrNull())
        }
        notificationManager.notify(
            notificationId,
            builder.build()
        )
        return Result.success()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(string.data_worker_programme_reminder_notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        )
        channel.description = context.getString(
            string.data_worker_programme_reminder_notification_channel_description
        )
        channel.setSound(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        )
        notificationManager.createNotificationChannel(channel)
    }


    companion object {
        private const val CHANNEL_ID = "reminder_channel"
        private const val PROGRAMME_ID = "programme_id"
        private const val EPG_URL = "epg_url"
        private const val CHANNEL_ID_KEY = "channel_id"
        private const val PROGRAMME_START = "programme_start"

        /**
         * Stable across EPG refreshes (unlike [Programme.id]); used in the work tag and by the
         * UI to decide whether a programme already has a reminder.
         */
        fun keyOf(programme: Programme): Int =
            Objects.hash(programme.epgUrl, programme.channelId, programme.start)

        // the tag value is [keyOf] for new reminders and the legacy row id for old ones.
        fun readProgrammeId(tags: Collection<String>): Int? = tags.find {
            it.startsWith("id=")
        }
            ?.drop(3)
            ?.toIntOrNull()

        const val TAG = CHANNEL_ID
        private val ATOMIC_NOTIFICATION_ID = AtomicInteger()

        operator fun invoke(
            workManager: WorkManager,
            programme: Programme
        ) {
            val now = Clock.System.now().toEpochMilliseconds()
            if (now > programme.start) return
            val key = keyOf(programme)
            val data = workDataOf(
                PROGRAMME_ID to programme.id,
                EPG_URL to programme.epgUrl,
                CHANNEL_ID_KEY to programme.channelId,
                PROGRAMME_START to programme.start
            )
            val request = OneTimeWorkRequestBuilder<ProgrammeReminder>()
                .addTag(TAG)
                .addTag("id=$key")
                .setInputData(data)
                .setInitialDelay(programme.start - now, TimeUnit.MILLISECONDS)
                .build()
            // KEEP: tapping the bell twice must not schedule two notifications.
            workManager.enqueueUniqueWork("reminder-$key", ExistingWorkPolicy.KEEP, request)
        }
    }
}
