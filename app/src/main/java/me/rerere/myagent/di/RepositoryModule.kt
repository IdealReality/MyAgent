package me.rerere.myagent.di

import android.content.Context
import me.rerere.myagent.data.files.FileFolders
import me.rerere.myagent.data.files.FilesManager
import me.rerere.myagent.data.files.SkillManager
import me.rerere.myagent.data.repository.ConversationRepository
import me.rerere.myagent.data.repository.FavoriteRepository
import me.rerere.myagent.data.repository.FolderRepository
import me.rerere.myagent.data.repository.FilesRepository
import me.rerere.myagent.data.repository.GenMediaRepository
import me.rerere.myagent.data.repository.MemoryRepository
import me.rerere.myagent.data.repository.WorkspaceRepository
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import org.koin.dsl.module
import java.io.File

val repositoryModule = module {
    single {
        ConversationRepository(get(), get(), get(), get(), get(), get(), get(), get())
    }

    single {
        FolderRepository(get(), get())
    }

    single {
        MemoryRepository(get())
    }

    single {
        GenMediaRepository(get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        val context: Context = get()
        WorkspaceManager(
            baseDir = File(context.filesDir, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            ),
            // 同一份挂载表既用于 PRoot 的 -b 参数, 也用于文件工具的路径解析, 避免两处漂移
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.SKILLS).apply { mkdirs() },
                    target = "/skills",
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                    target = "/tool_outputs",
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                    target = "/upload",
                ),
                // 应用自己的 Room 库目录（my_agent + -wal/-shm）。挂进 rootfs 后
                // workspace_shell 可以直接 `sqlite3 /app-db/my_agent 'SELECT ...'`，
                // 也能用 workspace_read_file 读 `/app-db/*`。
                // PRoot 的 -b 没有只读语义，所以这条路径是可写的：只读约定由
                // WorkspaceReminderTransformer 的提示词约束，写入前先拷到 /workspace。
                WorkspaceBindMount(
                    source = File(context.applicationInfo.dataDir, "databases").apply { mkdirs() },
                    target = "/app-db",
                ),
            ),
        )
    }

    single {
        RootfsInstaller(get())
    }

    single {
        WorkspaceRepository(get(), get(), get(), get(), get())
    }

    single {
        me.rerere.myagent.data.repository.VmRepository(get(), get(), get())
    }

    single {
        FilesManager(get(), get(), get())
    }

    single {
        SkillManager(get(), get())
    }
}
