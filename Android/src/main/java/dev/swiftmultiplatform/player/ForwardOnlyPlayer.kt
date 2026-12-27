/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
// Modified for SwiftMultiplatform: the player a media session gets when nothing outside the app may go back in the video.
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.swiftmultiplatform.player

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession

/** Refuses every way back: media keys, Assistant, the notification and other apps' controllers all come through the session's player. */
internal class ForwardOnlyPlayer(player: Player) : ForwardingPlayer(player) {
    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon().removeAll(*refused).build()
    override fun isCommandAvailable(command: Int) = command !in refused && super.isCommandAvailable(command)
    override fun seekBack() {}
    override fun seekToPrevious() {}
    override fun seekToPreviousMediaItem() {}
    override fun seekToDefaultPosition() {}
    override fun seekToDefaultPosition(mediaItemIndex: Int) {}
    override fun seekTo(positionMs: Long) { if (positionMs >= currentPosition) super.seekTo(positionMs) }
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (mediaItemIndex == currentMediaItemIndex && positionMs >= currentPosition) super.seekTo(mediaItemIndex, positionMs)
    }

    /** What a controller is told it may do: the buttons for the rest don't show. The player underneath reports its own commands. */
    class Callback(private val goesBack: () -> Boolean) : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(commands(goesBack())).build()
    }

    companion object {
        fun commands(goesBack: Boolean): Player.Commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.let { if (goesBack) it else it.buildUpon().removeAll(*refused).build() }
        // Another item, or the same one again, would start from the beginning.
        private val refused = intArrayOf(Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
    }
}
