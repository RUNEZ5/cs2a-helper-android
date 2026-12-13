package ru.cs2a.helper.alarm

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import ru.cs2a.helper.Api
import ru.cs2a.helper.LOTTERIES
import ru.cs2a.helper.Logs
import ru.cs2a.helper.TokenStore

/**
 * One isolated state machine per raffle. GET only synchronizes the displayed round;
 * POST is sent only after the account's own enable-time schedule is due.
 */
class RaffleJoinWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        TokenStore.init(applicationContext)
        val id = inputData.getInt(KEY_LOTTERY_ID, -1)
        val item = LOTTERIES.find { it.id == id } ?: return Result.failure()
        return try {
            val round = Api.getLotteryRound(applicationContext, id)
            if (round == null) {
                AlarmScheduler.scheduleLotteryAt(
                    applicationContext, id, System.currentTimeMillis() + POLL_RETRY_MS
                )
                return Result.success()
            }

            // Считать dueAt нужно после ответа сервера: запрос может идти до 20 секунд.
            val now = System.currentTimeMillis()
            val previousId = TokenStore.getString(key(id, "roundId"))
            if (previousId != round.id) {
                TokenStore.setString(key(id, "roundId"), round.id)
                TokenStore.setString(key(id, "roundStart"), round.startAt.toString())
                TokenStore.setString(key(id, "roundFinish"), round.finishAt.toString())
            } else {
                // Refresh authoritative timestamps even if the round ID is unchanged.
                TokenStore.setString(key(id, "roundStart"), round.startAt.toString())
                TokenStore.setString(key(id, "roundFinish"), round.finishAt.toString())
            }

            val enabledAt = TokenStore.getString(key(id, "enabledAt")).toLongOrNull() ?: now
            val dueAt = enabledAt + item.cycleMin * 60_000L + ROLLOVER_WAIT_MS
            val terminalRound = TokenStore.getString(key(id, "terminalRound"))
            val pendingRound = TokenStore.getString(key(id, "pendingRound"))

            // A transient POST failure is retried against the same observed round every 5s.
            if (enabled(id) && pendingRound == round.id) {
                val outcome = Api.joinLotteryDetailed(applicationContext, item)
                when (outcome) {
                    Api.LotteryJoinOutcome.RETRYABLE_ERROR -> {
                        AlarmScheduler.scheduleLotteryAt(
                            applicationContext, id, System.currentTimeMillis() + POLL_RETRY_MS
                        )
                        return Result.success()
                    }
                    else -> {
                        TokenStore.setString(key(id, "terminalRound"), round.id)
                        TokenStore.setString(key(id, "pendingRound"), "")
                        logTerminal(item.name, outcome)
                    }
                }
            } else if (enabled(id) && now >= dueAt && round.startAt >= dueAt && terminalRound != round.id) {
                // Do not join a round that began before the user's own schedule became due.
                TokenStore.setString(key(id, "pendingRound"), round.id)
                val outcome = Api.joinLotteryDetailed(applicationContext, item)
                when (outcome) {
                    Api.LotteryJoinOutcome.RETRYABLE_ERROR -> {
                        AlarmScheduler.scheduleLotteryAt(
                            applicationContext, id, System.currentTimeMillis() + POLL_RETRY_MS
                        )
                        return Result.success()
                    }
                    else -> {
                        TokenStore.setString(key(id, "terminalRound"), round.id)
                        TokenStore.setString(key(id, "pendingRound"), "")
                        logTerminal(item.name, outcome)
                    }
                }
            }

            // The next state check is tied to server finishAt, never to a guessed cycle.
            // POST тоже может занять время; не планировать повтор от устаревшего now.
            val completedAt = System.currentTimeMillis()
            val nextCheck = if (completedAt < round.finishAt + ROLLOVER_WAIT_MS) {
                round.finishAt + ROLLOVER_WAIT_MS
            } else {
                completedAt + POLL_RETRY_MS
            }
            AlarmScheduler.scheduleLotteryAt(applicationContext, id, nextCheck)
            Result.success()
        } catch (e: Exception) {
            Logs.add(applicationContext, "raffles", item.name + ": ошибка синхронизации состояния — " +
                (e.message ?: e.javaClass.simpleName) + "; повтор через 5 секунд", "bad")
            AlarmScheduler.scheduleLotteryAt(
                applicationContext, id, System.currentTimeMillis() + POLL_RETRY_MS
            )
            Result.success()
        }
    }

    private fun enabled(id: Int) = TokenStore.getBool("rafflesAuto") || TokenStore.getBool("rafflesAuto_$id")
    private fun key(id: Int, suffix: String) = "raffle_${id}_$suffix"

    private fun logTerminal(name: String, outcome: Api.LotteryJoinOutcome) {
        if (outcome == Api.LotteryJoinOutcome.SUCCESS) return
        if (outcome == Api.LotteryJoinOutcome.CONDITIONS_NOT_MET) return
        Logs.add(applicationContext, "raffles", "$name: участие завершено с постоянной ошибкой", "bad")
    }

    companion object {
        const val KEY_LOTTERY_ID = "raffle_lottery_id"
        const val ROLLOVER_WAIT_MS = 15_000L
        const val POLL_RETRY_MS = 5_000L
        fun uniqueName(lotteryId: Int) = "raffle-join-$lotteryId"
    }
}
