package ru.neroops

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.neroops.data.local.DiaryDb

@RunWith(AndroidJUnit4::class)
class MigrationTest {
    @get:Rule
    val helper =
        MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), DiaryDb::class.java)

    @Test
    fun reportCacheIsAdditiveAndKeepsInFlightAndDependentOperations() {
        val name = "migration-${UUID.randomUUID()}"
        helper.createDatabase(name, 1).apply {
            execSQL(
                """INSERT INTO operations
                (profile,target,kind,body,id,baseVersion,createdAt,phase,attempts,retryAt,uncertain)
                VALUES('owner','entry','CREATE','original','parent',0,100,'SENDING',1,0,1)"""
            )
            execSQL(
                """INSERT INTO operations
                (profile,target,kind,body,id,baseVersion,createdAt,phase,attempts,retryAt,uncertain,afterId,fileId)
                VALUES('owner','entry','UPLOAD','','child',0,101,'PENDING',0,0,0,'parent','file')"""
            )
            close()
        }
        helper.runMigrationsAndValidate(name, 2, true, DiaryDb.REPORT_CACHE).apply {
            query("SELECT id,phase,afterId,uncertain FROM operations ORDER BY createdAt").use {
                assertEquals(2, it.count)
                assertTrue(it.moveToFirst())
                assertEquals("SENDING", it.getString(1))
                assertEquals(1, it.getInt(3))
                assertTrue(it.moveToNext())
                assertEquals("parent", it.getString(2))
            }
            query("SELECT * FROM reports").use { assertEquals(0, it.count) }
            execSQL(
                """INSERT INTO profiles
                (id,address,login,petId,petJson,catalog,zone,writable,session,active,halted,attempts,retryAt)
                VALUES('owner','https://host','test','pet','{}','[]','UTC',1,'session',1,0,2,456)"""
            )
            execSQL(
                """INSERT INTO reports(profile,period,loadedAt,summary) VALUES('owner','day',123,'{}')"""
            )
            close()
        }
        helper.runMigrationsAndValidate(name, 3, true, DiaryDb.RATE_LIMIT).apply {
            query("SELECT attempts,retryAt,blockedUntil FROM profiles WHERE id='owner'").use {
                assertTrue(it.moveToFirst())
                assertEquals(2, it.getInt(0))
                assertEquals(456, it.getLong(1))
                assertEquals(0, it.getLong(2))
            }
            query("SELECT * FROM operations").use { assertEquals(2, it.count) }
            query("SELECT * FROM reports").use { assertEquals(1, it.count) }
            close()
        }
        helper.runMigrationsAndValidate(name, 4, true, DiaryDb.WALK_TIMER).apply {
            query("SELECT * FROM walk_drafts").use { assertEquals(0, it.count) }
            query("SELECT * FROM operations").use { assertEquals(2, it.count) }
            query("SELECT * FROM profiles").use { assertEquals(1, it.count) }
            close()
        }
        InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(name)
    }
}
