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
// Modified for SwiftMultiplatform: the Kotlin half of DeviceMedia.swift.
package dev.swiftmultiplatform.player

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display

/** What the device decodes, passes on over HDMI and shows: a line each, parts with tabs between. */
object DeviceMedia {
    /** Read once: decoders don't change while an app runs. */
    private val decoders: List<String> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.flatMap { info ->
            info.supportedTypes.mapNotNull { mime ->
                // A decoder a maker described wrongly throws here; the others still count.
                runCatching { line(info, mime) }.getOrNull()
            }
        }
    }

    @JvmStatic fun describe(context: Context): String = (decoders + passThrough(context).map { "pass\t$it" } + hdr(context).map { "hdr\t$it" } +
        "memory\t${context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 0}").joinToString("\n")

    private fun line(info: MediaCodecInfo, mime: String): String {
        val able = info.getCapabilitiesForType(mime)
        val video = able.videoCapabilities
        val profiles = able.profileLevels.joinToString(",") { "${it.profile}:${it.level}" }
        return listOf("decoder", info.name, mime.lowercase(), if (isSoftware(info)) 0 else 1, video?.supportedWidths?.upper ?: 0,
            video?.supportedHeights?.upper ?: 0, able.audioCapabilities?.maxInputChannelCount ?: 0, profiles).joinToString("\t")
    }

    /** Android 10 says so; before that Android's own software decoders are known by their names. */
    private fun isSoftware(info: MediaCodecInfo) = if (Build.VERSION.SDK_INT >= 29) info.isSoftwareOnly
        else info.name.startsWith("OMX.google.", ignoreCase = true) || info.name.startsWith("c2.android.", ignoreCase = true)

    /** Sound the HDMI output takes undecoded; none while headphones or Bluetooth have the sound, which take only decoded sound. */
    private fun passThrough(context: Context): List<String> {
        val outputs = context.getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return emptyList()
        if (outputs.any { it.type in beforeHdmi }) return emptyList()
        val encodings = outputs.filter { it.type in hdmi }.flatMap { it.encodings.toList() }.toSet()
        return buildList {
            if (AudioFormat.ENCODING_AC3 in encodings) add("audio/ac3")
            if (AudioFormat.ENCODING_E_AC3 in encodings) add("audio/eac3")
            if (AudioFormat.ENCODING_DTS in encodings) add("audio/vnd.dts")
            if (AudioFormat.ENCODING_DTS_HD in encodings) add("audio/vnd.dts.hd")
            if (AudioFormat.ENCODING_DOLBY_TRUEHD in encodings) add("audio/true-hd")
        }
    }
    private val hdmi = setOf(AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, /* TYPE_HDMI_EARC, Android 12 */ 29)
    private val beforeHdmi = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET, /* TYPE_BLE_HEADSET, Android 12 */ 26)

    private fun hdr(context: Context): List<String> {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return emptyList()
        @Suppress("DEPRECATION")
        val types = if (Build.VERSION.SDK_INT >= 34) display.mode.supportedHdrTypes else display.hdrCapabilities?.supportedHdrTypes
        return types?.toList().orEmpty().mapNotNull {
            when (it) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "dolbyVision"
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> "hdr10"
                Display.HdrCapabilities.HDR_TYPE_HLG -> "hlg"
                /* HDR_TYPE_HDR10_PLUS, Android 10 */ 4 -> "hdr10Plus"
                else -> null
            }
        }
    }
}
