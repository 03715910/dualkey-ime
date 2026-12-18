package io.github.dualkey.core

/** Letter events with known side bits win; side-less keyboards fall back to their Shift
 * down/up events, and generic Shift alone behaves like Left. A missing key-up never
 * makes an unshifted letter literal: the letter event must report Shift. */
class PhysicalShiftLetters {
    private val down = mutableMapOf<Int, Int>()
    fun setDown(device: Int, left: Boolean, pressed: Boolean) {
        val bit = if (left) 1 else 2
        val previous = down[device] ?: 0
        val mask = if (pressed) previous or bit else previous and bit.inv()
        if (mask == 0) down.remove(device) else down[device] = mask
    }
    fun reset() = down.clear()

    fun literal(device: Int, character: Int, shifted: Boolean, left: Boolean, right: Boolean): Char? {
        if (!shifted && !left && !right) { down.remove(device); return null }
        if (character !in 'a'.code..'z'.code && character !in 'A'.code..'Z'.code) return null
        val known = (if (left) 1 else 0) or (if (right) 2 else 0)
        val side = if (known != 0) known else down[device] ?: 0
        return if (side == 2) character.toChar().lowercaseChar() else character.toChar().uppercaseChar()
    }
}