package top.wsdx233.r2droid.core.data.db

import androidx.paging.PagingSource
import androidx.room.*

@Entity(
    tableName = "functions",
    indices = [Index(value = ["name"])]
)
data class FunctionEntity(
    @PrimaryKey val addr: Long,
    val name: String,
    val size: Long,
    val nbbs: Int,
    val signature: String
) {
    companion object {
        // Room cache only. An analyzed function can have zero blocks, but never a negative count.
        const val CANDIDATE = -1
    }
}

data class FunctionOverviewRow(
    val addr: Long,
    val size: Long,
    val name: String,
    val nbbs: Int
)

@Dao
interface FunctionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<FunctionEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCandidates(items: List<FunctionEntity>)

    @Query("DELETE FROM functions WHERE nbbs >= 0")
    suspend fun clearAnalyzed()

    @Query("SELECT * FROM functions ORDER BY (addr < 0) ASC, addr ASC")
    fun getPagingSource(): PagingSource<Int, FunctionEntity>

    @Query("SELECT * FROM functions WHERE name LIKE '%' || :query || '%' ESCAPE '\\' ORDER BY (addr < 0) ASC, addr ASC")
    fun search(query: String): PagingSource<Int, FunctionEntity>

    @Query("SELECT addr, size, name, nbbs FROM functions WHERE nbbs >= 0 ORDER BY (addr < 0) ASC, addr ASC")
    suspend fun getOverviewRows(): List<FunctionOverviewRow>

    @Query("DELETE FROM functions")
    suspend fun clearAll()
}
