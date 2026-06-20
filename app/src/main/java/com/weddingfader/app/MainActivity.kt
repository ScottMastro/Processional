package com.weddingfader.app

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.max
import kotlin.math.pow

class MainActivity : AppCompatActivity() {

    // ----- A song in the playlist -----
    data class Song(val uri: Uri, val name: String)

    private val songs = mutableListOf<Song>()
    private var selectedIndex = -1

    private var mediaPlayer: MediaPlayer? = null
    private var preparedUri: Uri? = null
    private var isPlaying = false

    // Loudness is tracked on a 0..1 perceptual scale and converted to amplitude.
    private var currentLoudness = 1f

    private val handler = Handler(Looper.getMainLooper())
    private var fadeRunnable: Runnable? = null

    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private lateinit var prefs: android.content.SharedPreferences

    // ----- Views -----
    private lateinit var songList: ListView
    private lateinit var nowPlaying: TextView
    private lateinit var fadeLabel: TextView
    private lateinit var fadeSeek: SeekBar
    private lateinit var fadeInCheck: CheckBox
    private lateinit var playButton: Button
    private lateinit var fadeButton: Button
    private lateinit var stopButton: Button
    private lateinit var adapter: SongAdapter

    private val pickSongs = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data ?: return@registerForActivityResult
            val uris = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            } else {
                data.data?.let { uris.add(it) }
            }
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) { /* some providers don't grant persistable access */ }
                val name = queryName(uri)
                if (songs.none { it.uri == uri }) songs.add(Song(uri, name))
            }
            if (selectedIndex < 0 && songs.isNotEmpty()) selectedIndex = 0
            persist()
            adapter.notifyDataSetChanged()
            updateUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Keep the screen awake while the operator has the app open.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        prefs = getSharedPreferences("wedding_fader", Context.MODE_PRIVATE)

        songList = findViewById(R.id.songList)
        nowPlaying = findViewById(R.id.nowPlaying)
        fadeLabel = findViewById(R.id.fadeLabel)
        fadeSeek = findViewById(R.id.fadeSeek)
        fadeInCheck = findViewById(R.id.fadeInCheck)
        playButton = findViewById(R.id.playButton)
        fadeButton = findViewById(R.id.fadeButton)
        stopButton = findViewById(R.id.stopButton)

        restore()

        adapter = SongAdapter()
        songList.adapter = adapter
        songList.setOnItemClickListener { _, _, position, _ ->
            selectedIndex = position
            persist()
            adapter.notifyDataSetChanged()
            updateUi()
        }

        findViewById<Button>(R.id.addButton).setOnClickListener { openPicker() }
        playButton.setOnClickListener { onPlay() }
        fadeButton.setOnClickListener { onFadeOut() }
        stopButton.setOnClickListener { stopPlayback() }

        fadeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                updateFadeLabel()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) { persist() }
        })
        fadeInCheck.setOnCheckedChangeListener { _, _ -> persist() }

        updateFadeLabel()
        updateUi()
    }

    // ----- Fade settings -----
    private fun fadeDurationMs(): Long = (fadeSeek.progress + 1) * 1000L
    private fun updateFadeLabel() {
        fadeLabel.text = "Fade length: ${fadeSeek.progress + 1}s"
    }

    // Convert a 0..1 perceptual loudness to a 0..1 amplitude using a -40 dB floor,
    // so the fade sounds smooth and even rather than dropping off a cliff.
    private fun perceptualAmp(loud: Float): Float {
        if (loud <= 0f) return 0f
        if (loud >= 1f) return 1f
        val minDb = -40f
        val db = minDb * (1f - loud)
        return 10.0.pow((db / 20f).toDouble()).toFloat()
    }

    private fun cancelFade() {
        fadeRunnable?.let { handler.removeCallbacks(it) }
        fadeRunnable = null
    }

    private fun startFade(target: Float, durationMs: Long, onComplete: (() -> Unit)? = null) {
        cancelFade()
        val mp = mediaPlayer ?: run { onComplete?.invoke(); return }
        val from = currentLoudness
        if (from == target) { onComplete?.invoke(); return }
        val stepMs = 40L
        val totalSteps = max(1, (durationMs / stepMs).toInt())
        var step = 0
        val r = object : Runnable {
            override fun run() {
                step++
                val frac = step.toFloat() / totalSteps
                currentLoudness = from + (target - from) * frac
                applyVolume(mp)
                if (step >= totalSteps) {
                    currentLoudness = target
                    applyVolume(mp)
                    fadeRunnable = null
                    onComplete?.invoke()
                } else {
                    handler.postDelayed(this, stepMs)
                }
            }
        }
        fadeRunnable = r
        handler.postDelayed(r, stepMs)
    }

    private fun applyVolume(mp: MediaPlayer) {
        val a = perceptualAmp(currentLoudness)
        try { mp.setVolume(a, a) } catch (_: Exception) {}
    }

    // ----- Playback actions -----
    private fun onPlay() {
        if (selectedIndex < 0 || selectedIndex >= songs.size) {
            toast("Pick and select a song first")
            return
        }
        val song = songs[selectedIndex]
        val fadeIn = fadeInCheck.isChecked
        val durMs = fadeDurationMs()

        if (mediaPlayer == null || preparedUri != song.uri) {
            releasePlayer()
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            try {
                mp.setDataSource(this, song.uri)
            } catch (e: Exception) {
                toast("Could not open: ${song.name}")
                mp.release()
                return
            }
            mp.setOnPreparedListener {
                preparedUri = song.uri
                requestFocus()
                currentLoudness = if (fadeIn) 0f else 1f
                applyVolume(it)
                it.start()
                isPlaying = true
                if (fadeIn) startFade(1f, durMs)
                updateUi()
            }
            mp.setOnCompletionListener { onTrackComplete() }
            mp.setOnErrorListener { _, _, _ -> toast("Playback error"); true }
            mediaPlayer = mp
            mp.prepareAsync()
        } else {
            val mp = mediaPlayer!!
            requestFocus()
            if (fadeIn) {
                currentLoudness = 0f
                applyVolume(mp)
            } else {
                currentLoudness = 1f
                applyVolume(mp)
            }
            mp.start()
            isPlaying = true
            if (fadeIn) startFade(1f, durMs)
            updateUi()
        }
    }

    private fun onFadeOut() {
        val mp = mediaPlayer ?: return
        if (!mp.isPlaying) return
        startFade(0f, fadeDurationMs()) {
            try { if (mp.isPlaying) mp.pause() } catch (_: Exception) {}
            isPlaying = false
            abandonFocus()
            updateUi()
        }
    }

    private fun stopPlayback() {
        cancelFade()
        mediaPlayer?.let { mp ->
            try {
                if (mp.isPlaying) mp.pause()
                mp.seekTo(0)
            } catch (_: Exception) {}
            currentLoudness = 1f
            applyVolume(mp)
        }
        isPlaying = false
        abandonFocus()
        updateUi()
    }

    private fun onTrackComplete() {
        cancelFade()
        isPlaying = false
        currentLoudness = 1f
        mediaPlayer?.let {
            try { it.seekTo(0) } catch (_: Exception) {}
            applyVolume(it)
        }
        abandonFocus()
        updateUi()
    }

    // ----- Audio focus -----
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            // Something else (a call, another app) took audio — fade out gracefully.
            if (isPlaying) onFadeOut()
        }
    }

    private fun requestFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
    }

    private fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
    }

    // ----- UI -----
    private fun updateUi() {
        nowPlaying.text = if (selectedIndex in songs.indices) {
            (if (isPlaying) "Now playing: " else "Selected: ") + songs[selectedIndex].name
        } else {
            "No song selected"
        }
        playButton.text = if (isPlaying) "▶  PLAYING" else "▶  PLAY"
    }

    private fun releasePlayer() {
        cancelFade()
        mediaPlayer?.let {
            try { it.reset() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        mediaPlayer = null
        preparedUri = null
    }

    private fun openPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        pickSongs.launch(intent)
    }

    private fun queryName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "Unknown"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
            }
        } catch (_: Exception) {}
        return name
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ----- Persistence -----
    private fun persist() {
        val sb = StringBuilder()
        for (s in songs) sb.append(s.uri).append('\t').append(s.name).append('\n')
        prefs.edit()
            .putString("songs", sb.toString())
            .putInt("selected", selectedIndex)
            .putInt("fade", fadeSeek.progress)
            .putBoolean("fadeIn", fadeInCheck.isChecked)
            .apply()
    }

    private fun restore() {
        fadeSeek.progress = prefs.getInt("fade", 4)
        fadeInCheck.isChecked = prefs.getBoolean("fadeIn", true)
        val raw = prefs.getString("songs", "") ?: ""
        songs.clear()
        for (line in raw.split('\n')) {
            if (line.isBlank()) continue
            val parts = line.split('\t', limit = 2)
            if (parts.size == 2) {
                try { songs.add(Song(Uri.parse(parts[0]), parts[1])) } catch (_: Exception) {}
            }
        }
        selectedIndex = prefs.getInt("selected", if (songs.isNotEmpty()) 0 else -1)
        if (selectedIndex >= songs.size) selectedIndex = if (songs.isNotEmpty()) 0 else -1
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelFade()
        releasePlayer()
        abandonFocus()
    }

    // ----- List adapter -----
    inner class SongAdapter : BaseAdapter() {
        override fun getCount() = songs.size
        override fun getItem(position: Int) = songs[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_song, parent, false)
            val song = songs[position]
            val indicator = view.findViewById<TextView>(R.id.songIndicator)
            val nameView = view.findViewById<TextView>(R.id.songName)
            val removeBtn = view.findViewById<Button>(R.id.removeBtn)

            nameView.text = song.name
            val selected = position == selectedIndex
            view.isActivated = selected
            indicator.text = when {
                selected && isPlaying -> "♪"
                selected -> "›"
                else -> ""
            }
            removeBtn.setOnClickListener {
                val wasSelected = position == selectedIndex
                songs.removeAt(position)
                if (wasSelected) {
                    stopPlayback()
                    releasePlayer()
                    selectedIndex = if (songs.isNotEmpty()) 0 else -1
                } else if (position < selectedIndex) {
                    selectedIndex--
                }
                persist()
                notifyDataSetChanged()
                updateUi()
            }
            return view
        }
    }
}
