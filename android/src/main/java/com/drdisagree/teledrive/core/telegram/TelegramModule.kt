package com.drdisagree.teledrive.core.telegram

import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val telegramModule = module {
    // The inherited graph never gets a session permit. Only AccountSession creates an opted-in client.
    single<TelegramClient> { TdLibTelegramClient(get(), get(), get()) }
    singleOf(::TelegramPacer)
}
