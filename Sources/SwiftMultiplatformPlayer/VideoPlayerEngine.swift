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
// Modified for SwiftMultiplatform: the shared contract of video playback (platform-bridge spec 8.2). Feature code knows only this.
import SwiftMultiplatformRuntime

/// What to play. `url`: http(s), `content:`, a path, or `asset:` and a name in the app's assets. HLS everywhere, DASH on Android
/// only: there they are told by the address; give `mimeType` when it doesn't end in .m3u8 or .mpd.
public struct MediaSource: Hashable, Sendable {
    public var url: String
    public var headers: [String: String]
    public var startPositionMs: Int64
    public var title: String
    public var mimeType: String
    public var subtitles: [SubtitleFile]
    public init(_ url: String, headers: [String: String] = [:], startPositionMs: Int64 = 0, title: String = "", mimeType: String = "", subtitles: [SubtitleFile] = []) {
        self.url = url; self.headers = headers; self.startPositionMs = startPositionMs; self.title = title; self.mimeType = mimeType; self.subtitles = subtitles
    }
}
/// Subtitles in a file of their own (WebVTT, SubRip, ASS, TTML, by `mimeType`).
public struct SubtitleFile: Hashable, Sendable {
    public var url: String, mimeType: String, language: String, label: String
    public init(_ url: String, mimeType: String = "text/vtt", language: String = "", label: String = "") {
        self.url = url; self.mimeType = mimeType; self.language = language; self.label = label
    }
}

public enum TrackKind: Int, Equatable, Sendable { case video, audio, subtitle }
public struct MediaTrack: Identifiable, Equatable, Sendable {
    public var id: String
    public var kind: TrackKind
    public var label: String
    public var language: String
    public var isSelected: Bool
    public init(id: String, kind: TrackKind, label: String, language: String = "", isSelected: Bool = false) {
        self.id = id; self.kind = kind; self.label = label; self.language = language; self.isSelected = isSelected
    }
}

/// A line of subtitles to show now. libass pictures (ASS, PGS) will come as a second kind of cue with libmpv.
public struct SubtitleCue: Equatable, Sendable {
    public var text: String
    public init(_ text: String) { self.text = text }
}

public enum PlaybackState: Equatable, Sendable { case idle, buffering, playing, paused, ended, failed(String) }

public struct PlaybackSnapshot: Equatable, Sendable {
    public var state: PlaybackState = .idle
    public var positionMs: Int64 = 0
    /// 0 while unknown, and for live streams.
    public var durationMs: Int64 = 0
    public var bufferedMs: Int64 = 0
    public var speed: Float = 1
    public var tracks: [MediaTrack] = []
    public var videoWidth = 0, videoHeight = 0
    public var cues: [SubtitleCue] = []
    public var isMuted = false
    public var isPictureInPicture = false
    public var isFullScreen = false
    public init() {}
    /// True while it plays or waits for data to go on playing: what a play/pause button shows.
    public var isPlayingOrBuffering: Bool { state == .playing || state == .buffering }
    public func tracks(_ kind: TrackKind) -> [MediaTrack] { tracks.filter { $0.kind == kind } }
}

public enum VideoContentMode: Int, Sendable { case fit, fill, stretch }

/// One player. Android has Media3's ExoPlayer, Apple AVPlayer; libmpv is to come for Linux and Windows.
/// All calls are for the main thread.
public protocol VideoPlayerEngine: AnyObject {
    /// Observable: a composable that reads it is composed again when it changes.
    var snapshot: MutableState<PlaybackSnapshot> { get }
    /// Stops what is playing and starts `source`.
    func open(_ source: MediaSource)
    func play()
    func pause()
    func seek(toMs: Int64)
    func setSpeed(_ speed: Float)
    /// Without sound a player doesn't interrupt what else is heard.
    func setMuted(_ muted: Bool)
    /// `id` nil: no subtitles, or the player's own choice for audio and video.
    func selectTrack(_ kind: TrackKind, id: String?)
    var supportsPictureInPicture: Bool { get }
    func enterPictureInPicture()
    /// Hides the system bars and turns a phone to the video's way up.
    func setFullScreen(_ on: Bool)
    /// Lets go of decoders and the media session. The engine can't be used after it.
    func release()
}
public extension VideoPlayerEngine {
    var supportsPictureInPicture: Bool { false }
    func enterPictureInPicture() {}
    func setFullScreen(_ on: Bool) { var s = snapshot.value; s.isFullScreen = on; snapshot.value = s }
    func togglePlayPause() { if snapshot.value.isPlayingOrBuffering { pause() } else { play() } }
    /// Forwards or back, kept inside the video.
    func skip(byMs ms: Int64) { seek(toMs: PlaybackTime.clamped(snapshot.value.positionMs + ms, snapshot.value.durationMs)) }
}
