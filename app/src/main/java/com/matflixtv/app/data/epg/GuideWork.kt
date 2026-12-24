package com.matflixtv.app.data.epg

import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

/** Settings › TV guide › Background updates set to High: guide work runs at normal priority (sooner, may stutter playback). */
@Volatile var guideWorkHigh = false

/** Players loading or showing a stream. High never applies while one is: on slower boxes it took video away (alpha 1.3). */
private val playersActive = java.util.concurrent.atomic.AtomicInteger()
private val guideThreads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
private fun guidePriority() = if (guideWorkHigh && playersActive.get() == 0) Thread.NORM_PRIORITY else 4
/** A player started (+1) or stopped (-1) a stream; running guide work drops to background priority at once. */
fun guidePlayer(delta: Int) { playersActive.addAndGet(delta); guideThreads.forEach { it.priority = guidePriority() } }

private val guidePool = Executors.newFixedThreadPool(2) { r ->
    // Java priority 4 is Android's background nice level (10).
    Thread(r, "guide-work").apply { priority = 4; isDaemon = true; guideThreads += this }
}
/**
 * Guide imports and matching (minutes of parsing and regexes on a TV box) run here, below normal priority, so a playing
 * stream always gets the CPU first: at full priority on every core they made playback stutter on slower boxes.
 * Two threads, so a rematch after a playlist edit isn't stuck behind a running import.
 */
// Each task takes the current setting, so a change applies to the next piece of work, not only after a restart.
val GuideWork = java.util.concurrent.Executor { r -> guidePool.execute { Thread.currentThread().priority = guidePriority(); r.run() } }
    .asCoroutineDispatcher()
