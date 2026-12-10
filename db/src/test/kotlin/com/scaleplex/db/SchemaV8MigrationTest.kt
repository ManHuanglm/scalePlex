package com.scaleplex.db

import org.junit.Test
import java.io.File
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * V7 → V8 增量迁移：`trade_push_raw` 增加 `proto`/`frame_type`，新增 `arts_device_publish`。
 *
 * 现场数据库是长期演进的 v7 库，必须验证升级**不丢旧留档**、旧行拿到合理默认值。
 * 这里手工构造成 v7 形态（SchemaV1~V7 + `user_version=7` + 一条旧帧），再由 [Database]
 * 正常触发迁移，等价于用户升级后首次启动。
 */
class SchemaV8MigrationTest {

    @Test
    fun `migrates v7 to v8 keeping raw rows`() {
        val f = File.createTempFile("scaleplex-v8-", ".db").apply { delete() }
        try {
            Class.forName("org.sqlite.JDBC")
            DriverManager.getConnection("jdbc:sqlite:${f.absolutePath}").use { c ->
                c.autoCommit = false
                SchemaV1.apply(c)
                SchemaV2.apply(c)
                SchemaV3.apply(c)
                SchemaV4.apply(c)
                SchemaV5.apply(c)
                SchemaV6.apply(c)
                SchemaV7.apply(c)
                SchemaV1.seedDefaults(c)
                c.createStatement().use { st ->
                    st.executeUpdate(
                        "INSERT INTO trade_push_raw (ts,source_ip,source_port,payload_hex,parsed) " +
                            "VALUES (1,'10.0.0.9',2305,'AA BB',0)",
                    )
                    st.executeUpdate("PRAGMA user_version = 7")
                }
                c.commit()
            }

            Database(f).use { db ->
                db.withDb { c ->
                    val cols = c.query("PRAGMA table_info(trade_push_raw)") {
                        it.getString("name").lowercase()
                    }.toSet()
                    assertTrue("proto" in cols, "V8 应补 proto 列")
                    assertTrue("frame_type" in cols, "V8 应补 frame_type 列")

                    val rows = c.query("SELECT source_ip,proto,frame_type FROM trade_push_raw") {
                        Triple(it.getString(1), it.getString(2), it.getString(3))
                    }
                    assertEquals(1, rows.size, "旧留档不能丢")
                    assertEquals("10.0.0.9", rows[0].first)
                    assertEquals("TCP", rows[0].second, "旧行 proto 默认 TCP")
                    assertEquals("", rows[0].third)

                    assertEquals(
                        0, c.query("SELECT count(*) FROM arts_device_publish") { it.getInt(1) }[0],
                    )
                    val version = c.createStatement().executeQuery("PRAGMA user_version")
                        .use { it.getInt(1) }
                    assertEquals(8, version)
                }
            }
        } finally {
            f.delete()
            File("$f-wal").delete()
            File("$f-shm").delete()
        }
    }

    @Test
    fun `applying v8 twice is idempotent`() {
        val f = File.createTempFile("scaleplex-v8-idem-", ".db").apply { delete() }
        try {
            Database(f).close()
            // 第二次打开会再次走 migrate()（user_version 已是 8，不应重复 ALTER 报错）
            Database(f).use { db ->
                db.withDb { c ->
                    val cols = c.query("PRAGMA table_info(trade_push_raw)") {
                        it.getString("name").lowercase()
                    }.toSet()
                    assertTrue("proto" in cols)
                }
            }
        } finally {
            f.delete()
            File("$f-wal").delete()
            File("$f-shm").delete()
        }
    }
}
