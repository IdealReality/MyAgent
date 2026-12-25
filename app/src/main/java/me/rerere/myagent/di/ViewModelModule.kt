package me.rerere.myagent.di

import me.rerere.myagent.ui.pages.assistant.AssistantVM
import me.rerere.myagent.ui.pages.assistant.detail.AssistantDetailVM
import me.rerere.myagent.ui.pages.backup.BackupVM
import me.rerere.myagent.ui.pages.chat.ChatDrawerVM
import me.rerere.myagent.ui.pages.chat.ChatVM
import me.rerere.myagent.ui.pages.debug.DebugVM
import me.rerere.myagent.ui.pages.developer.DeveloperVM
import me.rerere.myagent.ui.pages.favorite.FavoriteVM
import me.rerere.myagent.ui.pages.search.SearchVM
import me.rerere.myagent.ui.pages.history.HistoryVM
import me.rerere.myagent.ui.pages.stats.StatsVM
import me.rerere.myagent.ui.pages.imggen.ImgGenVM
import me.rerere.myagent.ui.pages.videogen.VideoGenVM
import me.rerere.myagent.ui.pages.extensions.PromptVM
import me.rerere.myagent.ui.pages.extensions.QuickMessagesVM
import me.rerere.myagent.ui.pages.extensions.skills.SkillDetailVM
import me.rerere.myagent.ui.pages.extensions.plugins.PluginsVM
import me.rerere.myagent.ui.pages.extensions.skills.SkillsVM
import me.rerere.myagent.ui.pages.extensions.workspace.WorkspaceDetailVM
import me.rerere.myagent.ui.pages.extensions.workspace.WorkspaceVM
import me.rerere.myagent.ui.pages.setting.GenerationLimitsViewModel
import me.rerere.myagent.ui.pages.setting.SettingVM
// P2-32 ssh hosts page
import me.rerere.myagent.ui.pages.setting.SettingSshViewModel
import me.rerere.myagent.ui.pages.setting.browser.SettingBrowserViewModel
import me.rerere.myagent.ui.pages.setting.embedding.EmbeddingModelViewModel
import me.rerere.myagent.ui.pages.setting.locallm.SettingLocalLlmViewModel
import me.rerere.myagent.ui.pages.share.handler.ShareHandlerVM
import me.rerere.myagent.ui.pages.translator.TranslatorVM
import me.rerere.myagent.ui.pages.setting.doctor.DoctorViewModel
import me.rerere.myagent.ui.pages.setting.scheduledjobs.ScheduledJobsViewModel
import me.rerere.myagent.workflow.ui.WorkflowsViewModel
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

val viewModelModule = module {
    viewModel<ChatVM> { params ->
        ChatVM(
            id = params.get(),
            context = get(),
            settingsStore = get(),
            conversationRepo = get(),
            chatService = get(),
            filesManager = get(),
            favoriteRepository = get(),
            usageLedger = get(),
        )
    }
    viewModelOf(::ChatDrawerVM)
    viewModelOf(::SettingVM)
    viewModelOf(::DebugVM)
    viewModelOf(::DeveloperVM)
    viewModelOf(::HistoryVM)
    viewModelOf(::AssistantVM)
    viewModel<AssistantDetailVM> {
        AssistantDetailVM(
            id = it.get(),
            settingsStore = get(),
            filesManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            // P2-24 — read-only: the sub-agent archive folder picker.
            folderRepository = get(),
        )
    }
    viewModelOf(::TranslatorVM)
    viewModel<ShareHandlerVM> {
        ShareHandlerVM(
            text = it.get(),
            settingsStore = get(),
        )
    }
    viewModelOf(::BackupVM)
    viewModelOf(::ImgGenVM)
    viewModelOf(::VideoGenVM)
    viewModelOf(::PromptVM)
    viewModelOf(::QuickMessagesVM)
    viewModel<PluginsVM> {
        PluginsVM(registry = get())
    }

    viewModel<SkillsVM> {
        SkillsVM(
            context = get(),
            skillManager = get(),
            urlImporter = get(),
        )
    }
    viewModelOf(::SkillDetailVM)
    viewModelOf(::WorkspaceVM)
    viewModel<WorkspaceDetailVM> {
        WorkspaceDetailVM(
            id = it.get(),
            repository = get(),
            terminalSessionManager = get(),
        )
    }
    viewModelOf(::FavoriteVM)
    viewModelOf(::SearchVM)
    viewModelOf(::StatsVM)
    viewModelOf(::WorkflowsViewModel)
    viewModelOf(::ScheduledJobsViewModel)
    viewModelOf(::DoctorViewModel)
    viewModelOf(::SettingBrowserViewModel)
    viewModelOf(::GenerationLimitsViewModel)
    // P2-32 ssh hosts page
    viewModelOf(::SettingSshViewModel)

    // Phase 22A: parameterised by LocalRuntime — one VM instance per provider tile.
    viewModel<SettingLocalLlmViewModel> { params ->
        SettingLocalLlmViewModel(
            runtime = params.get(),
            context = get(),
            prefs = get(),
            httpClient = get(),
            settingsStore = get(),
            hfApi = get(),
        )
    }

    viewModelOf(::EmbeddingModelViewModel)
}
