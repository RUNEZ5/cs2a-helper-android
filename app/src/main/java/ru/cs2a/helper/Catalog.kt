package ru.cs2a.helper

const val ORIGIN = "https://cs2a.run"
const val API = "https://onemails.net"

data class Lottery(val id: Int, val name: String, val price: String, val period: String, val cycleMin: Long)

// Тот же каталог розыгрышей, что и LOTTERIES в background.js расширения.
val LOTTERIES: List<Lottery> = listOf(
    Lottery(180, "Glock-18 | Umbral Rabbit (Minimal Wear)", "1$", "hour", 60),
    Lottery(198, "Charm | Lil' Dumplin'", "1$", "hour", 60),
    Lottery(181, "USP-S | Alpine Camo (Minimal Wear)", "1$", "hour", 60),
    Lottery(182, "SSG 08 | Rapid Transit (Field-Tested)", "1$", "hour", 60),
    Lottery(183, "AWP | Capillary (Minimal Wear)", "1$", "hour", 60),
    Lottery(184, "AWP | Crakow! (Minimal Wear)", "100$", "day", 1440),
    Lottery(185, "Glock-18 | Fully Tuned (Well-Worn)", "80$", "day", 1440),
    Lottery(186, "AK-47 | Inheritance (Battle-Scarred)", "50$", "day", 1440),
    Lottery(187, "USP-S | Sleeping Potion (Factory New)", "20$", "day", 1440),
    Lottery(188, "Dual Berettas | Sweet Little Angels (Minimal Wear)", "10$", "day", 1440),
    Lottery(189, "★ Kukri Knife | Urban Masked (Minimal Wear)", "100$", "week", 10080),
    Lottery(190, "AWP | Queen's Gambit (Field-Tested)", "100$", "week", 10080),
    Lottery(199, "★ Hydra Gloves | Case Hardened (Field-Tested)", "100$", "week", 10080),
    Lottery(191, "AK-47 | The Oligarch (Field-Tested)", "100$", "week", 10080),
    Lottery(192, "M4A1-S | Party Animal (Factory New)", "100$", "week", 10080),
    Lottery(193, "★ Nomad Knife | Doppler (Factory New)", "500$", "month", 43200),
    Lottery(194, "★ Skeleton Knife | Slaughter (Minimal Wear)", "500$", "month", 43200),
    Lottery(195, "★ Talon Knife | Case Hardened (Field-Tested)", "500$", "month", 43200),
    Lottery(196, "★ Stiletto Knife | Slaughter (Factory New)", "500$", "month", 43200),
    Lottery(197, "★ Driver Gloves | Imperial Plaid (Minimal Wear)", "500$", "month", 43200),
    Lottery(200, "★ Nomad Knife | Doppler (Factory New)", "500$", "old", 43200),
    Lottery(201, "★ Skeleton Knife | Ultraviolet (Field-Tested)", "300$", "old", 43200),
    Lottery(202, "★ Nomad Knife | Damascus Steel (Factory New)", "200$", "old", 10080),
    Lottery(203, "★ Paracord Knife | Ultraviolet (Battle-Scarred)", "100$", "old", 10080),
    Lottery(204, "USP-S | Cyrex (Battle-Scarred)", "5$", "old", 240),
)

data class FarmEgg(val tier: Int, val boxId: Int, val slug: String, val label: String)

val FARM_EGGS: List<FarmEgg> = listOf(
    FarmEgg(0, 915, "farm-egg-grey", "Серое"),
    FarmEgg(1, 916, "farm-egg-lightblue", "Голубое"),
    FarmEgg(2, 917, "farm-egg-blue", "Синее"),
    FarmEgg(3, 918, "farm-egg-purple", "Фиолетовое"),
    FarmEgg(4, 919, "farm-egg-pink", "Розовое"),
    FarmEgg(5, 920, "farm-egg-red", "Красное"),
    FarmEgg(6, 921, "farm-egg-amber", "Янтарное"),
    FarmEgg(7, 922, "farm-egg-emerald", "Изумрудное"),
    FarmEgg(8, 923, "farm-egg-diamond", "Бриллиантовое"),
    FarmEgg(9, 924, "farm-egg-holo", "Голографическое"),
    FarmEgg(10, 925, "farm-egg-gold", "Золотое"),
)
const val DEFAULT_FARM_TIER = 6

// Deposit requirements copied from the user's supplied CSGORUN raffle descriptions.

val LOTTERY_DEPOSIT_CONDITIONS: Map<Int, String> = mapOf(
    180 to "Условие: от 1$ пополнений за последние 24 часа",
    198 to "Условие: от 5$ пополнений за последние 24 часа",
    181 to "Условие: от 10$ пополнений за последние 24 часа",
    182 to "Условие: от 20$ пополнений за 7 дней",
    183 to "Условие: от 50$ пополнений за 30 дней",
    184 to "Условие: от 100$ пополнений за последние 24 часа",
    185 to "Условие: от 80$ пополнений за последние 24 часа",
    186 to "Условие: от 50$ пополнений за последние 24 часа",
    187 to "Условие: от 20$ пополнений за последние 24 часа",
    188 to "Условие: от 10$ пополнений за последние 24 часа",
    189 to "Условие: от 50$ пополнений за 7 дней",
    190 to "Условие: от 100$ пополнений за 7 дней",
    199 to "Условие: от 200$ пополнений за 7 дней",
    191 to "Условие: от 300$ пополнений за 7 дней",
    192 to "Условие: от 500$ пополнений за 7 дней",
    193 to "Условие: от 50$ пополнений за 30 дней",
    194 to "Условие: от 100$ пополнений за 30 дней",
    195 to "Условие: от 300$ пополнений за 30 дней",
    196 to "Условие: от 500$ пополнений за 30 дней",
    197 to "Условие: от 1000$ пополнений за 30 дней",
    200 to "Условие: от 5000$ пополнений за всё время",
    201 to "Условие: от 3000$ пополнений за всё время",
    202 to "Условие: от 2000$ пополнений за всё время",
    203 to "Условие: от 1000$ пополнений за всё время",
    204 to "Условие: от 500$ пополнений за всё время"
)
