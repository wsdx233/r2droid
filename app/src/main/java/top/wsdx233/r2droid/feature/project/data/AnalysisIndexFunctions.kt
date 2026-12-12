package top.wsdx233.r2droid.feature.project.data

import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.wsdx233.r2droid.core.data.db.FunctionEntity
import top.wsdx233.r2droid.core.data.db.FunctionOverviewRow

private const val DISPLAY_NAME = "coalesce(e.name, f.name)"
private const val DISPLAY_SIZE = "coalesce(e.size, f.size)"
private const val VISIBLE_FUNCTIONS =
    " FROM functions f LEFT JOIN edit_function_overrides e ON e.address = f.addr WHERE coalesce(e.deleted, 0) = 0"
private const val ADDRESS_ORDER = " ORDER BY (f.addr < 0), f.addr"

internal fun AnalysisIndex.functionPages(query: String): PagingSource<Int, FunctionEntity> =
    FunctionPages(this, query).also { trackPages(it) }

/** Read on IO. Candidates belong in the function list, but not in the analyzed overview. */
internal fun AnalysisIndex.functionOverview(): List<FunctionOverviewRow> = access<List<FunctionOverviewRow>> { db ->
    db.rawQuery(
        "SELECT f.addr, $DISPLAY_SIZE, $DISPLAY_NAME, f.blocks$VISIBLE_FUNCTIONS AND f.blocks >= 0$ADDRESS_ORDER",
        null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(FunctionOverviewRow(cursor.getLong(0), cursor.getLong(1), cursor.getString(2), cursor.getInt(3)))
            }
        }
    }
}.orEmpty()

private class FunctionPages(private val index: AnalysisIndex, query: String) : PagingSource<Int, FunctionEntity>() {
    private val pattern = if (query.isBlank()) null else buildString(query.length + 2) {
        append('%')
        for (character in query) {
            if (character == '%' || character == '_' || character == '\\') append('\\')
            append(character)
        }
        append('%')
    }
    private val from = if (pattern == null) VISIBLE_FUNCTIONS else "$VISIBLE_FUNCTIONS AND $DISPLAY_NAME LIKE ? ESCAPE '\\'"
    private val countSql = "SELECT count(*)$from"
    private val pageSql = "SELECT f.addr, $DISPLAY_NAME, $DISPLAY_SIZE, f.blocks, f.signature$from$ADDRESS_ORDER LIMIT ? OFFSET ?"
    // Accessed under AnalysisIndex's lock; writes invalidate this generation of the source.
    private var itemCount = -1

    override val jumpingSupported: Boolean get() = true

    override fun getRefreshKey(state: PagingState<Int, FunctionEntity>): Int? {
        val anchor = state.anchorPosition ?: return null
        val firstOffset = if (state.config.enablePlaceholders) 0 else state.pages.firstOrNull()?.prevKey ?: 0
        return (firstOffset + anchor - state.config.initialLoadSize / 2).coerceAtLeast(0)
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, FunctionEntity> = withContext(Dispatchers.IO) {
        if (invalid) return@withContext LoadResult.Invalid()
        val page = index.access { db ->
            if (itemCount < 0) {
                itemCount = db.compileStatement(countSql).use { statement ->
                    if (pattern != null) statement.bindString(1, pattern)
                    statement.simpleQueryForLong().toInt()
                }
            }
            val key = params.key ?: 0
            // A key is an offset; for Prepend it is the exclusive end of the requested page.
            val offset = when (params) {
                is LoadParams.Refresh -> key.coerceAtMost((itemCount - params.loadSize).coerceAtLeast(0))
                is LoadParams.Prepend -> (key - params.loadSize).coerceAtLeast(0)
                is LoadParams.Append -> key
            }
            val limit = if (params is LoadParams.Prepend) key - offset else minOf(params.loadSize, itemCount - offset)
            val data = if (limit == 0) emptyList() else {
                val limitArg = limit.toString()
                val offsetArg = offset.toString()
                val args = if (pattern == null) arrayOf(limitArg, offsetArg) else arrayOf(pattern, limitArg, offsetArg)
                db.rawQuery(pageSql, args).use { cursor ->
                    buildList(limit) {
                        while (cursor.moveToNext()) {
                            add(FunctionEntity(cursor.getLong(0), cursor.getString(1), cursor.getLong(2), cursor.getInt(3), cursor.getString(4)))
                        }
                    }
                }
            }
            val end = offset + data.size
            LoadResult.Page(
                data = data,
                prevKey = offset.takeIf { it > 0 },
                nextKey = end.takeIf { data.isNotEmpty() && it < itemCount },
                itemsBefore = offset,
                itemsAfter = itemCount - end
            )
        }
        when {
            invalid -> LoadResult.Invalid()
            page != null -> page
            // Unlike invalidation, an access failure must not endlessly regenerate the same source.
            else -> LoadResult.Error(IllegalStateException("Analysis index is unavailable"))
        }
    }
}
