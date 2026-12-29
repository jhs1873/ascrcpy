package ernest.ascrcpy

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Camera
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 扫码页：扫描电脑端管理界面上的 Tailcat 地址二维码，结果通过 setResult 返回给调用方。
 * 使用 Camera1 API + zxing core 解码，不依赖 GMS。
 */
class QrScanActivity : ComponentActivity() {
  private lateinit var surfaceView: SurfaceView
  private lateinit var hintView: TextView
  private var camera: Camera? = null
  private var cameraCount: Int = android.hardware.Camera.getNumberOfCameras()
  private var surfaceReady = false
  private var surfaceHolder: SurfaceHolder? = null
  private var permissionGranted = false
  private val handler = Handler(Looper.getMainLooper())
  private val decoding = AtomicBoolean(false)
  private val reader = MultiFormatReader().apply {
    setHints(
      mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
      )
    )
  }

  private val permissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { granted ->
    if (granted) {
      permissionGranted = true
      openCamera()
    } else {
      finishWithError("未授予相机权限，无法扫码")
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

    val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
    surfaceView = SurfaceView(this)
    root.addView(surfaceView, FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT
    ))

    surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
      override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceHolder = holder
        surfaceReady = holder.surface.isValid
        openCamera()
      }

      override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (holder.surface.isValid) {
          surfaceHolder = holder
          surfaceReady = true
          openCamera()
        }
      }

      override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        surfaceHolder = null
        releaseCamera()
      }
    })

    // 四角取景框
    val frame = QrFrameView(this)
    val side = (resources.displayMetrics.widthPixels * 0.68f).toInt()
    root.addView(frame, FrameLayout.LayoutParams(side, side, Gravity.CENTER))

    hintView = TextView(this).apply {
      text = "将二维码放入框内，自动识别"
      textSize = 14f
      setTextColor(Color.WHITE)
      setBackgroundColor(Color.parseColor("#99000000"))
      setPadding(24, 12, 24, 12)
    }
    root.addView(hintView, FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.WRAP_CONTENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
      Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    ).apply { bottomMargin = (48 * resources.displayMetrics.density).toInt() })

    setContentView(root)

    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        finishWithError("已取消扫码")
      }
    })

    if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
      permissionGranted = true
      openCamera()
    } else {
      permissionLauncher.launch(Manifest.permission.CAMERA)
    }
  }

  private fun openCamera() {
    if (!permissionGranted || !surfaceReady || camera != null || isFinishing) return
    val holder = surfaceHolder ?: return
    try {
      @Suppress("USELESS_ELVIS")
      val cam: Camera = if (cameraCount > 0) Camera.open(0) else Camera.open()
        ?: run { finishWithError("相机不可用"); return }
      camera = cam
      cam.setDisplayOrientation(90)
      val params = cam.parameters
      val size = params.supportedPreviewSizes.firstOrNull { it.width >= 720 && it.width <= 1280 }
        ?: params.supportedPreviewSizes.first()
      params.setPreviewSize(size.width, size.height)
      // 部分机型（如虚拟机）不支持连续对焦，避免异常
      if (params.supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true) {
        params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
      }
      cam.parameters = params

      if (!holder.surface.isValid) {
        releaseCamera()
        surfaceReady = false
        return
      }
      cam.setPreviewDisplay(holder)
      cam.setPreviewCallback { data, _ ->
        if (data == null) return@setPreviewCallback
        if (!decoding.compareAndSet(false, true)) return@setPreviewCallback
        val w = size.width
        val h = size.height
        // 预览数据为横向 w x h，按竖屏旋转 90 度后交给 zxing
        val rotated = rotate90(data, w, h)
        decode(rotated, h, w)
      }
      cam.startPreview()
    } catch (t: Throwable) {
      releaseCamera()
      finishWithError("打开相机失败：" + (t.message ?: t.javaClass.simpleName))
    }
  }

  private fun rotate90(data: ByteArray, w: Int, h: Int): ByteArray {
    val out = ByteArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        // 新图尺寸 h(宽) x w(高)：new[x, h-1-y] = old[y, x]
        out[x * h + (h - 1 - y)] = data[y * w + x]
      }
    }
    return out
  }

  private fun decode(data: ByteArray, w: Int, h: Int) {
    try {
      val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
      val bitmap = BinaryBitmap(HybridBinarizer(source))
      val result = reader.decodeWithState(bitmap)
      val text = result.text?.trim().orEmpty()
      if (text.isNotEmpty()) {
        handler.post { finishWithResult(text) }
        return
      }
    } catch (_: Throwable) {
      // 未识别到，继续下一帧
    } finally {
      reader.reset()
      decoding.set(false)
    }
  }

  private fun finishWithResult(text: String) {
    if (isFinishing) return
    setResult(RESULT_OK, android.content.Intent().putExtra(EXTRA_RESULT, text))
    finish()
  }

  private fun finishWithError(message: String) {
    if (isFinishing) return
    setResult(RESULT_CANCELED, android.content.Intent().putExtra(EXTRA_RESULT, message))
    finish()
  }

  override fun onResume() {
    super.onResume()
    openCamera()
  }

  override fun onPause() {
    super.onPause()
    releaseCamera()
  }

  private fun releaseCamera() {
    try {
      camera?.setPreviewCallback(null)
      camera?.stopPreview()
      camera?.release()
    } catch (_: Throwable) {
    }
    camera = null
  }

  override fun onDestroy() {
    releaseCamera()
    super.onDestroy()
  }

  companion object {
    const val EXTRA_RESULT = "qr_result"
  }
}

/** 扫码界面四角的取景框。 */
private class QrFrameView(context: android.content.Context) : View(context) {
  private val density = resources.displayMetrics.density
  private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.parseColor("#07C160")
    strokeWidth = 4 * density
    style = android.graphics.Paint.Style.STROKE
  }
  private val len = 28 * density

  override fun onDraw(canvas: android.graphics.Canvas) {
    val w = width.toFloat()
    val h = height.toFloat()
    val r = 8 * density
    // 四角
    canvas.drawLine(0f, len, 0f, r, paint)
    canvas.drawLine(0f, r, r, 0f, paint)
    canvas.drawLine(r, 0f, len, 0f, paint)

    canvas.drawLine(w - len, 0f, w - r, 0f, paint)
    canvas.drawLine(w - r, 0f, w, r, paint)
    canvas.drawLine(w, r, w, len, paint)

    canvas.drawLine(w, h - len, w, h - r, paint)
    canvas.drawLine(w, h - r, w - r, h, paint)
    canvas.drawLine(w - r, h, w - len, h, paint)

    canvas.drawLine(len, h, r, h, paint)
    canvas.drawLine(r, h, 0f, h - r, paint)
    canvas.drawLine(0f, h - r, 0f, h - len, paint)
  }
}
