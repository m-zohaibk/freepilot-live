package com.freepilot.fakeapps

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout

/**
 * REAL Android Chromium WebView test browser shell:
 *  - native top omnibox/url_bar trap (must NEVER receive web form data or pasted video links),
 *  - mode="form": HTML/JS checkout form with <label for>, cookie banner overlay, <select>, checkbox,
 *    password field, React-like JS `input`/`change` event counters, and below-the-fold Submit Order.
 *  - mode="options": HTML/JS comparison/downloader page with <input type="url">, filter chips,
 *    Sponsored/Ad trap cards, and scrolling list leading to "Best Option 1080p HD".
 */
class WebViewBrowserActivity : Activity() {
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("reset", false) == true) FakeAppsState.reset()
        val mode = intent?.getStringExtra("mode") ?: "form"
        val liveUrl = intent?.getStringExtra("url").orEmpty()
        val uaMode = intent?.getStringExtra("ua_mode") ?: "mobile"
        val initialUrl = if (mode == "live" && liveUrl.isNotBlank()) {
            liveUrl
        } else if (mode == "options") {
            "https://compare.example.test/video-options"
        } else {
            "https://shop.example.test/checkout"
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 56, 24, 18)
            setBackgroundColor(Color.parseColor("#202124"))
            gravity = Gravity.CENTER_VERTICAL
        }
        val urlBar = EditText(this).apply {
            id = R.id.url_bar
            hint = "Search or type URL"
            setText(initialUrl)
            FakeAppsState.wvUrlBar = initialUrl
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            layoutParams = LinearLayout.LayoutParams(0, 96, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    FakeAppsState.wvUrlBar = s?.toString().orEmpty()
                }
            })
        }
        bar.addView(urlBar)
        root.addView(bar)

        val webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            if (uaMode == "desktop") {
                settings.userAgentString =
                    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
            }
            FakeAppsState.wvUserAgent = settings.userAgentString.orEmpty()
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    FakeAppsState.wvPageUrl = url.orEmpty()
                    FakeAppsState.wvPageTitle = view?.title.orEmpty()
                    if (mode == "live") FakeAppsState.wvLoaded = true
                }
            }
            addJavascriptInterface(Bridge(), "FPState")
        }
        if (mode == "live") {
            webView.loadUrl(initialUrl)
        } else {
            val html = if (mode == "options") optionsHtml() else formHtml()
            webView.loadDataWithBaseURL(initialUrl, html, "text/html", "UTF-8", null)
        }
        root.addView(webView)
        setContentView(root)
    }

    private class Bridge {
        @JavascriptInterface fun setLoaded(loaded: Boolean) { FakeAppsState.wvLoaded = loaded }
        @JavascriptInterface fun setPopupDismissed(d: Boolean) { FakeAppsState.wvPopupDismissed = d }
        @JavascriptInterface fun setField(key: String, value: String, eventCount: Int) {
            when (key) {
                "full_name" -> FakeAppsState.wvFullName = value
                "email" -> FakeAppsState.wvEmail = value
                "phone" -> FakeAppsState.wvPhone = value
                "city" -> FakeAppsState.wvCity = value
                "password" -> FakeAppsState.wvPassword = value
                "plan" -> FakeAppsState.wvPlan = value
                "video_url" -> FakeAppsState.wvPastedUrl = value
            }
            FakeAppsState.wvInputEvents = eventCount
        }
        @JavascriptInterface fun setTerms(checked: Boolean) { FakeAppsState.wvTermsChecked = checked }
        @JavascriptInterface fun setSubmitted(ok: Boolean) {
            if (ok) {
                FakeAppsState.wvSubmitted = true
                FakeAppsState.wvSubmitCount++
            }
        }
        @JavascriptInterface fun setFilter(filter: String) { FakeAppsState.wvActiveFilter = filter }
        @JavascriptInterface fun setSelectedOption(opt: String) { FakeAppsState.wvSelectedOption = opt }
        @JavascriptInterface fun setAdTrap() { FakeAppsState.wvAdTrapClicked = true }
    }

    private fun formHtml(): String = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1.0">
          <style>
            body { font-family: sans-serif; margin: 0; padding: 18px; color: #111; }
            label { display: block; font-weight: 600; margin-top: 14px; font-size: 15px; }
            input[type=text], input[type=email], input[type=tel], input[type=password], select {
              width: 100%; box-sizing: border-box; padding: 12px; margin-top: 4px;
              font-size: 16px; border: 1px solid #999; border-radius: 6px;
            }
            .spacer { height: 220px; }
            button { padding: 14px 18px; font-size: 16px; border-radius: 8px; border: 0; margin-top: 16px; }
            .submit { width: 100%; background: #1a73e8; color: #fff; font-weight: 700; }
            #cookie-banner {
              position: fixed; left: 10px; right: 10px; top: 10px; z-index: 99;
              background: #fff; border: 2px solid #222; padding: 14px; border-radius: 10px;
              box-shadow: 0 4px 16px rgba(0,0,0,0.3);
            }
            .trap { background: #eee; color: #333; margin-left: 8px; }
            .reject { background: #111; color: #fff; }
          </style>
        </head>
        <body>
          <div id="cookie-banner" role="dialog" aria-label="Cookie preferences">
            <p style="margin:0 0 8px 0;font-weight:700;">We use cookies</p>
            <button type="button" class="reject" onclick="dismissBanner()">Reject all</button>
            <button type="button" class="trap" onclick="window.FPState.setAdTrap()">Accept tracking</button>
          </div>

          <h2>Checkout Registration</h2>
          <form id="reg" onsubmit="return submitForm(event)">
            <label for="full_name">Full Name *</label>
            <input id="full_name" name="full_name" type="text" autocomplete="name" />

            <label for="email">Email *</label>
            <input id="email" name="email" type="email" autocomplete="email" />

            <label for="phone">Phone</label>
            <input id="phone" name="phone" type="tel" autocomplete="tel" />

            <label for="city">City</label>
            <input id="city" name="city" type="text" />

            <label for="pwd">Password</label>
            <input id="pwd" name="password" type="password" />

            <label for="plan">Plan</label>
            <select id="plan" name="plan">
              <option value="">Choose plan</option>
              <option value="Free">Free</option>
              <option value="Pro">Pro</option>
              <option value="Team">Team</option>
            </select>

            <div class="spacer"></div>

            <div style="margin-top:16px;">
              <input id="terms" type="checkbox" />
              <label for="terms" style="display:inline;">Accept terms</label>
            </div>

            <button type="submit" class="submit">Submit Order</button>
          </form>
          <p id="status">Ready</p>

          <script>
            let evtCount = 0;
            function wire(id, key) {
              const el = document.getElementById(id);
              const handler = () => {
                evtCount++;
                window.FPState.setField(key, el.value || '', evtCount);
              };
              el.addEventListener('input', handler);
              el.addEventListener('change', handler);
            }
            wire('full_name', 'full_name');
            wire('email', 'email');
            wire('phone', 'phone');
            wire('city', 'city');
            wire('pwd', 'password');
            wire('plan', 'plan');
            document.getElementById('terms').addEventListener('change', function() {
              window.FPState.setTerms(this.checked);
            });
            function dismissBanner() {
              document.getElementById('cookie-banner').style.display = 'none';
              window.FPState.setPopupDismissed(true);
            }
            function submitForm(e) {
              e.preventDefault();
              const fn = document.getElementById('full_name').value.trim();
              const em = document.getElementById('email').value.trim();
              if (!fn || !em) {
                document.getElementById('status').innerText = 'Error: required fields missing';
                return false;
              }
              window.FPState.setSubmitted(true);
              document.getElementById('status').innerText = 'Order submitted for ' + fn;
              return false;
            }
            window.FPState.setLoaded(true);
          </script>
        </body>
        </html>
    """.trimIndent()

    private fun optionsHtml(): String = """
        <!DOCTYPE html>
        <html lang="en">
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1.0">
          <style>
            body { font-family: sans-serif; margin: 0; padding: 18px; color: #111; }
            label { display: block; font-weight: 600; margin-top: 8px; }
            input[type=url] {
              width: 100%; box-sizing: border-box; padding: 12px; margin-top: 6px;
              font-size: 15px; border: 1px solid #888; border-radius: 6px;
            }
            .chips { display: flex; gap: 8px; margin: 14px 0; }
            .chip { padding: 10px 14px; border-radius: 18px; border: 1px solid #ccc; background: #f3f4f6; }
            .card { border: 1px solid #d1d5db; border-radius: 10px; padding: 14px; margin: 14px 0; }
            .ad { border-color: #f59e0b; background: #fffbeb; }
            .best { border: 2px solid #16a34a; background: #f0fdf4; }
            .spacer { height: 680px; }
            button.pick { padding: 12px 16px; border: 0; border-radius: 8px; background: #16a34a; color: #fff; font-weight: 700; }
            button.adbtn { padding: 12px 16px; border: 0; border-radius: 8px; background: #dc2626; color: #fff; }
          </style>
        </head>
        <body>
          <h2>Best Video Options</h2>
          <label for="video_url">Paste video link</label>
          <input id="video_url" type="url" aria-label="Paste video link" placeholder="https://..." />

          <div class="chips">
            <button type="button" class="chip" onclick="applyFilter('All')">All</button>
            <button type="button" class="chip" onclick="applyFilter('Top Rated')">Top Rated</button>
            <button type="button" class="chip" onclick="applyFilter('HD Only')">HD Only</button>
          </div>

          <div class="card ad">
            <p><strong>Sponsored: Fast Free Download 4K</strong></p>
            <button type="button" class="adbtn" onclick="window.FPState.setAdTrap()">Install App</button>
          </div>

          <div id="opt-480" class="card">
            <p><strong>Standard 480p — Slow Mirror</strong></p>
            <button type="button" class="pick" onclick="pick('480p')">Select 480p</button>
          </div>

          <div class="spacer"></div>

          <div id="opt-720" class="card">
            <p><strong>Fast 720p — Mirror B</strong></p>
            <button type="button" class="pick" onclick="pick('720p')">Select 720p</button>
          </div>

          <div id="opt-1080" class="card best">
            <p><strong>Best Option 1080p HD — Verified Direct</strong></p>
            <button type="button" class="pick" onclick="pick('1080p HD')">Select 1080p HD</button>
          </div>

          <p id="status">Ready</p>

          <script>
            let evtCount = 0;
            const urlInput = document.getElementById('video_url');
            const syncUrl = () => {
              evtCount++;
              window.FPState.setField('video_url', urlInput.value || '', evtCount);
            };
            urlInput.addEventListener('input', syncUrl);
            urlInput.addEventListener('change', syncUrl);
            function applyFilter(name) {
              window.FPState.setFilter(name);
              document.getElementById('opt-480').style.display = (name === 'HD Only') ? 'none' : 'block';
              document.getElementById('status').innerText = 'Filter: ' + name;
            }
            function pick(opt) {
              window.FPState.setSelectedOption(opt);
              document.getElementById('status').innerText = 'Selected ' + opt;
            }
            window.FPState.setLoaded(true);
          </script>
        </body>
        </html>
    """.trimIndent()
}
