package com.example.core

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.example.R
import com.example.data.DownloadEntity

/**
 * Locale-safe message container. Holds a string resource ID + optional arguments
 * so UI layers and services always resolve text in the active app language.
 */
data class UiText(
    @param:StringRes val resId: Int,
    val args: List<Any> = emptyList()
) {
    fun resolve(context: Context): String {
        return if (args.isEmpty()) {
            context.getString(resId)
        } else {
            context.getString(resId, *args.toTypedArray())
        }
    }

    @Composable
    fun asString(): String {
        return if (args.isEmpty()) {
            stringResource(resId)
        } else {
            stringResource(resId, *args.toTypedArray())
        }
    }
}

object EngineErrorMapper {
    fun toUiText(error: Throwable): UiText {
        val raw = "${error::class.java.simpleName}: ${error.message.orEmpty()}".lowercase()
        return when {
            raw.contains("unsatisfiedlink") || raw.contains("libpython") ->
                UiText(R.string.err_native_engine)
            raw.contains("unable to resolve host") || raw.contains("network is unreachable") ||
                raw.contains("timed out") || raw.contains("connection") ->
                UiText(R.string.err_network)
            raw.contains("private video") || raw.contains("video unavailable") ||
                raw.contains("not available") ->
                UiText(R.string.err_unavailable)
            raw.contains("sign in") || raw.contains("login") || raw.contains("cookies") ->
                UiText(R.string.err_login_required)
            raw.contains("unsupported url") ->
                UiText(R.string.err_unsupported_url)
            raw.contains("no space") || raw.contains("enospc") ->
                UiText(R.string.err_no_space)
            raw.contains("ffmpeg") || raw.contains("merger") ->
                UiText(R.string.err_ffmpeg)
            else -> {
                val detail = error.message?.take(140)?.takeIf { it.isNotBlank() }
                if (detail != null) {
                    UiText(R.string.err_with_detail, listOf(detail))
                } else {
                    UiText(R.string.err_unknown)
                }
            }
        }
    }
}

@Composable
fun formatLabelOf(format: AvailableFormat): String {
    return when {
        format.isAudioOnly -> stringResource(R.string.audio_only_m4a)
        format.isDirectStream -> stringResource(
            R.string.format_direct_video,
            (format.sourceExt ?: format.extension).uppercase()
        )
        format.height != null -> stringResource(R.string.format_video_height_mp4, format.height)
        else -> stringResource(R.string.format_best_mp4)
    }
}

@Composable
fun formatDetailOf(format: AvailableFormat): String {
    return when {
        format.isDirectStream -> stringResource(
            R.string.format_detail_direct,
            (format.sourceExt ?: format.extension).uppercase()
        )
        format.isPreset -> stringResource(R.string.format_detail_preset)
        format.isAudioOnly -> stringResource(R.string.format_detail_audio_m4a)
        format.isFallbackBestVideo -> stringResource(R.string.format_detail_merge)
        else -> buildList {
            add("MP4")
            val src = format.sourceExt?.uppercase()?.takeIf { it.isNotBlank() && it != "MP4" }
            if (src != null) add(stringResource(R.string.format_detail_source, src))
            if (format.needsMerge) add(stringResource(R.string.format_detail_merge_tag))
        }.joinToString(" • ")
    }
}

/**
 * Resolves a localized format label for persisted Room rows (even rows saved
 * before a language switch) using language-independent entity fields.
 */
@Composable
fun entityFormatLabel(entity: DownloadEntity): String {
    if (entity.isAudioOnly) return stringResource(R.string.audio_only_m4a)
    val heightMatch = Regex("""(\d{3,4})p""").find(entity.formatLabel)
        ?: Regex("""video_(\d{3,4})_""").find(entity.formatId)
    val height = heightMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
    return if (height != null) {
        stringResource(R.string.format_video_height_mp4, height)
    } else {
        stringResource(R.string.format_best_mp4)
    }
}
