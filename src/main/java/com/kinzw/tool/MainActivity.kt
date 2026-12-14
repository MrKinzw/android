package com.kinzw.tool

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.Effect
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.*
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val red = Color.rgb(237, 20, 36)
    private lateinit var status: TextView
    private lateinit var pick: Button
    private lateinit var share: Button
    private lateinit var fps: RadioGroup
    private lateinit var hdr: Switch
    private var result: Uri? = null

    private fun box(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = 48f; setStroke(3, red) }
    private fun label(t: String, size: Float) = TextView(this).apply {
        text = t; textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, 24, 0, 24)
    }
    private fun button(t: String, action: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; setTextColor(Color.WHITE); background = box(red); setOnClickListener { action() }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        status = label("اختر فيديو", 16f)
        pick = button("اختر الفيديو وابدأ") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*"), 1)
        }
        share = button("مشاركة الملف") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4")
                .putExtra(Intent.EXTRA_STREAM, result).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
        }.apply { visibility = View.GONE }
        fps = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL; gravity = Gravity.CENTER
            for (v in listOf(0, 30, 60, 120)) addView(RadioButton(context).apply {
                id = v + 1; text = if (v == 0) "same" else "$v"; setTextColor(Color.WHITE)
            })
            check(1)
        }
        hdr = Switch(this).apply { text = "احتفظ بـ HDR"; isChecked = true; setTextColor(Color.WHITE) }
        val insta = button("  @up_6") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://instagram.com/up_6")))
        }.apply {
            background = box(Color.rgb(70, 5, 10))
            val logo = getDrawable(R.drawable.insta)!!.apply { setBounds(0, 0, 72, 72) }
            setCompoundDrawables(logo, null, null, null); setPadding(48, 0, 48, 0)
            animate().setDuration(0).start()
        }
        android.animation.ObjectAnimator.ofFloat(insta, View.ALPHA, 1f, 0.55f).apply {
            duration = 900; repeatMode = android.animation.ValueAnimator.REVERSE
            repeatCount = android.animation.ValueAnimator.INFINITE; start()
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(56, 56, 56, 56)
            addView(label("KinzwTool", 36f))
            for (v in listOf(fps, hdr, pick, status, share)) addView(v)
            addView(label("", 16f)); addView(insta)
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true; fitsSystemWindows = true
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.BLACK, Color.rgb(56, 0, 8)))
            addView(column)
        })
    }

    override fun onActivityResult(request: Int, code: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (code == RESULT_OK) try { convert(uri) } catch (e: Exception) { done("فشلت المعالجة: ${e.message}") }
    }

    private fun done(message: String) {
        status.text = message; pick.isEnabled = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun convert(uri: Uri) {
        val info = MediaMetadataRetriever().apply { setDataSource(this@MainActivity, uri) }
        fun meta(key: Int) = info.extractMetadata(key)?.toIntOrNull() ?: 0
        val w = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val h = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        val turned = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
        val transfer = if (android.os.Build.VERSION.SDK_INT >= 30) meta(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER) else 0
        info.release()
        val keep = hdr.isChecked && (transfer == 6 || transfer == 7)

        val video = mutableListOf<Effect>()
        val short = minOf(w, h)
        if (short > 1080) video += Presentation.createForHeight((if (turned) w else h) * 1080 / short / 2 * 2)
        val rate = fps.checkedRadioButtonId - 1
        if (rate > 0) video += FrameDropEffect.createDefaultFrameDropEffect(rate.toFloat())
        val mixer = ChannelMixingAudioProcessor().apply {
            putChannelMixingMatrix(ChannelMixingMatrix.create(1, 2))
            putChannelMixingMatrix(ChannelMixingMatrix.create(2, 2))
        }
        val audio = listOf<AudioProcessor>(mixer, SonicAudioProcessor().apply { setOutputSampleRateHz(48000) })
        val item = EditedMediaItem.Builder(MediaItem.fromUri(uri)).setEffects(Effects(audio, video)).build()
        val composition = Composition.Builder(EditedMediaItemSequence(item))
            .experimentalSetForceAudioTrack(true)
            .setHdrMode(if (keep) Composition.HDR_MODE_KEEP_HDR else Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val mid = File(cacheDir, "encoded.mp4")
        val out = File(cacheDir, "ready.mp4")
        val encoder = DefaultEncoderFactory.Builder(this)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(18_000_000).build()).build()
        val transformer = Transformer.Builder(this)
            .setVideoMimeType(if (keep) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoder)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(c: Composition, r: ExportResult) {
                    thread {
                        val message = try {
                            Patcher.patch(mid, out)
                            val saved = save(out)
                            runOnUiThread { result = saved; share.visibility = View.VISIBLE }
                            "تم وانحفظ في الاستوديو (${if (keep) "HDR" else "SDR"})"
                        } catch (e: Exception) { "فشلت المعالجة: ${e.message}" }
                        runOnUiThread { done(message) }
                    }
                }
                override fun onError(c: Composition, r: ExportResult, e: ExportException) {
                    done("فشل الترميز: ${e.errorCodeName}")
                }
            }).build()
        pick.isEnabled = false; share.visibility = View.GONE
        status.text = "جاري المعالجة... خل التطبيق مفتوح"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mid.delete()
        transformer.start(composition, mid.path)
    }

    private fun save(file: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "KinzwTool_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/KinzwTool")
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
        contentResolver.openOutputStream(uri)!!.use { to -> file.inputStream().use { it.copyTo(to) } }
        return uri
    }
}
