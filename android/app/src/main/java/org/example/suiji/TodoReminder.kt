package org.example.suiji

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import java.time.ZoneId

private const val CHANNEL = "todo_reminders"
private const val NOTIFICATION_TAG = "todo:"
private const val TRIGGER = "todo_trigger"
private const val REMIND = "org.example.suiji.TODO_REMINDER"
internal const val OPEN_TODOS = "org.example.suiji.OPEN_TODOS"

internal object TodoReminder {
    private fun intent(context: Context, id: String) = Intent(context, TodoReminderReceiver::class.java)
        .setAction(REMIND).setData(Uri.Builder().scheme("suiji-todo").authority("reminder").appendPath(id).build())

    private fun TodoItem.trigger(): Long? = if (completed || date == null || time == null) null
        else date.atTime(time).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    fun update(context: Context, id: String, item: TodoItem?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val trigger = item?.trigger()
        val action = intent(context, id)
        if (trigger != null && trigger > System.currentTimeMillis()) {
            val pending = PendingIntent.getBroadcast(context, 0, action.putExtra(TRIGGER, trigger),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pending)
        } else {
            PendingIntent.getBroadcast(context, 0, action, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                ?.let { alarms.cancel(it); it.cancel() }
        }
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_TAG + id, 0)
    }

    fun reload(context: Context, store: TodoStore) {
        val user = store.activeUser() ?: return
        store.read(user).forEach { item ->
            if (item.trigger()?.let { it > System.currentTimeMillis() } == true) update(context, item.id, item)
        }
    }

    fun clear(context: Context, store: TodoStore, user: String) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.activeNotifications.filter { it.tag?.startsWith(NOTIFICATION_TAG) == true }
            .forEach { notifications.cancel(it.tag, it.id) }
        store.read(user).forEach { update(context, it.id, null) }
    }

    fun deliver(context: Context, store: TodoStore, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val user = store.activeUser() ?: return
        val item = store.read(user).firstOrNull { it.id == intent.data?.lastPathSegment } ?: return
        val trigger = item.trigger() ?: return
        val now = System.currentTimeMillis()
        if (trigger != intent.getLongExtra(TRIGGER, -1L) || trigger > now || store.activeUser() != user) return
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "待办提醒", NotificationManager.IMPORTANCE_DEFAULT))
        val page = Intent(context, MainActivity::class.java).setAction(OPEN_TODOS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, 0, page, PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("待办提醒")
            .setContentText(item.title)
            .setStyle(Notification.BigTextStyle().bigText(item.title))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        notifications.notify(NOTIFICATION_TAG + item.id, 0, notification)
    }
}

internal class TodoReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                val store = TodoStore(context)
                when (intent.action) {
                    REMIND -> TodoReminder.deliver(context, store, intent)
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED ->
                        TodoReminder.reload(context, store)
                }
            } catch (error: Exception) {
                Log.w("TodoReminder", "Could not handle a reminder (${error.javaClass.simpleName})")
            } finally {
                pending.finish()
            }
        }.start()
    }
}
