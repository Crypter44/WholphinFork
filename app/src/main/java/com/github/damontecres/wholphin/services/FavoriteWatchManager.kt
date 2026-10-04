package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.data.model.BaseItem
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.playStateApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles toggling media as favorited or watched
 *
 * Favorites are used as a watchlist, so video items are unfavorited once they are watched
 */
@Singleton
class FavoriteWatchManager
    @Inject
    constructor(
        private val api: ApiClient,
        private val datePlayedService: DatePlayedService,
    ) {
        suspend fun setWatched(
            itemId: UUID,
            played: Boolean,
        ): UserItemDataDto {
            datePlayedService.invalidate(itemId)
            return if (played) {
                val userData = api.playStateApi.markPlayedItem(itemId).content
                removeFromWatchlistIfPlayed(itemId) ?: userData
            } else {
                api.playStateApi.markUnplayedItem(itemId).content
            }
        }

        suspend fun setFavorite(
            itemId: UUID,
            favorite: Boolean,
        ): UserItemDataDto =
            if (favorite) {
                api.userLibraryApi.markFavoriteItem(itemId).content
            } else {
                api.userLibraryApi.unmarkFavoriteItem(itemId).content
            }

        /**
         * Removes the item from the watchlist (unfavorites it) if it is a watchlist type and has been played.
         * For an episode, its series is also checked, so a series is removed once all of its episodes are watched.
         *
         * Errors are logged rather than thrown, so this never fails the caller's own request.
         *
         * @return the updated user data for [itemId] if it was removed, otherwise null
         */
        suspend fun removeFromWatchlistIfPlayed(itemId: UUID): UserItemDataDto? =
            try {
                val item = api.userLibraryApi.getItem(itemId).content
                if (item.type !in WATCHLIST_TYPES) {
                    null
                } else {
                    val result =
                        if (item.userData?.played == true && item.userData?.isFavorite == true) {
                            Timber.i("Removing watched item %s from watchlist", itemId)
                            api.userLibraryApi.unmarkFavoriteItem(itemId).content
                        } else {
                            null
                        }
                    if (item.type == BaseItemKind.EPISODE) {
                        item.seriesId?.let { removeFromWatchlistIfPlayed(it) }
                    }
                    result
                }
            } catch (ex: Exception) {
                Timber.w(ex, "Error removing %s from watchlist", itemId)
                null
            }

        suspend fun removeContinueWatching(item: BaseItem) {
        }

        companion object {
            /**
             * Types that are removed from the watchlist when watched. People, music, channels, etc are left alone.
             */
            private val WATCHLIST_TYPES =
                setOf(
                    BaseItemKind.MOVIE,
                    BaseItemKind.SERIES,
                    BaseItemKind.SEASON,
                    BaseItemKind.EPISODE,
                    BaseItemKind.VIDEO,
                )
        }
    }
