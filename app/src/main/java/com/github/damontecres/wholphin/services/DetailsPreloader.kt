package com.github.damontecres.wholphin.services

import android.content.Context
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.size.Size
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.Person
import com.github.damontecres.wholphin.ui.components.logoUrl
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Loads the images shown on the first screen of a details page (backdrop, logo, first people)
 * before the page is shown, so it appears all at once instead of images popping in one by one
 */
@Singleton
class DetailsPreloader
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val imageUrlService: ImageUrlService,
        private val backdropService: BackdropService,
    ) {
        /**
         * Waits at most [PRELOAD_TIMEOUT] so a slow server never blocks the page for long
         */
        suspend fun preload(
            item: BaseItem,
            people: List<Person> = emptyList(),
        ) {
            withTimeoutOrNull(PRELOAD_TIMEOUT) {
                coroutineScope {
                    launch { backdropService.preload(item) }
                    (listOf(logoUrl(imageUrlService, item)) + people.take(PRELOAD_PEOPLE).map { it.imageUrl })
                        .filterNotNull()
                        .distinct()
                        .forEach { url ->
                            launch {
                                // Decoded at full (server-scaled) size, so the cards' smaller requests hit the memory cache
                                context.imageLoader.execute(
                                    ImageRequest
                                        .Builder(context)
                                        .data(url)
                                        .size(Size.ORIGINAL)
                                        .build(),
                                )
                            }
                        }
                }
            }
        }
    }

private val PRELOAD_TIMEOUT = 2.seconds

// About as many people cards as fit on screen
private const val PRELOAD_PEOPLE = 12
