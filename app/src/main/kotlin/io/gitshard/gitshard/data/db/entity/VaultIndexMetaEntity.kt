package io.gitshard.gitshard.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "vault_index_meta")
data class VaultIndexMetaEntity(
    @PrimaryKey
    val vaultId: String,
    val attachmentsHash: String,
)
