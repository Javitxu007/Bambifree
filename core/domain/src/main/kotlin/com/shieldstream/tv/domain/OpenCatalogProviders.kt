package com.shieldstream.tv.domain

/** Preconfigured finders are restricted to the verified open-movie catalog. */
object OpenCatalogProviders {
    val groups = listOf(
        setOf(SourceProvider.TORRENTIO),
        setOf(SourceProvider.PEERFLIX),
        setOf(SourceProvider.THEPIRATEBAY, SourceProvider.KNABEN, SourceProvider.NYAA),
    )
    val supported = groups.flatten().toSet()
    fun label(provider: SourceProvider): String = when (provider) {
        SourceProvider.TORRENTIO -> "Torrentio"
        SourceProvider.PEERFLIX -> "Peerflix"
        SourceProvider.THEPIRATEBAY -> "The Pirate Bay"
        SourceProvider.KNABEN -> "Knaben"
        SourceProvider.NYAA -> "Nyaa"
        else -> provider.name
    }
    fun groupName(group: Set<SourceProvider>) = label(group.first())
    fun toggle(current: Set<SourceProvider>, group: Set<SourceProvider>): Set<SourceProvider> =
        if (group.all { it in current }) current - group else current + group
}
