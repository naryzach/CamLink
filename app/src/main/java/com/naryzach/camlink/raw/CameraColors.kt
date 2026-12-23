package com.naryzach.camlink.raw

/**
 * How Canon's sensors see color: from XYZ in daylight to the camera's red, green and blue, times 10000. Measured by Adobe for its DNG
 * Converter and collected by LibRaw. DNG and GPR files bring their own.
 */
object CameraColors {
    private val R6 = intArrayOf(8293, -1611, -1132, -4759, 12711, 2275, -1013, 2415, 5509)
    private val R6_MARK_II = intArrayOf(9539, -2795, -1224, -4175, 11998, 2458, -465, 1755, 6048)
    private val R10 = intArrayOf(9269, -2012, -1107, -3990, 11762, 2527, -569, 2093, 4913)
    private val EOS_90D = intArrayOf(11498, -3759, -1516, -5073, 12954, 2349, -892, 1867, 6118)
    private val EOS_250D = intArrayOf(9079, -1923, -1236, -4677, 12454, 2492, -922, 2319, 5565)
    private val M200 = intArrayOf(10463, -2173, -1437, -4856, 12635, 2482, -1216, 2915, 7237)
    private val M50 = intArrayOf(8532, -701, -1167, -4095, 11879, 2508, -797, 2424, 7010)
    private val G7X = intArrayOf(11629, -5713, -914, -2706, 11090, 1842, -206, 1225, 5515)

    private val TABLE = mapOf(
        "R1" to intArrayOf(9020, -2275, -1209, -4916, 12856, 2284, -923, 1953, 5928),
        "R3" to intArrayOf(9423, -2839, -1195, -4532, 12377, 2415, -483, 1374, 5276),
        "R5" to intArrayOf(9766, -2953, -1254, -4276, 12116, 2433, -437, 1336, 5131),
        "R5 C" to intArrayOf(9766, -2953, -1254, -4276, 12116, 2433, -437, 1336, 5131),
        "R5 MARK II" to intArrayOf(9396, -2598, -1207, -4408, 12296, 2369, -505, 1575, 6077),
        "R6" to R6,
        "R6 MARK II" to R6_MARK_II,
        "R6 MARK III" to intArrayOf(8309, -1786, -1095, -4851, 12736, 2353, -956, 1911, 5534),
        "R7" to intArrayOf(10424, -3138, -1300, -4221, 11938, 2584, -547, 1658, 6183),
        "R8" to R6_MARK_II,
        "R10" to R10,
        "R50" to R10,
        "R50 V" to intArrayOf(9089, -1810, -1209, -4294, 12116, 2454, -498, 1862, 4923),
        "R100" to intArrayOf(8230, -1515, -1032, -4179, 12005, 2454, -649, 2076, 4711),
        "R" to intArrayOf(8293, -1789, -1094, -5025, 12925, 2327, -1199, 2769, 6108),
        "RA" to intArrayOf(22880, -11531, -2223, -2034, 10469, 1809, 316, 1401, 5769),
        "RP" to intArrayOf(8608, -2097, -1178, -5425, 13265, 2383, -1149, 2238, 5680),
        "1D X MARK III" to intArrayOf(8971, -2022, -1242, -5405, 13249, 2380, -1280, 2483, 6072),
        "90D" to EOS_90D,
        "M6 MARK II" to EOS_90D,
        "250D" to EOS_250D, "200D II" to EOS_250D, "REBEL SL3" to EOS_250D, "KISS X10" to EOS_250D,
        "850D" to EOS_250D, "REBEL T8I" to EOS_250D, "KISS X10I" to EOS_250D,
        "M50" to M50, "KISS M" to M50,
        "M50 MARK II" to M200, "KISS M2" to M200, "KISS M MARK II" to M200, "M200" to M200,
        "G5 X MARK II" to G7X,
        "G7 X MARK III" to G7X,
        "SX70 HS" to intArrayOf(18285, -8907, -1951, -1845, 10688, 1323, 364, 1101, 5139),
        "V1" to intArrayOf(12600, -4747, -2027, -6110, 15868, -29, 110, 479, 6011),
    )

    /** [model] is what the camera calls itself, such as "Canon EOS R6m2". A camera too new for the table gets the colors of a close relative. */
    fun find(model: String?): DoubleArray {
        val row = TABLE[shortName(model.orEmpty())] ?: R6_MARK_II
        return DoubleArray(9) { row[it] / 10000.0 }
    }

    internal fun shortName(model: String): String = model.trim().uppercase()
        .removePrefix("CANON").trim()
        .removePrefix("EOS").removePrefix("POWERSHOT").trimStart('-', ' ')
        .replace(Regex("(?<=[A-Z0-9])M2$"), " MARK II").replace(Regex("(?<=[A-Z0-9])M3$"), " MARK III")
        .replace(Regex("^(KISS) MARK II$"), "$1 M MARK II")
        .replace(Regex(" +"), " ")
}
