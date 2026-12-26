package com.matflixtv.app.player

import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.RequiresApi
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player

/**
 * One video surface that moves between views (preview <-> full screen), so the decoder never gets another one. Amlogic decoders
 * lose picture buffers with each new surface until the picture stops (#169), and a new decoder instead left the picture
 * standing for about 2 s, until the stream's next key picture (Thomson, 20 Dec).
 */
@RequiresApi(29)
internal class MovableSurface {
    private val control = SurfaceControl.Builder().setName("matflixtv video").setBufferSize(0, 0).build()
    val surface = Surface(control)
    private var target: SurfaceView? = null
    private var activeCallback: SurfaceHolder.Callback? = null

    fun moveTo(view: SurfaceView) {
        if (target === view && activeCallback != null) {
            if (view.holder.surface?.isValid == true) place(view, view.holder.surfaceFrame.width(), view.holder.surfaceFrame.height())
            return
        }
        detachCallback()
        target = view
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { if (target === view) place(view, width, height) }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (target === view) place(null, 0, 0)
                else {
                    holder.removeCallback(this)
                    if (activeCallback === this) activeCallback = null
                }
            }
        }
        activeCallback = cb
        view.holder.addCallback(cb)
        if (view.holder.surface?.isValid == true) place(view, view.holder.surfaceFrame.width(), view.holder.surfaceFrame.height())
    }

    private fun detachCallback() {
        val prevView = target
        val prevCb = activeCallback
        if (prevView != null && prevCb != null) {
            runCatching { prevView.holder.removeCallback(prevCb) }
        }
        activeCallback = null
    }

    private fun place(view: SurfaceView?, width: Int, height: Int) {
        if (!control.isValid) return
        SurfaceControl.Transaction().use { it.reparent(control, view?.surfaceControl).setBufferSize(control, width, height).setVisibility(control, view != null).apply() }
    }

    fun release() { detachCallback(); target = null; surface.release(); control.release() }

    companion object {
        val needed: Boolean by lazy {
            android.os.Build.VERSION.SDK_INT >= 29 &&
                android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { it.name.contains("amlogic", ignoreCase = true) }
        }
    }
}

/** For a PlayerView whose player draws on a [MovableSurface]: the view mustn't hand over its own surface. */
internal class KeepsSurface(player: Player) : ForwardingPlayer(player) {
    override fun setVideoSurfaceView(surfaceView: SurfaceView?) = Unit
    override fun clearVideoSurfaceView(surfaceView: SurfaceView?) = Unit
}
