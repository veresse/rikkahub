package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** 主动消息规则增加“待重新绑定”标记，避免绑定失效时被静默关闭。 */
val Migration_35_36 = object : Migration(35, 36) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE auto_chat_rules ADD COLUMN needs_rebind INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE auto_chat_rules ADD COLUMN last_error TEXT")
    }
}
