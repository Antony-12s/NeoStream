package com.neostream.ex5lab
import android.app.Activity
import android.opengl.GLES30.*
import android.os.Bundle
import android.util.Log
import android.view.*
import com.neostream.app.engine.*
import java.nio.ByteBuffer

class Bench : Activity(), SurfaceHolder.Callback {
    @Volatile private var worker: Thread? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra("vsync",false)) {
            checkCadence()
            return
        }
        val view = SurfaceView(this)
        view.holder.setFixedSize(1920,1080)
        view.holder.addCallback(this)
        setContentView(view)
    }
    private fun checkCadence() {
        val ch = Choreographer.getInstance()
        val rates = intArrayOf(24,25,30,60)
        val due = LongArray(rates.size)
        val counts = IntArray(rates.size)
        var start = 0L
        var ticks = 0
        ch.postFrameCallback(object : Choreographer.FrameCallback {
            override fun doFrame(now: Long) {
                if (isFinishing || isDestroyed) return
                if (start == 0L) start = now
                if (now - start >= 10_000_000_000L) {
                    Log.i("Ex5Lab","CADENCE periodNs=${now-start} callbacks=$ticks rates=${rates.toList()} counts=${counts.toList()}")
                    return
                }
                ticks++
                for (i in rates.indices) {
                    if (now + 8_333_333L >= due[i]) {
                        counts[i]++
                        due[i] = FrameSlots.nextDue(due[i],now,rates[i])
                    }
                }
                ch.postFrameCallback(this)
            }
        })
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        worker = Thread { runTest(holder.surface) }.apply { start() }
    }
    override fun surfaceChanged(holder: SurfaceHolder, fmt: Int, w: Int, h: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        worker?.interrupt()
        worker?.join()
    }
    // Read the actual GL texture, including unchanged rows, nonzero slot offsets and odd widths.
    private fun verifyPixels(surface: Surface) {
        val renderer = GpuPresenter()
        try {
            renderer.open(surface)
            val w = 64
            val h = 32
            val bytes = w*h*4
            val buf = ByteBuffer.allocateDirect(48+3*bytes)
            val expected = ByteArray(bytes)
            for (seq in 2..20 step 2) {
                val start = FrameSlots.offset(3,seq,buf.capacity(),bytes)
                val rect = FrameSlots.damage(seq-2,seq,w,h,seq,3,seq+17,27)
                for (i in expected.indices) {
                    val x = i/4%w
                    val y = i/4/w
                    if (rect == null || (x in seq until seq+17 && y in 3..26))
                        expected[i] = (i*7+seq).toByte()
                }
                buf.position(start)
                buf.put(expected)
                buf.position(start)
                check(renderer.upload(buf,w,h,rect) == (seq != 2))
                val actual = ByteBuffer.allocateDirect(bytes)
                glReadPixels(0,0,w,h,GL_RGBA,GL_UNSIGNED_BYTE,actual)
                check(glGetError() == GL_NO_ERROR)
                check(expected.indices.all { actual.get(it) == expected[it] }) { "texture mismatch seq=$seq" }
            }
            Log.i("Ex5Lab","PIXELS_OK")
        } finally { renderer.close() }
    }
    private fun runTest(surface: Surface) {
        try {
            verifyPixels(surface)
            val crop = VideoZoomTransform.CropRect(0,0,1280,720)
            val bands = intent.getBooleanExtra("bands",false)
            val frames = List(2) { t ->
                val data = IntArray(1280*720) { i ->
                    val gray = ((i%1280 + i/1280 + (if (!bands || i < 1280*180) t*60 else 0)) and 255)
                    -16777216 + gray*65793
                }
                ByteBuffer.allocateDirect(data.size*4).apply {
                    order(java.nio.ByteOrder.nativeOrder()).asIntBuffer().put(data)
                }
            }
            val fps = intent.getIntExtra("fps",24).coerceIn(1,60)
            val period = 1000000000L/fps
            for (baseline in listOf(true,false,false,true,true,false)) {
                val gain = .52f
                val partial = bands && !baseline
                val old = if (baseline) Baseline136() else null
                val current = if (!baseline) GpuPresenter() else null
                try {
                old?.open(surface)
                current?.open(surface)
                val times = mutableListOf<Long>()
                var cpu = 0L
                var upload = 0L
                var present = 0L
                var deadline = System.nanoTime()
                repeat(84) { i ->
                    if (Thread.interrupted()) return
                    val start = System.nanoTime()
                    val tick = android.os.Debug.threadCpuTimeNanos()
                    val frame = frames[i%2]
                    if (old != null) old.upload(frame,1280,720) else {
                        val rect = if (partial && i != 0)
                            FrameSlots.damage(i*2,i*2+2,1280,720,0,0,1280,180) else null
                        check(current!!.upload(frame,1280,720,rect) == (rect != null))
                    }
                    val split = System.nanoTime()
                    if (old != null) old.present(crop,gain) else current!!.present(crop,gain)
                    val end = System.nanoTime()
                    if (i >= 12) {
                        cpu += android.os.Debug.threadCpuTimeNanos()-tick
                        upload += split-start
                        present += end-split
                        times.add(end-start)
                    }
                    deadline += period
                    val wait = deadline-end
                    if (wait > 0) Thread.sleep(wait/1000000,(wait%1000000).toInt())
                    else if (wait < -period) deadline = end
                }
                times.sort()
                Log.i("Ex5Lab","baseline=$baseline bands=$bands partial=$partial fps=$fps output=${old?.outputSize ?: current!!.outputSize} gain=$gain enhanced=${old?.enhanced ?: current!!.enhanced} n=${times.size} uploadMs=${upload/72e6} presentMs=${present/72e6} cpuMs=${cpu/72e6} medianMs=${times[35]/1e6} p95Ms=${times[68]/1e6} over=${times.count{it>period}}")
                } finally { old?.close(); current?.close() }
            }
            Log.i("Ex5Lab","DONE")
        } catch (_: InterruptedException) {
        }
    }
}
