package io.github.dualkey.core

/** Explicit share is independent of IME focus, not a background clipboard reader. */
object SharedHistoryPolicy {
    fun accepts(text: String, enabled: Boolean, unlocked: Boolean, sensitive: Boolean): Boolean =
        enabled && unlocked && ClipboardPrivacy.retain(text,sensitive)
}