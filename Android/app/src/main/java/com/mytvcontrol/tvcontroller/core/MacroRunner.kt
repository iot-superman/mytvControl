package com.mytvcontrol.tvcontroller.core

import kotlinx.coroutines.delay

/** 巨集流程與桌面版相同：要開 App（App 欄或 open:）時先喚醒，再依序（重複）執行步驟。 */
suspend fun runMacro(
    macro: Macro,
    key: suspend (String) -> Unit,
    launchApp: suspend (String) -> Unit,
    log: (String) -> Unit,
    loadWaitMs: Long = 10_000,
) {
    val steps = parseSteps(macro.steps) // 先檢查完，避免做到一半才發現打錯字
    if (macro.app.isEmpty() && steps.isEmpty()) throw TvException("「${macro.name}」還沒有內容")
    val gapMs = (macro.gap * 1000).toLong()
    if (macro.app.isNotEmpty() || steps.any { it is Step.Open }) {
        log("喚醒電視")
        key("wake")
        delay(gapMs)
    }
    if (macro.app.isNotEmpty()) {
        log("開啟 ${macro.app}，等待 ${loadWaitMs / 1000} 秒")
        launchApp(macro.app)
        delay(loadWaitMs)
    }
    for (round in 1..macro.repeat) {
        if (macro.repeat > 1) log("第 $round/${macro.repeat} 次")
        for (step in steps) {
            when (step) {
                is Step.Open -> {
                    log("開啟 ${step.target}")
                    launchApp(step.target)
                    delay(gapMs)
                }
                is Step.Wait -> {
                    log("等待 ${step.seconds} 秒")
                    delay((step.seconds * 1000).toLong())
                }
                is Step.Press -> {
                    log("按鍵 ${step.key}")
                    key(step.key)
                    delay(gapMs)
                }
            }
        }
    }
}
