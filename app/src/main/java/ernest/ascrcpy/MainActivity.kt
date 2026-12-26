package ernest.ascrcpy

import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import androidx.lifecycle.lifecycleScope
import ernest.ascrcpy.ui.main.TailcatForwarder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 极简网页套壳：输入一次电脑端 `tailcat serve` 地址并保存；
 * 之后自动通过内嵌 Tailcat 建立隧道，打开 ws-scrcpy 的手机卡片页。
 */
class MainActivity : ComponentActivity() {
  private lateinit var prefs: SharedPreferences
  private lateinit var forwarder: TailcatForwarder
  private var connectJob: Job? = null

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
      webChromeClient = WebChromeClient()
      webViewClient = WebViewClient()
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
      text = "雷电云控"
      textSize = 26f
      setTextColor(Color.parseColor("#F2F4F8"))
      setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    container.addView(title)

    val subtitle = TextView(this).apply {
      text = "首次使用：粘贴电脑端 tailcat serve 显示的地址，保存后即可直接远程控制。"
      textSize = 14f
      setTextColor(Color.parseColor("#8B93A7"))
      setPadding(0, dp(10), 0, dp(18))
    }
    container.addView(subtitle)

    addressInput = EditText(this).apply {
      hint = "tcp...（Tailcat 地址）"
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

    val connectButton = Button(this).apply {
      text = "保存并连接"
      textSize = 16f
      setTextColor(Color.WHITE)
      setBackgroundColor(Color.parseColor("#07C160"))
      setPadding(dp(16), dp(12), dp(16), dp(12))
      setOnClickListener {
        val value = addressInput.text.toString().trim()
        if (value.isEmpty()) {
          errorView.text = "请输入 Tailcat 地址"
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
      text = "提示：\n1. 电脑端保持 tailcat serve 运行；\n2. 地址是连接凭证，不要发给别人；\n3. 连接后可点“进入控制”直接操作雷电模拟器。"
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
      text = "正在建立 Tailcat 隧道…"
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
    connectJob = lifecycleScope.launch {
      try {
        val port = withContext(Dispatchers.IO) {
          forwarder.start(address, 8000)
        }
        if (!isActive) return@launch
        localPort = port
        connected = true
        webView.loadUrl("http://127.0.0.1:$port/m.html")
        webView.visibility = View.VISIBLE
        loadingView.visibility = View.GONE
      } catch (t: Throwable) {
        connected = false
        loadingView.visibility = View.GONE
        setupView.visibility = View.VISIBLE
        errorView.text = "连接失败：" + (t.message ?: t.javaClass.simpleName)
        errorView.visibility = View.VISIBLE
      }
    }
  }
}
