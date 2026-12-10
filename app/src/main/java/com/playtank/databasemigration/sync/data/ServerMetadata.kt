package com.playtank.databasemigration.sync.data

import androidx.room.ColumnInfo

enum class Availability { IN_STOCK, LOW_STOCK, OUT_OF_STOCK }

// Server-authoritative catalog fields. Remote refreshes may overwrite these freely.
data class ServerMetadata(
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "price_cents") val priceCents: Long,
    @ColumnInfo(name = "availability") val availability: Availability,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    // Increases every time the server changes the catalog fields above.
    @ColumnInfo(name = "remote_version") val remoteVersion: Long,
)
