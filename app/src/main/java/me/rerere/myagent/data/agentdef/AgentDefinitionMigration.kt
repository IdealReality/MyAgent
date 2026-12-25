package me.rerere.myagent.data.agentdef

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * v1 → v2: drop the per-expert `skills` column.
 *
 * Skills are no longer a per-assistant/per-expert enable set — every installed skill is
 * reachable through `skill_search` / `use_skill` — so the column has no reader left. SQLite
 * before 3.35 (every Android version this app supports: `minSdk = 26`) has no
 * `ALTER TABLE … DROP COLUMN`, so the standard rebuild applies: create the new shape, copy
 * every surviving column, swap the table, recreate the indices.
 *
 * The row data is user-owned (the expert library), which is why this is a real migration and
 * not a destructive recreate.
 */
internal val AgentDefinitionMigration_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `agent_definitions_new` (
                `id` TEXT NOT NULL,
                `name` TEXT NOT NULL,
                `description` TEXT NOT NULL,
                `system_prompt` TEXT NOT NULL,
                `model_id` TEXT,
                `enabled` INTEGER NOT NULL,
                `local_tools` TEXT,
                `disabled_local_tools` TEXT,
                `mcp_servers` TEXT,
                `slug` TEXT,
                `token_budget` INTEGER,
                `created_at_ms` INTEGER NOT NULL,
                `updated_at_ms` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `agent_definitions_new`
                (`id`, `name`, `description`, `system_prompt`, `model_id`, `enabled`,
                 `local_tools`, `disabled_local_tools`, `mcp_servers`, `slug`,
                 `token_budget`, `created_at_ms`, `updated_at_ms`)
            SELECT `id`, `name`, `description`, `system_prompt`, `model_id`, `enabled`,
                   `local_tools`, `disabled_local_tools`, `mcp_servers`, `slug`,
                   `token_budget`, `created_at_ms`, `updated_at_ms`
            FROM `agent_definitions`
            """.trimIndent()
        )
        db.execSQL("DROP TABLE `agent_definitions`")
        db.execSQL("ALTER TABLE `agent_definitions_new` RENAME TO `agent_definitions`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_agentdef_name` ON `agent_definitions` (`name`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_agentdef_slug` ON `agent_definitions` (`slug`)")
    }
}
