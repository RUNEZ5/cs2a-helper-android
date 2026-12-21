package ru.cs2a.helper.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import ru.cs2a.helper.LOTTERIES
import ru.cs2a.helper.TokenStore
import ru.cs2a.helper.PromoTelegramService
import ru.cs2a.helper.ActivityStatusService
import ru.cs2a.helper.MedkitService

// После перезагрузки телефона все будильники AlarmManager слетают — переставляем те,
// что были включены (аналог farmRestoreAlarm() в background.js).
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        TokenStore.init(context)
        if (TokenStore.getBool("farmAuto")) AlarmScheduler.scheduleFarm(context)
        for (item in LOTTERIES) {
            AlarmScheduler.scheduleLotteryAt(context, item.id, System.currentTimeMillis() + 1_000L)
        }
        if (TokenStore.getBool("promoAuto")) PromoTelegramService.start(context)
        // Android 15+ restricts starting dataSync foreground services directly from BOOT_COMPLETED.
        if (Build.VERSION.SDK_INT < 35 && TokenStore.getBool("medkitAuto") &&
            TokenStore.isApiTokenValid() && TokenStore.visitorId().isNotBlank() &&
            TokenStore.getSecret("licenseToken").isNotBlank()
        ) MedkitService.start(context)
        ActivityStatusService.sync(context)
    }
}
