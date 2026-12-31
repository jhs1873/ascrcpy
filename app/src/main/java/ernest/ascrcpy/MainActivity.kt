package ernest.ascrcpy

import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.text.InputType
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import ernest.ascrcpy.ui.main.TailcatForwarder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 极简网页套壳：输入一次电脑端连接地址并保存；
 * 之后自动通过内嵌隧道组件建立连接，打开手机卡片页。
 */
class MainActivity : ComponentActivity() {
  private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
    if (result.resultCode == RESULT_OK) {
      val text = result.data?.getStringExtra(QrScanActivity.EXTRA_RESULT).orEmpty().trim()
      if (text.isNotEmpty()) {
        addressInput.setText(text)
        addressInput.setSelection(text.length)
        errorView.visibility = View.GONE
      }
    } else {
      val msg = result.data?.getStringExtra(QrScanActivity.EXTRA_RESULT).orEmpty()
      if (msg.isNotEmpty() && msg != "已取消扫码") {
        errorView.text = msg
        errorView.visibility = View.VISIBLE
      }
    }
  }
  private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
  private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
    val callback = pendingFileCallback
    pendingFileCallback = null
    val uris = ArrayList<Uri>()
    val data = result.data
    if (result.resultCode == RESULT_OK && data != null) {
      val clip = data.clipData
      if (clip != null) {
        for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
      } else {
        data.data?.let { uris.add(it) }
      }
    }
    callback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
  }
  private lateinit var prefs: SharedPreferences
  private lateinit var forwarder: TailcatForwarder
  private var connectJob: Job? = null
  private var pendingWebLoadJob: Job? = null
  private var webLoaded = false

  private lateinit var root: FrameLayout
  private lateinit var setupView: View
  private lateinit var webView: WebView
  private lateinit var loadingView: View
  private lateinit var errorView: TextView
  private lateinit var addressInput: EditText
  private var connected = false
  private var localPort: Int = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    prefs = getSharedPreferences("web_remote", MODE_PRIVATE)
    forwarder = TailcatForwarder(applicationContext)

    root = FrameLayout(this)
    buildWebView()
    buildSetupView()
    buildLoadingView()
    setContentView(root)

    val saved = prefs.getString("tailcat_address", "").orEmpty().trim()
    if (saved.isNotEmpty()) {
      addressInput.setText(saved)
      connect(saved)
    } else {
      showSetup()
    }

    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        if (connected && webView.visibility == View.VISIBLE) {
          val url = webView.url.orEmpty()
          if (webView.canGoBack()) {
            webView.goBack()
          } else if (url.contains("/m.html")) {
            showSetup()
          } else if (localPort > 0) {
            webView.loadUrl("http://127.0.0.1:$localPort/m.html")
          } else {
            showSetup()
          }
        } else if (setupView.visibility == View.VISIBLE) {
          finish()
        } else {
          showSetup()
        }
      }
    })
  }

  override fun onDestroy() {
    connectJob?.cancel()
    pendingWebLoadJob?.cancel()
    try {
      forwarder.close()
    } catch (_: Throwable) {
    }
    super.onDestroy()
  }

  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

  private fun buildWebView() {
    webView = WebView(this).apply {
      visibility = View.GONE
      setBackgroundColor(Color.BLACK)
      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        mediaPlaybackRequiresUserGesture = false
        loadWithOverviewMode = true
        useWideViewPort = true
      }
      // 页面根据远端画面方向请求横竖屏（远控页在模拟器横屏时调用 "landscape"，
      // 卡片页返回时调用 "portrait"）。WebView 不支持 screen.orientation.lock，
      // 所以由壳来设置 Activity 方向。
      addJavascriptInterface(object {
        @JavascriptInterface
        fun setOrientation(mode: String) {
          runOnUiThread {
            requestedOrientation = when (mode) {
              "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
              "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
              else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
          }
        }
      }, "LdRemoteApp")
      webChromeClient = object : WebChromeClient() {
        override fun onShowFileChooser(
          view: WebView?,
          filePathCallback: ValueCallback<Array<Uri>>?,
          fileChooserParams: WebChromeClient.FileChooserParams?
        ): Boolean {
          pendingFileCallback?.onReceiveValue(null)
          pendingFileCallback = filePathCallback
          val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
          }
          return try {
            fileChooserLauncher.launch(intent)
            true
          } catch (e: Exception) {
            pendingFileCallback = null
            filePathCallback?.onReceiveValue(null)
            false
          }
        }
      }
      webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
          view: WebView?,
          request: android.webkit.WebResourceRequest?
        ): Boolean {
          val url = request?.url?.toString().orEmpty()
          // 手机端自己发起的 http(s) 导航交给 WebView；但不要跳出本机隧道转发到任意外部地址。
          return !url.startsWith("http://127.0.0.1:") && !url.startsWith("https://127.0.0.1:")
        }

        override fun onReceivedError(
          view: WebView?,
          request: android.webkit.WebResourceRequest?,
          error: android.webkit.WebResourceError?
        ) {
          if (request?.isForMainFrame != true || error == null) return
          val code = error.errorCode
          if (code == -3) return // ERR_ABORTED: navigation was replaced
          android.util.Log.w("TailcatSession", "web error code=$code desc=${error.description}")
          onWebLoadFailed("连接地址已失效或电脑端未启动，请重新扫码")
        }

        override fun onReceivedHttpError(
          view: WebView?,
          request: android.webkit.WebResourceRequest?,
          errorResponse: android.webkit.WebResourceResponse?
        ) {
          if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
            onWebLoadFailed("电脑端返回错误 ${errorResponse?.statusCode}")
          }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
          if (connected) {
            webLoaded = true
            pendingWebLoadJob?.cancel()
          }
        }
      }
    }
    root.addView(webView, FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT
    ))
  }

  private fun buildSetupView() {
    val container = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Color.parseColor("#0F1115"))
      setPadding(dp(22), dp(40), dp(22), dp(24))
    }

    val title = TextView(this).apply {
      text = "远控助手"
      textSize = 26f
      setTextColor(Color.parseColor("#F2F4F8"))
      setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    container.addView(title)

    val subtitle = TextView(this).apply {
      text = "首次使用：扫描电脑端管理界面的二维码，或粘贴连接地址，保存后即可直接远程控制。"
      textSize = 14f
      setTextColor(Color.parseColor("#8B93A7"))
      setPadding(0, dp(10), 0, dp(18))
    }
    container.addView(subtitle)

    addressInput = EditText(this).apply {
      hint = "tcp...（连接地址）"
      textSize = 13f
      setTextColor(Color.parseColor("#F2F4F8"))
      setHintTextColor(Color.parseColor("#6B7280"))
      setBackgroundColor(Color.parseColor("#1B1F2A"))
      setPadding(dp(12), dp(12), dp(12), dp(12))
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
      maxLines = 4
      setTextIsSelectable(true)
    }
    container.addView(addressInput, LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT
    ))

    val scanButton = Button(this).apply {
      text = "扫码填入"
      textSize = 15f
      setTextColor(Color.parseColor("#F2F4F8"))
      setBackgroundColor(Color.parseColor("#232836"))
      setPadding(dp(16), dp(10), dp(16), dp(10))
      setOnClickListener {
        errorView.visibility = View.GONE
        scanLauncher.launch(Intent(this@MainActivity, QrScanActivity::class.java))
      }
    }
    val scanParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(10) }
    container.addView(scanButton, scanParams)

    val connectButton = Button(this).apply {
      text = "连接"
      textSize = 16f
      setTextColor(Color.WHITE)
      setBackgroundColor(Color.parseColor("#07C160"))
      setPadding(dp(16), dp(12), dp(16), dp(12))
      setOnClickListener {
        val value = addressInput.text.toString().trim()
        if (value.isEmpty()) {
          errorView.text = "请输入连接地址"
          errorView.visibility = View.VISIBLE
          return@setOnClickListener
        }
        prefs.edit().putString("tailcat_address", value).apply()
        connect(value)
      }
    }
    val btnParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(16) }
    container.addView(connectButton, btnParams)

    errorView = TextView(this).apply {
      textSize = 13f
      setTextColor(Color.parseColor("#FA5151"))
      setPadding(0, dp(12), 0, 0)
      visibility = View.GONE
    }
    container.addView(errorView)

    val tip = TextView(this).apply {
      text = "提示：\n1. 电脑端保持远控助手运行；\n2. 地址是连接凭证，不要发给别人；\n3. 连接后可点“进入控制”直接操作模拟器。"
      textSize = 13f
      setTextColor(Color.parseColor("#8B93A7"))
      setPadding(0, dp(20), 0, 0)
      setLineSpacing(dp(4).toFloat(), 1f)
    }
    container.addView(tip)

    val scroll = ScrollView(this).apply {
      addView(container)
      setBackgroundColor(Color.parseColor("#0F1115"))
    }
    setupView = scroll
    root.addView(scroll, FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT
    ))
  }

  private fun buildLoadingView() {
    val box = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      setBackgroundColor(Color.parseColor("#0F1115"))
      visibility = View.GONE
    }
    val text = TextView(this).apply {
      text = "正在连接电脑端…"
      textSize = 16f
      setTextColor(Color.parseColor("#F2F4F8"))
    }
    box.addView(text)
    loadingView = box
    root.addView(box, FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT
    ))
  }

  private fun showSetup() {
    connected = false
    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    loadingView.visibility = View.GONE
    webView.visibility = View.GONE
    setupView.visibility = View.VISIBLE
    errorView.visibility = View.GONE
  }

  private fun connect(address: String) {
    connectJob?.cancel()
    connected = false
    setupView.visibility = View.GONE
    webView.visibility = View.GONE
    loadingView.visibility = View.VISIBLE
    pendingWebLoadJob?.cancel()
    connectJob = lifecycleScope.launch {
      try {
        val port = withContext(Dispatchers.IO) {
          forwarder.start(address, 8000)
        }
        if (!isActive) return@launch
        localPort = port
        connected = true
        webLoaded = false
        webView.loadUrl("http://127.0.0.1:$port/m.html")
        webView.visibility = View.VISIBLE
        loadingView.visibility = View.GONE
        pendingWebLoadJob?.cancel()
        pendingWebLoadJob = lifecycleScope.launch {
          delay(15_000)
          if (connected && !webLoaded) {
            onWebLoadFailed("连接超时，请检查电脑端服务或重新扫码")
          }
        }
      } catch (t: Throwable) {
        connected = false
        loadingView.visibility = View.GONE
        setupView.visibility = View.VISIBLE
        errorView.text = "连接失败：" + (t.message ?: t.javaClass.simpleName)
        errorView.visibility = View.VISIBLE
      }
    }
  }

  private fun onWebLoadFailed(message: String) {
    if (!connected) return
    pendingWebLoadJob?.cancel()
    connected = false
    webLoaded = false
    loadingView.visibility = View.GONE
    webView.visibility = View.GONE
    setupView.visibility = View.VISIBLE
    errorView.text = "连接失败：$message"
    errorView.visibility = View.VISIBLE
    forwarder.stop()
  }
}
