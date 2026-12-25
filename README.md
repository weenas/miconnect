# miconnect

[![Maven Central](https://img.shields.io/maven-central/v/com.weenas/miconnect)](https://central.sonatype.com/artifact/com.weenas/miconnect)

An independent Android Kotlin library (`com.weenas.miconnect`) implementing an audio-only receiver compatible with Xiaomi MiPlay music casting.

## Clean-Room Implementation

This library is a clean-room Kotlin implementation written from wire-level protocol observations and public protocol specifications. It does not copy, link, or derive from any third-party receiver implementation.

## Modules

- `:miconnect` — Standalone Android library (`com.weenas.miconnect`) containing DNS-SD discovery (`_mi-connect._udp.`), TCP `8899` control framing, legacy HMAC-SHA1 and Safety AES-128-CBC mutual authentication, reverse WFD RTSP negotiation, RTP/MPEG-TS AAC-LC demuxing, and `MediaCodec` PCM decoding (`48 kHz` stereo).
- `:sample` — Minimal runnable Android/Android TV receiver application demonstrating discovery, playback via `AudioTrack`, and session lifecycle callbacks.

## Integration

Add Maven Central to your repositories and the library to your app:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("com.weenas:miconnect:0.1.0")
}
```

Implement `MiPlayReceiver.Listener` and start `MiPlayReceiver`:

```kotlin
val receiver = MiPlayReceiver(context, object : MiPlayReceiver.Listener {
    override fun admit(peerIp: String, phoneName: String): Boolean = true
    override fun onConnecting(peerIp: String, phoneName: String) {}
    override fun onFirstMedia(peerIp: String, phoneName: String) {}
    override fun onPcm(pcm: ByteArray, sampleRate: Int) {
        // Feed 16-bit stereo PCM at sampleRate (48000 Hz) to AudioTrack
    }
    override fun onPause() {}
    override fun onResume() {}
    override fun isPlaying(): Boolean = true
    override fun onMetadata(
        title: String?,
        artist: String?,
        album: String?,
        coverArt: ByteArray?,
        durationMs: Long
    ) {}
    override fun onPosition(positionMs: Long) {}
    override fun onRemoteControlsReady() {}
    override fun onVolume(percent: Int) {}
    override fun currentVolume(): Int = 80
    override fun onEnded(peerIp: String, reason: String?) {}
})

receiver.start("Living Room TV")
```

To send remote playback commands back to the sender when `onRemoteControlsReady()` has fired:

```kotlin
receiver.remoteControl(MiPlayReceiver.RemoteCommand.PAUSE)
receiver.remoteControl(MiPlayReceiver.RemoteCommand.NEXT)
```

To stop only the active casting session while keeping discovery and the control listener active:

```kotlin
receiver.stopActiveSession("stopped by receiver")
```

## Requirements & Compatibility

- Android API 23+ (`minSdk = 23`), pure Kotlin (no native C/C++ code).
- Audio-only (`48 kHz` stereo AAC-LC over MPEG-TS / RTP / TCP). Video casting and screen mirroring are out of scope.
- Requires `INTERNET`, `ACCESS_WIFI_STATE`, and `CHANGE_WIFI_MULTICAST_STATE` permissions.

## Building & Testing

```bash
./gradlew :miconnect:testDebugUnitTest :miconnect:lintDebug :sample:assembleDebug
```

## License

MIT License — Copyright (c) 2026 映湾科技 (Weenas). See [LICENSE](LICENSE).
