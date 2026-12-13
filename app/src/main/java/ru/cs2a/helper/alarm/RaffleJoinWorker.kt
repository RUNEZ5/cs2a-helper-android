package ru.cs2a.helper.alarm

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import ru.cs2a.helper.Api
import ru.cs2a.helper.LOTTERIES
import ru.cs2a.helper.Logs
import ru.cs2a.helper.TokenStore

/**
 * Портирует механику расширения: отправляет POST /lottery/join напрямую,
 * без ожидания startAt/cycleMin из state. GET /lottery/state нужен только
 * для определения текущего раунда и продолжения отчёта до finishAt.
 */
class RaffleJoinWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        TokenStore.init(applicationContext)
        val id = inputData.getInt(KEY_LOTTERY_ID, -1)
        val item = LOTTERIES.find { it.id == id } ?: return Result.failure()

        return try {
            // Получаем раунд для устойчивого счётчика попыток и отчёта.
            // Этот GET не является условием/разрешением для POST участия.
            val round = Api.getLotteryRound(applicationContext, id)
            if (round == null) {
                AlarmScheduler.scheduleLotteryAt(
                    applicationContext, id, System.currentTimeMillis() + POLL_RETRY_MS
                )
                return Result.success()
            }

            val now = System.currentTimeMillis()
            val previousId = TokenStore.getString(key(id, "roundId"))
            if (previousId != round.id) {
                TokenStore.setString(key(id, "roundId"), round.id)
                TokenStore.setString(key(id, "roundStart"), round.startAt.toString())
                TokenStore.setString(key(id, "roundFinish"), round.finishAt.toString())
                TokenStore.setInt(key(id, "attemptCount"), 0)
                TokenStore.setString(key(id, "attemptRound"), round.id)
            } else {
                // Обновляем авторитетные временные метки даже при неизменном ID.
                TokenStore.setString(key(id, "roundStart"), round.startAt.toString())
                TokenStore.setString(key(id, "roundFinish"), round.finishAt.toString())
            }

            val terminalRound = TokenStore.getString(key(id, "terminalRound"))
            if (enabled(id) && terminalRound != round.id) {
                val attemptRound = TokenStore.getString(key(id, "attemptRound"))
                if (attemptRound != round.id) {
                    TokenStore.setString(key(id, "attemptRound"), round.id)
                    TokenStore.setInt(key(id, "attemptCount"), 0)
                }

                val attempts = TokenStore.getInt(key(id, "attemptCount"))
                if (attempts >= MAX_JOIN_ATTEMPTS) {
                    stopAfterLimit(item.name, round.id)
                } else {
                    // Счётчик сохраняется до POST: перезапуск процесса не обнулит лимит.
                    val currentAttempt = attempts + 1
                    TokenStore.setInt(key(id, "attemptCount"), currentAttempt)

                    val outcome = Api.joinLotteryDetailed(applicationContext, item)
                    when (outcome) {
                        Api.LotteryJoinOutcome.SUCCESS -> {
                            TokenStore.setString(key(id, "terminalRound"), round.id)
                            TokenStore.setString(key(id, "pendingRound"), "")
                        }
                        Api.LotteryJoinOutcome.RETRYABLE_ERROR -> {
                            if (currentAttempt < MAX_JOIN_ATTEMPTS) {
                                Logs.add(
                                    applicationContext,
                                    "raffles",
                                    "${item.name}: попытка $currentAttempt/$MAX_JOIN_ATTEMPTS не удалась; повтор через 5 секунд",
                                    "bad"
                                )
                                AlarmScheduler.scheduleLotteryAt(
                                    applicationContext,
                                    id,
                                    System.currentTimeMillis() + POLL_RETRY_MS
                                )
                                return Result.success()
                            }
                            stopAfterLimit(item.name, round.id)
                        }
                        Api.LotteryJoinOutcome.CONDITIONS_NOT_MET,
                        Api.LotteryJoinOutcome.PERMANENT_ERROR -> {
                            // Условия и постоянные 4xx не являются временными сбоями:
                            // не тратим десять повторов и не создаём бесконечный цикл.
                            TokenStore.setString(key(id, "terminalRound"), round.id)
                            TokenStore.setString(key(id, "pendingRound"), "")
                            logTerminal(item.name, outcome)
                        }
                    }
                }
            }

            // Участие и мониторинг независимы: после успеха отчёт живёт до finishAt.
            // Если сервер ещё отдаёт старый раунд после finishAt, опрашиваем раз в 5 сек.
            val completedAt = System.currentTimeMillis()
            val nextCheck = if (completedAt < round.finishAt + ROLLOVER_WAIT_MS) {
                round.finishAt + ROLLOVER_WAIT_MS
            } else {
                completedAt + POLL_RETRY_MS
            }
            AlarmScheduler.scheduleLotteryAt(applicationContext, id, nextCheck)
            Result.success()
        } catch (e: Exception) {
            // Ошибка GET состояния не считается попыткой POST участия.
            Logs.add(
                applicationContext,
                "raffles",
                item.name + ": ошибка синхронизации отчёта — " +
                    (e.message ?: e.javaClass.simpleName) + "; повтор через 5 секунд",
                "bad"
            )
            AlarmScheduler.scheduleLotteryAt(
                applicationContext, id, System.currentTimeMillis() + POLL_RETRY_MS
            )
            Result.success()
        }
    }

    private fun stopAfterLimit(name: String, roundId: String) {
        TokenStore.setString(keyFor(name, "terminalRound"), roundId)
        TokenStore.setString(keyFor(name, "pendingRound"), "")
        Logs.add(
            applicationContext,
            "raffles",
            "$name: участие не подтверждено после $MAX_JOIN_ATTEMPTS попыток с интервалом 5 секунд; повторы остановлены",
            "bad"
        )
    }

    // Ключ строится по ID каталога, а не по отображаемому названию.
    private fun keyFor(name: String, suffix: String): String {
        val id = LOTTERIES.firstOrNull { it.name == name }?.id ?: -1
        return key(id, suffix)
    }

    private fun enabled(id: Int) =
        TokenStore.getBool("rafflesAuto") || TokenStore.getBool("rafflesAuto_$id")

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
        const val MAX_JOIN_ATTEMPTS = 10
        fun uniqueName(lotteryId: Int) = "raffle-join-$lotteryId"
    }
}
