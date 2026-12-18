package com.cutoutlab.app.seg

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Dedicated offline engine for BiRefNet_lite-ONNX (`model.onnx` in `assets/models/birefnet/`).
 *
 * Input:  NCHW float32 [1, 3, H, W] (auto-detected, defaults to 1024x1024), RGB / 255 normalized
 *         with ImageNet mean [0.485, 0.456, 0.406] and std [0.229, 0.224, 0.225].
 * Output: Single-channel logits [1, 1, H, W] -> sigmoid -> bilinear upsample to source size.
 */
class BiRefNetEngine(private val context: Context) : SegEngine {

    override val name: String = EngineId.BIREFNET.displayName

    private var session: OrtSession? = null
    private var loadedFileName: String? = null
    private var lastLoadMs: Long = 0L

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        findModelFileName() != null
    }

    suspend fun getModelFileName(): String? = withContext(Dispatchers.IO) {
        findModelFileName()
    }

    private fun findModelFileName(): String? {
        val files = OnnxSessionFactory.listOnnxFilesInAssetDir(context, ASSET_DIR)
        return files.firstOrNull { it.equals("model.onnx", ignoreCase = true) }
            ?: files.firstOrNull()
    }

    override suspend fun load() {
        if (session != null) return
        val start = SystemClock.elapsedRealtime()
        withContext(Dispatchers.Default) {
            val fileName = findModelFileName()
                ?: error("Place model.onnx inside app/src/main/assets/$ASSET_DIR/")
            val cacheDir = OnnxSessionFactory.copyAssetDirToCache(context, ASSET_DIR)
            val modelFile = File(cacheDir, fileName)
            val env = OrtEnvironment.getEnvironment()
            // Force CPU ALL_OPT for BiRefNet: deformable conv / GatherND ops crash on many Android NNAPI drivers.
            session = OnnxSessionFactory.createSession(env, modelFile, forceCpu = true)
            loadedFileName = fileName
        }
        lastLoadMs = SystemClock.elapsedRealtime() - start
    }

    override suspend fun segment(src: Bitmap): MaskResult = withContext(Dispatchers.Default) {
        val hadSession = session != null
        if (!hadSession) {
            load()
        }
        val loadMs = if (!hadSession) lastLoadMs else 0L
        val activeSession = session ?: error("BiRefNet session is not loaded.")
        val env = OrtEnvironment.getEnvironment()

        val start = SystemClock.elapsedRealtime()
        val inputName = activeSession.inputNames.firstOrNull {
            it.contains("input", ignoreCase = true) || it.contains("image", ignoreCase = true)
        } ?: activeSession.inputNames.firstOrNull()
            ?: error("BiRefNet model has no input tensor.")

        // Standard BiRefNet exports return the final refined matte in the last output tensor.
        val outputName = activeSession.outputNames.lastOrNull()
            ?: error("BiRefNet model has no output tensor.")

        val (modelH, modelW) = OnnxSessionFactory.extractSpatialSize(
            activeSession.inputInfo[inputName],
            defaultHeight = DEFAULT_SIZE,
            defaultWidth = DEFAULT_SIZE
        )

        val resized = ImageOps.resizeBitmap(src, modelW, modelH)
        val inputBuffer = ImageOps.bitmapToChwFloatBuffer(
            bitmap = resized,
            mean = ImageOps.IMAGENET_MEAN,
            std = ImageOps.IMAGENET_STD
        )
        if (resized !== src) resized.recycle()

        val alphaBytes = OnnxTensor.createTensor(
            env,
            inputBuffer,
            longArrayOf(1L, 3L, modelH.toLong(), modelW.toLong())
        ).use { inputTensor ->
            activeSession.run(mapOf(inputName to inputTensor)).use { outputs ->
                val outOpt = outputs.get(outputName)
                val outTensor = (if (outOpt.isPresent) outOpt.get() else outputs.get(outputs.size() - 1)) as? OnnxTensor
                    ?: error("BiRefNet output tensor is not float data.")
                val shape = OnnxSessionFactory.extractShape(outTensor)
                val outH = if (shape.size >= 2) shape[shape.size - 2].toInt().coerceAtLeast(1) else modelH
                val outW = if (shape.size >= 1) shape[shape.size - 1].toInt().coerceAtLeast(1) else modelW
                val raw = OnnxSessionFactory.extractFloatArray(outTensor)
                val expected = outH * outW
                val plane = if (raw.size >= expected) raw.copyOf(expected) else raw
                val probs = MaskOps.toUnitProbability(plane)
                MaskOps.resizeFloatMaskToBytes(probs, outW, outH, src.width, src.height)
            }
        }
        val inferMs = SystemClock.elapsedRealtime() - start

        MaskResult(
            alphaMask = alphaBytes,
            width = src.width,
            height = src.height,
            inferenceMs = inferMs,
            loadMs = loadMs
        )
    }

    override fun close() {
        try {
            session?.close()
        } catch (_: Exception) {
        } finally {
            session = null
            loadedFileName = null
        }
    }

    companion object {
        const val ASSET_DIR = "models/birefnet"
        private const val DEFAULT_SIZE = 1024
    }
}
