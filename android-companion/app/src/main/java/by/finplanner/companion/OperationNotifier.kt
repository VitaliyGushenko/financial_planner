package by.finplanner.companion

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.util.concurrent.atomic.AtomicInteger

/**
 * Локальные пуши о результате обработки банковского уведомления.
 * Пользователь сразу видит, записалась операция или что-то помешало.
 */
object OperationNotifier {

    const val CHANNEL_ID = "operation-results"
    private const val CHANNEL_ERROR_ID = "operation-errors"

    private val counter = AtomicInteger(1000)

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Результаты операций",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Создана ли операция из уведомления банка"
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }
        if (manager.getNotificationChannel(CHANNEL_ERROR_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ERROR_ID,
                "Ошибки операций",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Операцию не удалось записать — нужно вмешательство"
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }
    }

    /** Можно ли показать пуш: выдано разрешение и уведомления не выключены в системе. */
    fun canPost(context: Context): Boolean {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) {
            return false
        }
        val channel = manager.getNotificationChannel(CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /**
     * Показывает пуш. ok = true — операция записана, false — проблема,
     * null — нейтральное сообщение (например, дубль или пропуск по карте).
     */
    fun post(context: Context, ok: Boolean?, title: String, text: String) {
        if (!canPost(context)) {
            return
        }
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(
            context,
            if (ok == false) CHANNEL_ERROR_ID else CHANNEL_ID,
        )
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setShowWhen(true)
        when (ok) {
            true -> builder.setColor(0xFF1A7F4B.toInt())
            false -> builder.setColor(0xFFB3261E.toInt())
            null -> Unit
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(counter.incrementAndGet(), builder.build())
    }
}
