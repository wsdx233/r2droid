package top.wsdx233.r2droid.feature.bininfo.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.wsdx233.r2droid.core.data.db.AppDatabase
import top.wsdx233.r2droid.core.data.db.FunctionEntity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ProgressiveFunctionWriteTest {
    @Test
    fun switchingDuringAnInsertRollsItBackAndTheNewWriterCanCommit() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val database = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try {
            val dao = database.functionDao()
            val baseline = FunctionEntity(16, "baseline", 16, 1, "")
            dao.insertAll(listOf(baseline))
            val generation = AtomicInteger(0)
            val inserted = CompletableDeferred<Unit>()
            val switched = CompletableDeferred<Unit>()
            withTimeout(5_000) {
                val pending = async {
                    database.updateActiveFunctionRows({ generation.get() == 0 }) {
                        dao.insertAll(listOf(baseline.copy(addr = 32, name = "abandoned")))
                        inserted.complete(Unit)
                        switched.await()
                    }
                }
                inserted.await()
                generation.incrementAndGet()
                switched.complete(Unit)
                pending.await()
            }
            assertEquals(listOf(16L), dao.getOverviewRows().map { it.addr })

            database.updateActiveFunctionRows({ generation.get() == 1 }) {
                dao.clearAll()
                dao.insertAll(listOf(baseline.copy(addr = 48, name = "current")))
            }
            assertEquals(listOf(48L), dao.getOverviewRows().map { it.addr })
        } finally {
            database.close()
        }
    }
}
