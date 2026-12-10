package ru.cs2a.helper.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.cs2a.helper.Api
import ru.cs2a.helper.LOTTERIES
import ru.cs2a.helper.Logs
import ru.cs2a.helper.TokenStore

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TokenStore.init(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                when (intent.action) {
                    AlarmScheduler.ACTION_FARM -> {
                        Logs.add(context, "farm", "Запущена плановая проверка яйца", "")
                        Api.farmEggAttempt(context)
                        if (TokenStore.getBool("farmAuto")) AlarmScheduler.scheduleFarm(context)
                    }
                    AlarmScheduler.ACTION_LOTTERY -> {
                        val id = intent.getIntExtra(AlarmScheduler.EXTRA_LOTTERY_ID, -1)
                        val item = LOTTERIES.find { it.id == id }
                        if (item != null) {
                            val enabled = TokenStore.getBool("rafflesAuto") || TokenStore.getBool("rafflesAuto_" + item.id)
                            if (enabled) {
                                // Ставим страховочный следующий запуск ДО сети: даже если Android
                                // завершит процесс во время HTTP-запроса, цепочка не оборвётся.
                                AlarmScheduler.scheduleLottery(context, item.id, item.cycleMin)
                                Logs.add(context, "raffles", "Запущено плановое участие: " + item.name, "")
                                try {
                                    Api.joinLottery(context, item)
                                } finally {
                                    // Переносим следующий цикл от завершения текущей попытки.
                                    if (TokenStore.getBool("rafflesAuto") || TokenStore.getBool("rafflesAuto_" + item.id)) {
                                        AlarmScheduler.scheduleLottery(context, item.id, item.cycleMin)
                                    }
                                }
                            } else {
                                AlarmScheduler.cancelLottery(context, item.id)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Logs.add(context, "system", "Ошибка фоновой задачи: " + (e.message ?: e.javaClass.simpleName), "bad")
            } finally {
                pending.finish()
            }
        }
    }
}
