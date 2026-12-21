package w2t.local

import com.drdisagree.teledrive.core.files.*
import com.drdisagree.teledrive.data.repository.ActiveChannel
import com.drdisagree.teledrive.domain.repository.*
import com.drdisagree.teledrive.domain.usecase.MakeAvailableOfflineUseCase
import com.drdisagree.teledrive.presentation.collection.CollectionViewModel
import com.drdisagree.teledrive.presentation.common.UserNotices
import com.drdisagree.teledrive.presentation.files.FileClipboard
import com.drdisagree.teledrive.presentation.files.FilesViewModel
import com.drdisagree.teledrive.presentation.gallery.GalleryViewModel
import com.drdisagree.teledrive.presentation.platform.*
import com.drdisagree.teledrive.presentation.search.SearchViewModel
import com.drdisagree.teledrive.presentation.transfers.TransfersViewModel
import com.drdisagree.teledrive.presentation.trash.TrashViewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

internal val offlineModule = module {
    single<PlatformCapabilities> { AndroidPlatformCapabilities(get()) }
    single<PendingShare> { AndroidPendingShare() }
    single { w2t.cloud.DriveQueue(get()) }
    single<TransferRepository> { get<w2t.cloud.DriveQueue>() }
    single { w2t.cloud.CloudIndex() }
    single<SyncRepository> { get<w2t.cloud.CloudIndex>() }
    single { FileClipboard() }
    single { UserNotices() }
    single { ActiveChannel(get()) }
    single { MergedFolders() }
    single { MakeAvailableOfflineUseCase(get(), get()) }
    viewModelOf(::DeviceHome)
    viewModelOf(::FilesViewModel)
    viewModelOf(::GalleryViewModel)
    viewModelOf(::SearchViewModel)
    viewModelOf(::CollectionViewModel)
    viewModelOf(::TransfersViewModel)
    viewModelOf(::TrashViewModel)
}
