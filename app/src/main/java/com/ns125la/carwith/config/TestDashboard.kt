package com.ns125la.carwith.config

/**
 * Dashboard sizes used by the debug vehicle switch. These are the resolutions
 * the bike asks us to encode, not the scaled virtual-display size.
 * NS150LA 448×384 is the ConfigCapture size from report 20261210-045819-92b7.
 */
enum class TestDashboard(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val bottomInset: Boolean,
    val badge: String
) {
    NS125LA("ns125la", "NS125LA 小拉", 800, 480, false, "NS125LA"),
    NS150LA("ns150la", "NS150LA 大拉", 448, 384, false, "NS150LA"),
    NWG150("nwg150", "NWG150", 1024, 600, true, "NWG150"),
    NWT150("nwt150", "NWT150", 1024, 600, true, "NWT150");

    val resolutionText: String
        get() = "${width}×${height}"

    companion object {
        fun fromId(id: String?): TestDashboard? {
            if (id.isNullOrBlank()) return null
            return entries.firstOrNull { it.id == id }
        }
    }
}
