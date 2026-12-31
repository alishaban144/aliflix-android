package com.aliflix.tv.playback

/** Extracts the top-level provider family from labels like `"CineJoy / Light"` or `"Flixer"`. */
internal fun tvProviderFamily(label: String): String =
    label.substringBefore(" / ").trim().ifBlank { label.trim() }

/**
 * Tracks visited provider families and one-shot automatic Stage-2 refreshes per title/episode
 * so manual "Switch Source" cycles through EVERY available provider family without ping-ponging
 * and automatic recovery never loops indefinitely on the same provider.
 */
internal class TvProviderCycleTracker {
    private var ownerKey: String? = null
    private val visitedFamilies = linkedSetOf<String>()
    private val visitedLabels = linkedSetOf<String>()
    private val refreshedLabels = mutableSetOf<String>()

    fun ensureOwner(contentKey: String) {
        if (ownerKey != contentKey) {
            ownerKey = contentKey
            visitedFamilies.clear()
            visitedLabels.clear()
            refreshedLabels.clear()
        }
    }

    fun reset() {
        ownerKey = null
        visitedFamilies.clear()
        visitedLabels.clear()
        refreshedLabels.clear()
    }

    fun markPlaying(contentKey: String, label: String) {
        ensureOwner(contentKey)
        val family = tvProviderFamily(label)
        if (family.isNotBlank()) visitedFamilies.add(family)
        if (label.isNotBlank()) visitedLabels.add(label)
    }

    fun nextManualExcludedFamilies(contentKey: String, currentLabel: String?): Set<String> {
        ensureOwner(contentKey)
        if (!currentLabel.isNullOrBlank()) {
            markPlaying(contentKey, currentLabel)
        }
        return visitedFamilies.toSet()
    }

    fun canWrapAround(contentKey: String, currentLabel: String?): Boolean {
        ensureOwner(contentKey)
        val currentFamily = currentLabel?.let(::tvProviderFamily).orEmpty()
        return visitedFamilies.any { it.isNotBlank() && it != currentFamily }
    }

    fun wrapAroundForManualSwitch(contentKey: String, currentLabel: String?): Set<String> {
        ensureOwner(contentKey)
        val currentFamily = currentLabel?.let(::tvProviderFamily).orEmpty()
        visitedFamilies.clear()
        visitedLabels.clear()
        if (currentFamily.isNotBlank()) visitedFamilies.add(currentFamily)
        if (!currentLabel.isNullOrBlank()) visitedLabels.add(currentLabel)
        return if (currentFamily.isNotBlank()) setOf(currentFamily) else emptySet()
    }

    /** Returns true at most once per [label] for this title/episode playback session. */
    fun consumeSameProviderRefresh(contentKey: String, label: String): Boolean {
        ensureOwner(contentKey)
        return refreshedLabels.add(label)
    }

    fun visitedFamiliesSnapshot(): Set<String> = visitedFamilies.toSet()
    fun visitedLabelsSnapshot(): Set<String> = visitedLabels.toSet()
}
