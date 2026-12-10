package ru.cs2a.helper.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.cs2a.helper.Api
import ru.cs2a.helper.LOTTERIES
import ru.cs2a.helper.Logs
import ru.cs2a.helper.TokenStore
import java.util.concurrent.TimeUnit

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TokenStore.init(context)
        when (intent.action) {
            AlarmScheduler.ACTION_LOTTERY -> enqueueLotteryWork(context, intent)
            AlarmScheduler.ACTION_FARM -> runFarmAlarm(context)
        }
    }

    // BroadcastReceiver должен быстро завершиться. Сетевой запрос выполняется WorkManager,
    // который переживает закрытие Activity/процесса и поддерживает повтор временных ошибок.
    private fun enqueueLotteryWork(context: Context, intent: Intent) {
        val id = intent.getIntExtra(AlarmScheduler.EXTRA_LOTTERY_ID, -1)
        val item = LOTTERIES.find { it.id == id } ?: return
        val enabled = TokenStore.getBool("rafflesAuto") ||
            TokenStore.getBool("rafflesAuto_" + item.id)

        if (!enabled) {
            AlarmScheduler.cancelLottery(context, item.id)
            return
        }

        // Следующий будильник устанавливается до постановки фоновой задачи.
        AlarmScheduler.scheduleLottery(context, item.id, item.cycleMin)

        val request = OneTimeWorkRequestBuilder<RaffleJoinWorker>()
            .setInputData(workDataOf(RaffleJoinWorker.KEY_LOTTERY_ID to item.id))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()

        try {
            WorkManager.getInstance(context).enqueueUniqueWork(
                RaffleJoinWorker.uniqueName(item.id),
                ExistingWorkPolicy.KEEP,
                request
            )
            Logs.add(context, "raffles", "Плановая задача поставлена в очередь: " + item.name, "")
        } catch (e: Exception) {
            Logs.add(
                context,
                "raffles",
                item.name + ": не удалось поставить фоновую задачу — " +
                    (e.message ?: e.javaClass.simpleName),
                "bad"
            )
        }
    }

    // Ферма пока использует прежний обработчик; изменение касается только розыгрышей.
    private fun runFarmAlarm(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                Logs.add(context, "farm", "Запущена плановая проверка яйца", "")
                Api.farmEggAttempt(context)
                if (TokenStore.getBool("farmAuto")) AlarmScheduler.scheduleFarm(context)
            } catch (e: Exception) {
                Logs.add(
                    context,
                    "system",
                    "Ошибка фоновой задачи: " + (e.message ?: e.javaClass.simpleName),
                    "bad"
                )
            } finally {
                pending.finish()
            }
        }
    }
}