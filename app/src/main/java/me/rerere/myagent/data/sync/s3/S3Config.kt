package me.rerere.myagent.data.sync.s3

import kotlinx.serialization.Serializable
import me.rerere.myagent.data.sync.BackupItem

@Serializable
data class S3Config(
    val endpoint: String = "",
    val accessKeyId: String = "",
    val secretAccessKey: String = "",
    val bucket: String = "",
    val region: String = "auto",
    val pathStyle: Boolean = true,
    // 备份文件所在的目录（key 前缀），只用于备份；多台设备共用一个 bucket 时各填一个
    // 移植自 rikkahub upstream 8248807a0；本仓默认前缀沿用 myagent_backups
    val path: String = "myagent_backups",
    // Backed-up slices. New installs default to everything; a pre-granular `["DATABASE","FILES"]`
    // still decodes because BackupItem keeps the legacy FILES value, and is expanded on the next
    // write by BackupItem.normalize.
    val items: List<BackupItem> = BackupItem.selectable,
) {
    val host: String
        get() = endpoint
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')

    val isHttps: Boolean
        get() = endpoint.startsWith("https://")

    /** 备份文件的 key 前缀，path 为空时放在 bucket 根下。 */
    fun backupPrefix(): String = path.trim().trim('/').let { if (it.isEmpty()) "" else "$it/" }

    fun bucketUrl(): String {
        return if (pathStyle) {
            "${endpoint.trimEnd('/')}/$bucket"
        } else {
            val scheme = if (isHttps) "https://" else "http://"
            "$scheme$bucket.$host"
        }
    }
}
