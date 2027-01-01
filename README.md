# Swift Multiplatform Player

[![License: Apache 2.0](https://img.shields.io/badge/license-Apache_2.0-blue)](LICENSE)
![State: experimental](https://img.shields.io/badge/state-experimental-orange)

Video with the system's own players, AVPlayer on Apple and Media3 on Android, for [Swift Multiplatform](https://github.com/CubanAzcuy/swift-multiplatform).

> [!WARNING]
> **Vibe coded and highly experimental.** Almost all of this code was written by AI, directed by one person. It is not ready for real products:
> expect bugs, missing parts and changes that break your code without notice.

```swift
import SwiftMultiplatformPlayer

@Composable
func Film(source: MediaSource) {
    let player = rememberVideoPlayer(
        options: PlayerOptions(
            mediaSession: true,
            backgroundPlayback: false,
            pictureInPicture: true
        )
    )
    LaunchedEffect(ObjectIdentifier(player)) { _ in
        player.open(source)
    }
    VideoPlayer(
        engine: player,
        modifier: Modifier.empty
            .fillMaxWidth()
            .height(232)
    )
}
```

- **Controls** in Compose, subtitles, full screen, picture in picture, and the lock screen's buttons.
- **Lists of videos:** `VideoPlayerPool` shares a few players among many rows.
- **Linux** and more formats are in [swift-multiplatform-video](https://github.com/CubanAzcuy/swift-multiplatform-video), which brings larger players along.

## Add it to an app

```swift
.package(url: "https://github.com/CubanAzcuy/swift-multiplatform-player.git", branch: "main")
```

The product is `SwiftMultiplatformPlayer`. On Android its Kotlin half, with Media3, comes along by itself.


## Test

```sh
swift test -j 3
```

To work on several of these repos at once, put them side by side under their own names and set `SWIFT_MULTIPLATFORM_LOCAL` to that folder. Without it the
neighbours come from GitHub.

## License

[Apache License 2.0](LICENSE).

[NOTICE](NOTICE) says what comes from where; the license texts are in [LICENSES](LICENSES).

Want to help? See [Contributing](CONTRIBUTING.md).
