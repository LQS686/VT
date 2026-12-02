package io.vt.container

/** Number of :gN process slots and helpers shared by manager/guest code. */
object SlotConfig {
    const val MAX_SLOTS = 4
    private val SLOT_SUFFIX = Regex(""":g(\d+)$""")

    fun slotFromProcessName(name: String?): Int? {
        if (name.isNullOrBlank()) return null
        val match = SLOT_SUFFIX.find(name) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it in 0 until MAX_SLOTS }
    }
}