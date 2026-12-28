package com.drone.fpvviewer

import android.annotation.SuppressLint
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private val droneHost = "192.168." + "4.50"
    private val groundUrl = "http://" + "192.168." + "4.2/"
    private val cmdPort = 5601
    private val videoPort = 5600

    private var decoder: MediaCodec? = null
    private var videoSocket: DatagramSocket? = null
    private val beaconExecutor = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var running = true
    @Volatile private var zoomRatio = 1.0f

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this)
        val surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)

        val webView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    view?.evaluateJavascript(
                        "document.documentElement.style.background='transparent';" +
                        "document.body.style.background='transparent';" +
                        "var c=document.getElementById('cameraStream');if(c)c.style.display='none';",
                        null
                    )
                }
            }
            loadUrl(groundUrl)
        }

        val zoomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val outBtn = Button(this@MainActivity).apply {
                text = "-"
                setOnClickListener { changeZoom(-0.5f) }
            }
            val inBtn = Button(this@MainActivity).apply {
                text = "+"
                setOnClickListener { changeZoom(0.5f) }
            }
            addView(outBtn)
            addView(inBtn)
        }

        val zoomParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        )

        root.addView(surfaceView)
        root.addView(webView)
        root.addView(zoomPanel, zoomParams)
        setContentView(root)

        startHelloBeacon()
    }
    private fun startHelloBeacon() {
        beaconExecutor.scheduleAtFixedRate({
            sendUdpCommand("HELLO")
        }, 0L, 1000L, TimeUnit.MILLISECONDS)
    }

    private fun changeZoom(step: Float) {
        val next = ((zoomRatio + step) * 10f).toInt() / 10f
        zoomRatio = next.coerceIn(1.0f, 4.0f)
        Thread {
            sendUdpCommand("ZOOM:$zoomRatio")
        }.start()
    }

    private fun sendUdpCommand(text: String) {
        try {
            DatagramSocket().use { sock ->
                val data = text.toByteArray()
                val dst = InetAddress.getByName(droneHost)
                sock.send(DatagramPacket(data, data.size, dst, cmdPort))
            }
        } catch (_: Exception) {
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        try {
            val fmt = MediaFormat.createVideoFormat("video/avc", 1280, 720)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            val dec = MediaCodec.createDecoderByType("video/avc")
            dec.configure(fmt, holder.surface, null, 0)
            dec.start()
            decoder = dec
            startVideoReceiver(dec)
        } catch (_: Exception) {
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopDecoder()
    }

    private fun startVideoReceiver(dec: MediaCodec) {
        Thread {
            try {
                val sock = DatagramSocket(videoPort).apply {
                    receiveBufferSize = 262144
                }
                videoSocket = sock
                val rxBuf = ByteArray(1500)
                val info = MediaCodec.BufferInfo()

                var curFrameId = -1
                var expectedParts = 0
                var parts: Array<ByteArray?> = emptyArray()
                var receivedParts = 0

                while (running && !sock.isClosed) {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    sock.receive(pkt)
                    if (pkt.length <= 8) continue

                    val bb = ByteBuffer.wrap(pkt.data, 0, pkt.length)
                    val fId = bb.int
                    val partIdx = bb.short.toInt() and 0xFFFF
                    val partCount = bb.short.toInt() and 0xFFFF
                    if (partCount <= 0 || partIdx >= partCount) continue

                    if (fId != curFrameId) {
                        curFrameId = fId
                        expectedParts = partCount
                        parts = arrayOfNulls(partCount)
                        receivedParts = 0
                    }

                    if (parts[partIdx] == null) {
                        val chunk = ByteArray(pkt.length - 8)
                        System.arraycopy(pkt.data, 8, chunk, 0, chunk.size)
                        parts[partIdx] = chunk
                        receivedParts++
                    }

                    if (receivedParts == expectedParts) {
                        val assembled = ByteArrayOutputStream()
                        for (p in parts) {
                            if (p != null) assembled.write(p)
                        }
                        feedDecoder(dec, assembled.toByteArray(), info)
                        curFrameId = -1
                    }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun feedDecoder(dec: MediaCodec, frame: ByteArray, info: MediaCodec.BufferInfo) {
        val inIdx = dec.dequeueInputBuffer(5000L)
        if (inIdx >= 0) {
            val inBuf = dec.getInputBuffer(inIdx)
            if (inBuf != null) {
                inBuf.clear()
                inBuf.put(frame)
                dec.queueInputBuffer(inIdx, 0, frame.size, System.nanoTime() / 1000L, 0)
            }
        }
        var outIdx = dec.dequeueOutputBuffer(info, 0L)
        while (outIdx >= 0) {
            dec.releaseOutputBuffer(outIdx, true)
            outIdx = dec.dequeueOutputBuffer(info, 0L)
        }
    }

    private fun stopDecoder() {
        videoSocket?.close()
        videoSocket = null
        try { decoder?.stop() } catch (_: Exception) {}
        try { decoder?.release() } catch (_: Exception) {}
        decoder = null
    }

    override fun onDestroy() {
        running = false
        beaconExecutor.shutdownNow()
        stopDecoder()
        super.onDestroy()
    }
}
