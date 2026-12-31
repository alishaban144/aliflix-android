package com.aliflix.app.player

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** A failed candidate cannot win. When [awaitLoserCleanup] is false, the winner
 * returns immediately while cancelled losers release resources asynchronously. */
internal suspend fun <T : Any> firstSuccessful(
    candidates: List<suspend () -> T>,
    parallelism: Int = 2,
    awaitLoserCleanup: Boolean = true,
): T = supervisorScope {
    require(candidates.isNotEmpty())
    val results = Channel<Result<T>>(candidates.size)
    val slots = Semaphore(parallelism.coerceAtLeast(1))
    val jobs = candidates.map { candidate -> launch {
        val result = try { Result.success(slots.withPermit { candidate() }) }
        catch (error: Exception) { ensureActive(); Result.failure(error) }
        results.send(result)
    } }
    var won = false
    try {
        var lastFailure: Throwable? = null
        repeat(candidates.size) {
            val result = results.receive()
            result.getOrNull()?.let { won = true; return@supervisorScope it }
            lastFailure = result.exceptionOrNull()
        }
        throw checkNotNull(lastFailure)
    } finally {
        jobs.forEach(Job::cancel)
        if (awaitLoserCleanup || !won) {
            withContext(NonCancellable) { jobs.joinAll() }
        }
        results.close()
    }
}

/**
 * Races [candidates] like [firstSuccessful], but when the first playable winner has a known
 * resolution below [highQualityThreshold] and other candidates are still in flight, waits up to
 * [graceWindowMs] for a higher-resolution candidate before settling on the best winner observed.
 * Winners at or above [highQualityThreshold] (or with unknown height `<= 0`) return immediately.
 */
internal suspend fun <T : Any> firstSuccessfulWithQualityGrace(
    candidates: List<suspend () -> T>,
    parallelism: Int = 2,
    awaitLoserCleanup: Boolean = true,
    graceWindowMs: Long = 0L,
    qualityScore: (T) -> Int = { 0 },
    highQualityThreshold: Int = 1080,
): T {
    if (graceWindowMs <= 0L || candidates.size <= 1) {
        return firstSuccessful(candidates, parallelism, awaitLoserCleanup)
    }
    return supervisorScope {
        require(candidates.isNotEmpty())
        val results = Channel<Result<T>>(candidates.size)
        val slots = Semaphore(parallelism.coerceAtLeast(1))
        val jobs = candidates.map { candidate ->
            launch {
                val result = try { Result.success(slots.withPermit { candidate() }) }
                catch (error: Exception) { ensureActive(); Result.failure(error) }
                results.send(result)
            }
        }
        var best: T? = null
        var bestScore = 0
        try {
            var remaining = candidates.size
            var lastFailure: Throwable? = null
            while (remaining > 0 && best == null) {
                val result = results.receive()
                remaining--
                val value = result.getOrNull()
                if (value != null) {
                    best = value
                    bestScore = qualityScore(value)
                } else {
                    lastFailure = result.exceptionOrNull()
                }
            }
            val firstWinner = best ?: throw checkNotNull(lastFailure)
            if (remaining > 0 && bestScore in 1 until highQualityThreshold) {
                withTimeoutOrNull(graceWindowMs) {
                    while (remaining > 0 && bestScore < highQualityThreshold) {
                        val next = results.receive()
                        remaining--
                        val value = next.getOrNull() ?: continue
                        val score = qualityScore(value)
                        if (score > bestScore) {
                            best = value
                            bestScore = score
                        }
                    }
                }
            }
            best
        } finally {
            jobs.forEach(Job::cancel)
            if (awaitLoserCleanup || best == null) {
                withContext(NonCancellable) { jobs.joinAll() }
            }
            results.close()
        }
    }
}
