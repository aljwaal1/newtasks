package com.aljwaal.newtasks

enum class AlarmSoundMode(
    val storageValue: String,
    val label: String,
    val description: String
) {
    VIBRATE_ONLY(
        storageValue = "vibrate_only",
        label = "بدون صوت مع اهتزاز",
        description = "اهتزاز فقط ويتوقف تلقائيًا."
    ),
    GENTLE_ONCE(
        storageValue = "gentle_once",
        label = "صوت خفيف مرة واحدة مع اهتزاز",
        description = "نغمة قصيرة غير متكررة، وهي الوضع الافتراضي."
    ),
    NORMAL_ALARM(
        storageValue = "normal_alarm",
        label = "صوت منبه عادي مع اهتزاز",
        description = "نغمة واضحة متكررة بحد أقصى 30 ثانية."
    );

    companion object {
        fun fromStorage(value: String?): AlarmSoundMode =
            entries.firstOrNull { it.storageValue == value } ?: GENTLE_ONCE
    }
}
