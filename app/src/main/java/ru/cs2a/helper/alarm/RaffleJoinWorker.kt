package ru.cs2a.helper.alarm

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import ru.cs2a.helper.Api
import ru.cs2a.helper.LOTTERIES
import ru.cs2a.helper.Logs
import ru.cs2a.helper.TokenStore

/**
 * Выполняет HTTP-запрос участия вне короткого окна BroadcastReceiver.
 * WorkManager хранит задачу и повторяет её после временных сетевых/серверных ошибок.
 */
class RaffleJoinWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        TokenStore.init(applicationContext)
        val lotteryId = inputData.getInt(KEY_LOTTERY_ID, -1)
        val item = LOTTERIES.find { it.id == lotteryId } ?: return Result.failure()

        val enabled = TokenStore.getBool("rafflesAuto") ||
            TokenStore.getBool("rafflesAuto_" + item.id)
        if (!enabled) {
            AlarmScheduler.cancelLottery(applicationContext, item.id)
            return Result.success()
        }

        return try {
            Logs.add(applicationContext, "raffles", "Фоновая задача участия запущена: " + item.name, "")
            val outcome = Api.joinLotteryDetailed(applicationContext, item)

            if (outcome == Api.LotteryJoinOutcome.RETRYABLE_ERROR) {
                Logs.add(applicationContext, "raffles", "Временная ошибка участия: будет повторная попытка — " + item.name, "")
                Result.retry()
            } else {
                if (TokenStore.getBool("rafflesAuto") ||
                    TokenStore.getBool("rafflesAuto_" + item.id)
                ) {
                    AlarmScheduler.scheduleLottery(applicationContext, item.id, item.cycleMin)
                }
                Result.success()
            }
        } catch (e: Exception) {
            Logs.add(
                applicationContext,
                "raffles",
                item.name + ": сбой фоновой задачи — " +
                    (e.message ?: e.javaClass.simpleName) + "; будет повтор",
                "bad"
            )
            Result.retry()
        }
    }

    companion object {
        const val KEY_LOTTERY_ID = "raffle_lottery_id"
        fun uniqueName(lotteryId: Int) = "raffle-join-$lotteryId"
    }
}