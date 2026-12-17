package com.stremio.mobile.server

// Experimental reserve for Chromecast. Require spare room after cleanup
// so a nearly full volume cannot cause a repeated restart at one position.
internal object StreamReserve {
    private const val MIB = 1024L * 1024L
    fun low(bytes: Long) = bytes <= 440L * MIB
    // Before the player can seek, a normal cleanup would discard its startup data.
    fun shouldAct(bytes: Long, canResume: Boolean) =
        if (canResume) low(bytes) else bytes <= 320L * MIB

    fun canResume(bytes: Long) = bytes >= 504L * MIB
}
