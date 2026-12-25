package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "custom_providers",
    indices = [
        Index(value = ["updatedAt"]),
        Index(value = ["isEnabled"])
    ]
)
data class CustomProviderEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val baseUrl: String,
    val protocol: String,
    val authType: String,
    val customAuthHeaderName: String,
    val customHeadersJson: String,
    val discoveryEndpointOverride: String,
    val chatEndpointOverride: String,
    val streamingEndpointOverride: String,
    val timeoutSeconds: Int,
    val allowInsecureLocalHttp: Boolean,
    val defaultTemperature: Double?,
    val maxOutputTokens: Int,
    val defaultModelId: String,
    val isEnabled: Boolean,
    val lastTestedAt: Long?,
    val lastTestStatus: String,
    val lastTestError: String?,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(
    tableName = "custom_models",
    foreignKeys = [
        ForeignKey(
            entity = CustomProviderEntity::class,
            parentColumns = ["id"],
            childColumns = ["providerId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["providerId"]),
        Index(value = ["providerId", "modelId"], unique = true)
    ]
)
data class CustomModelEntity(
    @PrimaryKey val id: String,
    val providerId: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int?,
    val maxOutputTokens: Int?,
    val supportsTextGeneration: Boolean?,
    val supportsStreaming: Boolean?,
    val supportsToolCalling: Boolean?,
    val supportsJsonOutput: Boolean?,
    val supportsSystemPrompt: Boolean?,
    val compatibilityStatus: String,
    val discoverySource: String,
    val lastTestedAt: Long?,
    val lastTestSummary: String?,
    val detectedResponseFormat: String?,
    val customParametersJson: String,
    val isUserAdded: Boolean,
    val createdAt: Long,
    val updatedAt: Long
)

@Dao
interface CustomProviderDao {
    @Query("SELECT * FROM custom_providers ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<CustomProviderEntity>>

    @Query("SELECT * FROM custom_providers ORDER BY updatedAt DESC")
    suspend fun getAll(): List<CustomProviderEntity>

    @Query("SELECT * FROM custom_providers WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): CustomProviderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CustomProviderEntity)

    @Query("DELETE FROM custom_providers WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM custom_providers")
    suspend fun clearAll()
}

@Dao
interface CustomModelDao {
    @Query("SELECT * FROM custom_models ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<CustomModelEntity>>

    @Query("SELECT * FROM custom_models WHERE providerId = :providerId ORDER BY displayName ASC")
    fun observeForProvider(providerId: String): Flow<List<CustomModelEntity>>

    @Query("SELECT * FROM custom_models WHERE providerId = :providerId ORDER BY displayName ASC")
    suspend fun getForProvider(providerId: String): List<CustomModelEntity>

    @Query("SELECT * FROM custom_models WHERE providerId = :providerId AND modelId = :modelId LIMIT 1")
    suspend fun getByProviderAndModelId(providerId: String, modelId: String): CustomModelEntity?

    @Query("SELECT * FROM custom_models WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): CustomModelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CustomModelEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<CustomModelEntity>)

    @Query("DELETE FROM custom_models WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM custom_models WHERE providerId = :providerId AND isUserAdded = 0")
    suspend fun deleteDiscoveredForProvider(providerId: String)

    @Query("DELETE FROM custom_models")
    suspend fun clearAll()
}
