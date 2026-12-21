package org.schabi.parakeetype

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

private const val TAG = "ParakeetMmapExperiment"

/**
 * Experiment: can ONNX Runtime run the Parakeet encoder from file-backed (memory-mapped)
 * weights, which Android reclaims under memory pressure, instead of copying them into
 * anonymous memory? Run one variant per process:
 *
 *     am instrument -w -e class org.schabi.parakeetype.ParakeetMmapExperimentTest \
 *         -e variant inline|inline-noprepack|external|external-noprepack …
 *
 * `inline` is the installed encoder (weights inside the .onnx), `external` the same model
 * with its weights in a 64 KiB-aligned external data file (`<filesDir>/exp/ext/`), which ORT
 * memory-maps. `-noprepack` disables ORT's weight prepacking, which copies the
 * MatMulInteger weights into its own layout. Logs memory (anonymous vs. file-backed) after
 * the load and after 3 encoder runs on `testaudio/multi-4sent.pcm`, and the run times.
 */
@RunWith(AndroidJUnit4::class)
class ParakeetMmapExperimentTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun experiment() {
        val variant = InstrumentationRegistry.getArguments().getString("variant") ?: "inline"
        val modelDir = File(context.filesDir, "models/parakeet-ultra")
        val encoder = if (variant.startsWith("external")) File(context.filesDir, "exp/ext/encoder.int8.onnx")
        else File(modelDir, "encoder.int8.onnx")
        val clip = File(context.filesDir, "testaudio/multi-4sent.pcm")
        assumeTrue("files missing", encoder.exists() && clip.exists())

        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            if (variant.endsWith("noprepack")) addConfigEntry("session.disable_prepacking", "1")
        }

        // Features from the preprocessor, outside the measurement.
        val samples = readPcm(clip)
        val prep = env.createSession(File(modelDir, "nemo128.onnx").absolutePath, OrtSession.SessionOptions())
        val (features, featLen) = OnnxTensor.createTensor(env, FloatBuffer.wrap(samples), longArrayOf(1, samples.size.toLong())).use { audio ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(samples.size.toLong())), longArrayOf(1)).use { len ->
                prep.run(mapOf("waveforms" to audio, "waveforms_lens" to len)).use { r ->
                    val f = r.get(0) as OnnxTensor
                    val shape = f.info.shape
                    val copy = FloatArray(f.floatBuffer.remaining()).also { f.floatBuffer.get(it) }
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(copy), shape) to shape[2]
                }
            }
        }
        prep.close()
        System.gc()

        val before = memory()
        val loadStart = System.currentTimeMillis()
        val session = env.createSession(encoder.absolutePath, opts)
        val loadMs = System.currentTimeMillis() - loadStart
        val afterLoad = memory()

        val runMs = mutableListOf<Long>()
        var checksum = 0.0
        repeat(3) {
            val start = System.currentTimeMillis()
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(featLen)), longArrayOf(1)).use { len ->
                session.run(mapOf("audio_signal" to features, "length" to len)).use { r ->
                    val out = r.get("outputs").get() as OnnxTensor
                    val lenOut = r.get("encoded_lengths").get() as OnnxTensor
                    val frames = if (lenOut.info.type == OnnxJavaType.INT32) lenOut.intBuffer[0] else lenOut.longBuffer[0].toInt()
                    val buf = out.floatBuffer
                    checksum = 0.0
                    while (buf.hasRemaining()) checksum += buf.get()
                    if (it == 0) Log.i(TAG, "[$variant] encoder frames=$frames")
                }
            }
            runMs += System.currentTimeMillis() - start
        }
        val afterRuns = memory()
        session.close()

        Log.i(TAG, "[$variant] load ${loadMs} ms, runs ${runMs.joinToString()} ms (11 s audio), checksum %.4f".format(checksum))
        Log.i(TAG, "[$variant] before load : $before")
        Log.i(TAG, "[$variant] after load  : $afterLoad")
        Log.i(TAG, "[$variant] after 3 runs: $afterRuns")
    }

    /** Anonymous memory (the app's own) and the resident part of the mapped encoder files. */
    private fun memory(): String {
        var anon = 0L
        var encoderFile = 0L
        var inEncoder = false
        File("/proc/self/smaps").forEachLine { line ->
            val first = line.substringBefore(' ')
            if (first.contains('-') && !first.endsWith(':')) {
                inEncoder = line.contains("encoder.int8")
            } else if (line.startsWith("Anonymous:")) {
                anon += line.split(Regex("\\s+"))[1].toLong()
            } else if (line.startsWith("Rss:") && inEncoder) {
                encoderFile += line.split(Regex("\\s+"))[1].toLong()
            }
        }
        return "anonymous ${anon / 1024} MB, mapped encoder file resident ${encoderFile / 1024} MB"
    }

    private fun readPcm(file: File): FloatArray {
        val bytes = file.readBytes()
        val shorts = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        return FloatArray(shorts.size) { shorts[it] / 32_768f }
    }
}
