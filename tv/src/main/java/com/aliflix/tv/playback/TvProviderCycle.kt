package com.aliflix.tv.playback

import com.aliflix.app.player.PlaybackNavigationPolicy

/** Extracts the top-level provider family from labels like `"CineJoy / Light"` or `"Flixer"`. */
internal fun tvProviderFamily(label: String): String =
    label.substringBefore(" / ").trim().ifBlank { label.trim() }

/**
 * Tracks visited provider families, normalized CDN identities, and one-shot automatic Stage-2
 * refreshes per title/episode so manual "Switch Source" cycles through EVERY distinct stream
 * without ping-ponging across duplicate mirrors and automatic recovery never loops indefinitely.
 */
internal class TvProviderCycleTracker {
    private var ownerKey: String? = null
    private val visitedFamilies = linkedSetOf<String>()
    private val visitedLabels = linkedSetOf<String>()
    private val visitedIdentities = linkedSetOf<String>()
    private val refreshedLabels = mutableSetOf<String>()

    fun ensureOwner(contentKey: String) {
        if (ownerKey != contentKey) {
            ownerKey = contentKey
            visitedFamilies.clear()
            visitedLabels.clear()
            visitedIdentities.clear()
            refreshedLabels.clear()
        }
    }

    fun reset() {
        ownerKey = null
        visitedFamilies.clear()
        visitedLabels.clear()
        visitedIdentities.clear()
        refreshedLabels.clear()
    }

    fun markPlaying(contentKey: String, label: String, streamUrl: String = "") {
        ensureOwner(contentKey)
        val family = tvProviderFamily(label)
        if (family.isNotBlank()) visitedFamilies.add(family)
        if (label.isNotBlank()) visitedLabels.add(label)
        val identity = PlaybackNavigationPolicy.normalizedStreamIdentity(streamUrl)
        if (identity.isNotBlank()) visitedIdentities.add(identity)
    }

    fun hasVisitedIdentity(contentKey: String, streamUrl: String): Boolean {
        ensureOwner(contentKey)
        val identity = PlaybackNavigationPolicy.normalizedStreamIdentity(streamUrl)
        return identity.isNotBlank() && identity in visitedIdentities
    }

    fun nextManualExcludedFamilies(contentKey: String, currentLabel: String?, currentStreamUrl: String = ""): Set<String> {
        ensureOwner(contentKey)
        if (!currentLabel.isNullOrBlank()) {
            markPlaying(contentKey, currentLabel, currentStreamUrl)
        } else if (currentStreamUrl.isNotBlank()) {
            val identity = PlaybackNavigationPolicy.normalizedStreamIdentity(currentStreamUrl)
            if (identity.isNotBlank()) visitedIdentities.add(identity)
        }
        return visitedFamilies.toSet()
    }

    fun canWrapAround(contentKey: String, currentLabel: String?): Boolean {
        ensureOwner(contentKey)
        val currentFamily = currentLabel?.let(::tvProviderFamily).orEmpty()
        return visitedFamilies.any { it.isNotBlank() && it != currentFamily }
    }

    fun wrapAroundForManualSwitch(contentKey: String, currentLabel: String?, currentStreamUrl: String = ""): Set<String> {
        ensureOwner(contentKey)
        val currentFamily = currentLabel?.let(::tvProviderFamily).orEmpty()
        visitedFamilies.clear()
        visitedLabels.clear()
        visitedIdentities.clear()
        if (currentFamily.isNotBlank()) visitedFamilies.add(currentFamily)
        if (!currentLabel.isNullOrBlank()) visitedLabels.add(currentLabel)
        val identity = PlaybackNavigationPolicy.normalizedStreamIdentity(currentStreamUrl)
        if (identity.isNotBlank()) visitedIdentities.add(identity)
        return if (currentFamily.isNotBlank()) setOf(currentFamily) else emptySet()
    }

    /** Returns true at most once per [label] for this title/episode playback session. */
    fun consumeSameProviderRefresh(contentKey: String, label: String): Boolean {
        ensureOwner(contentKey)
        return refreshedLabels.add(label)
    }

    /** Clears same-provider refresh locks after sustained healthy playback so later token expirations recover cleanly. */
    fun resetRefreshHistory(contentKey: String) {
        if (ownerKey == contentKey) refreshedLabels.clear()
    }

    fun visitedFamiliesSnapshot(): Set<String> = visitedFamilies.toSet()
    fun visitedLabelsSnapshot(): Set<String> = visitedLabels.toSet()
    fun visitedIdentitiesSnapshot(): Set<String> = visitedIdentities.toSet()
}
