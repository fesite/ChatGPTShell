package com.fesit.chatgptshell;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.HttpAuthHandler;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.Executor;

public class MainActivity extends Activity {
    static final String HOME_URL = "https://chatgpt.com/";

    private static final int REQUEST_FILE_CHOOSER = 1001;
    private static final String STATE_LAST_URL = "last_url";

    private FrameLayout webContainer;
    private WebView webView;
    private View loadingView;
    private View errorView;
    private TextView errorTitle;
    private TextView errorMessage;
    private ImageButton backButton;
    private ImageButton refreshButton;

    private ValueCallback<Uri[]> filePathCallback;
    private LocalSocksBridge socksBridge;
    private String appliedProxySignature;
    private boolean proxyApplyInFlight;
    private boolean proxyUnsupportedError;
    private String lastRequestedUrl = HOME_URL;

    private final Executor mainExecutor = command -> runOnUiThread(command);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        EdgeToEdge.apply(this, findViewById(R.id.root), false);

        if (savedInstanceState != null) {
            String savedUrl = savedInstanceState.getString(STATE_LAST_URL);
            if (!TextUtils.isEmpty(savedUrl)) {
                lastRequestedUrl = savedUrl;
            }
        }

        webContainer = findViewById(R.id.webContainer);
        loadingView = findViewById(R.id.loadingView);
        errorView = findViewById(R.id.errorView);
        errorTitle = findViewById(R.id.errorTitle);
        errorMessage = findViewById(R.id.errorMessage);
        backButton = findViewById(R.id.btnBack);
        refreshButton = findViewById(R.id.btnRefresh);
        webView = findViewById(R.id.webView);
        configureWebView(webView);

        backButton.setOnClickListener(v -> {
            if (webView != null && webView.canGoBack()) {
                webView.goBack();
            }
        });
        refreshButton.setOnClickListener(v -> refreshPage());
        findViewById(R.id.btnSettings).setOnClickListener(v -> openSettings());
        findViewById(R.id.btnErrorSettings).setOnClickListener(v -> openSettings());
        findViewById(R.id.btnRetry).setOnClickListener(v -> retryLoad());

        showLoading();
        updateNavigationState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
        applySavedProxyIfNeeded();
    }

    @Override
    protected void onPause() {
        if (webView != null) {
            webView.onPause();
        }
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putString(STATE_LAST_URL, currentUrlOrHome());
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onDestroy() {
        cancelFileChooser();
        stopSocksBridge();
        if (webView != null) {
            ViewGroup parent = (ViewGroup) webView.getParent();
            if (parent != null) {
                parent.removeView(webView);
            }
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (!proxyUnsupportedError && webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    private void applySavedProxyIfNeeded() {
        ProxySettings desired = ProxySettings.load(this);
        if (proxyApplyInFlight || desired.signature().equals(appliedProxySignature)) {
            return;
        }
        applyProxyAndLoad(desired, currentUrlOrHome());
    }

    private void applyProxyAndLoad(ProxySettings desired, String targetUrl) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            stopSocksBridge();
            appliedProxySignature = desired.signature();
            if (desired.enabled) {
                showProxyUnsupported();
            } else {
                loadInWebView(targetUrl);
            }
            return;
        }

        proxyApplyInFlight = true;
        if (!desired.needsSocksBridge()) {
            stopSocksBridge();
            applyProxyOverride(desired, desired.enabled ? desired.toProxyRule() : null, targetUrl);
            return;
        }

        final String upstreamHost = desired.host;
        final int upstreamPort = desired.port;
        final String username = desired.username;
        final String password = desired.password;
        Thread starter = new Thread(() -> {
            String rule = null;
            stopSocksBridge();
            try {
                LocalSocksBridge bridge = new LocalSocksBridge(upstreamHost, upstreamPort, username, password);
                int localPort = bridge.start();
                socksBridge = bridge;
                rule = "http://127.0.0.1:" + localPort;
            } catch (IOException e) {
                rule = null;
            }
            final String finalRule = rule;
            mainExecutor.execute(() -> applyProxyOverride(desired, finalRule, targetUrl));
        }, "socks-bridge-start");
        starter.start();
    }

    private void applyProxyOverride(ProxySettings desired, String proxyRule, String targetUrl) {
        if (isFinishing() || isDestroyed()) {
            proxyApplyInFlight = false;
            return;
        }
        if (desired.enabled && proxyRule == null) {
            proxyApplyInFlight = false;
            appliedProxySignature = desired.signature();
            hideLoading();
            errorTitle.setText(R.string.error_title);
            errorMessage.setText(getString(R.string.error_socks_bridge)
                    + "。" + getString(R.string.error_generic));
            errorView.setVisibility(View.VISIBLE);
            updateNavigationState();
            return;
        }

        Runnable onApplied = () -> {
            proxyApplyInFlight = false;
            if (isFinishing() || isDestroyed()) {
                return;
            }
            appliedProxySignature = desired.signature();

            ProxySettings latest = ProxySettings.load(MainActivity.this);
            if (!latest.signature().equals(appliedProxySignature)) {
                applyProxyAndLoad(latest, currentUrlOrHome());
                return;
            }
            loadInWebView(targetUrl);
        };

        try {
            if (desired.enabled) {
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule(proxyRule)
                        .build();
                ProxyController.getInstance().setProxyOverride(config, mainExecutor, onApplied);
            } else {
                ProxyController.getInstance().clearProxyOverride(mainExecutor, onApplied);
            }
        } catch (RuntimeException e) {
            proxyApplyInFlight = false;
            appliedProxySignature = desired.signature();
            if (desired.enabled) {
                showProxyUnsupported();
            } else {
                loadInWebView(targetUrl);
            }
        }
    }

    private void stopSocksBridge() {
        LocalSocksBridge bridge = socksBridge;
        socksBridge = null;
        if (bridge != null) {
            bridge.stop();
        }
    }

    private void loadInWebView(String url) {
        if (webView == null) {
            return;
        }
        proxyUnsupportedError = false;
        hideError();
        showLoading();
        lastRequestedUrl = url;
        webView.loadUrl(url);
        updateNavigationState();
    }

    private String currentUrlOrHome() {
        if (errorView.getVisibility() == View.VISIBLE && lastRequestedUrl != null) {
            return lastRequestedUrl;
        }
        if (webView != null) {
            String url = webView.getUrl();
            if (isWebUrl(url)) {
                return url;
            }
        }
        return lastRequestedUrl != null ? lastRequestedUrl : HOME_URL;
    }

    private void refreshPage() {
        if (errorView.getVisibility() == View.VISIBLE) {
            retryLoad();
            return;
        }
        if (webView == null) {
            return;
        }
        hideError();
        showLoading();
        webView.reload();
    }

    private void retryLoad() {
        if (proxyUnsupportedError) {
            ProxySettings desired = ProxySettings.load(this);
            appliedProxySignature = null;
            if (!proxyApplyInFlight) {
                applyProxyAndLoad(desired, lastRequestedUrl != null ? lastRequestedUrl : HOME_URL);
            }
            return;
        }
        loadInWebView(lastRequestedUrl != null ? lastRequestedUrl : HOME_URL);
    }

    private void showProxyUnsupported() {
        proxyUnsupportedError = true;
        if (webView != null) {
            webView.stopLoading();
        }
        hideLoading();
        errorTitle.setText(R.string.proxy_unsupported_title);
        errorMessage.setText(R.string.proxy_unsupported_message);
        errorView.setVisibility(View.VISIBLE);
        updateNavigationState();
    }

    private void showPageError(int errorCode) {
        hideLoading();
        String message = getString(errorSummaryRes(errorCode))
                + "。" + getString(R.string.error_generic);
        errorTitle.setText(R.string.error_title);
        errorMessage.setText(message);
        errorView.setVisibility(View.VISIBLE);
    }

    private int errorSummaryRes(int errorCode) {
        switch (errorCode) {
            case WebViewClient.ERROR_HOST_LOOKUP:
                return R.string.error_host_lookup;
            case WebViewClient.ERROR_CONNECT:
                return R.string.error_connect;
            case WebViewClient.ERROR_TIMEOUT:
                return R.string.error_timeout;
            case WebViewClient.ERROR_PROXY_AUTHENTICATION:
                return R.string.error_proxy_auth;
            case WebViewClient.ERROR_FAILED_SSL_HANDSHAKE:
                return R.string.error_ssl;
            case WebViewClient.ERROR_UNSUPPORTED_SCHEME:
                return R.string.error_unsupported_scheme;
            default:
                return R.string.error_unknown;
        }
    }

    private void showError(int titleRes, String message) {
        hideLoading();
        errorTitle.setText(titleRes);
        errorMessage.setText(message);
        errorView.setVisibility(View.VISIBLE);
    }

    private void hideError() {
        proxyUnsupportedError = false;
        errorView.setVisibility(View.GONE);
    }

    private void showLoading() {
        loadingView.setVisibility(View.VISIBLE);
    }

    private void hideLoading() {
        loadingView.setVisibility(View.GONE);
    }

    private void updateNavigationState() {
        boolean canGoBack = webView != null && webView.canGoBack() && !proxyUnsupportedError;
        backButton.setEnabled(canGoBack);
        backButton.setAlpha(canGoBack ? 1f : 0.3f);

        boolean hasPage = webView != null && webView.getUrl() != null && !proxyUnsupportedError;
        refreshButton.setEnabled(hasPage);
        refreshButton.setAlpha(hasPage ? 1f : 0.35f);
    }

    private static boolean isWebUrl(String url) {
        return url != null && (url.startsWith("https://") || url.startsWith("http://"));
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView(WebView view) {
        view.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        view.setBackgroundColor(getColor(R.color.surface));

        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadsImagesAutomatically(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSafeBrowsingEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setGeolocationEnabled(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        String userAgent = settings.getUserAgentString();
        if (!TextUtils.isEmpty(userAgent)) {
            String cleaned = userAgent.replace("; wv)", ")").replace(" Version/4.0", "");
            if (!cleaned.equals(userAgent)) {
                settings.setUserAgentString(cleaned);
            }
        }

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(view, true);

        view.setWebViewClient(new ShellWebViewClient());
        view.setWebChromeClient(new ShellChromeClient());
    }

    private void recreateWebView(String url) {
        cancelFileChooser();
        WebView old = webView;
        webView = null;
        if (old != null) {
            ViewGroup parent = (ViewGroup) old.getParent();
            if (parent != null) {
                parent.removeView(old);
            }
            old.destroy();
        }
        WebView fresh = new WebView(this);
        webView = fresh;
        configureWebView(fresh);
        webContainer.addView(fresh, 0);
        loadInWebView(url != null ? url : HOME_URL);
    }

    private void cancelFileChooser() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
    }

    private boolean handleUri(Uri uri) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            return false;
        }
        String lower = scheme.toLowerCase(Locale.ROOT);
        if ("http".equals(lower) || "https".equals(lower) || "about".equals(lower)) {
            return false;
        }
        if ("file".equals(lower) || "content".equals(lower) || "javascript".equals(lower)
                || "data".equals(lower) || "blob".equals(lower)) {
            return true;
        }
        openExternal(uri);
        return true;
    }

    private void openExternal(Uri uri) {
        try {
            Intent intent;
            if ("intent".equalsIgnoreCase(uri.getScheme())) {
                intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME);
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.setComponent(null);
                intent.setSelector(null);
            } else {
                intent = new Intent(Intent.ACTION_VIEW, uri);
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
            }
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.external_link_error, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, R.string.external_link_error, Toast.LENGTH_SHORT).show();
        }
    }

    private class ShellWebViewClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame()) {
                String scheme = request.getUrl().getScheme();
                return scheme != null
                        && !"http".equalsIgnoreCase(scheme)
                        && !"https".equalsIgnoreCase(scheme)
                        && !"about".equalsIgnoreCase(scheme);
            }
            return handleUri(request.getUrl());
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            if (proxyUnsupportedError) {
                return;
            }
            if (isWebUrl(url)) {
                lastRequestedUrl = url;
            }
            hideError();
            showLoading();
            updateNavigationState();
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            hideLoading();
            updateNavigationState();
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (proxyUnsupportedError || !request.isForMainFrame()) {
                return;
            }
            String failedUrl = request.getUrl() != null ? request.getUrl().toString() : null;
            if (isWebUrl(failedUrl)) {
                lastRequestedUrl = failedUrl;
            }
            showPageError(error.getErrorCode());
            updateNavigationState();
        }

        @Override
        public void onReceivedHttpAuthRequest(WebView view, HttpAuthHandler handler,
                                              String host, String realm) {
            ProxySettings settings = ProxySettings.load(MainActivity.this);
            if (!proxyUnsupportedError && settings.enabled && settings.hasAuth()
                    && settings.matchesAuthHost(host)) {
                handler.proceed(settings.username, settings.password);
            } else {
                handler.cancel();
            }
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            handler.cancel();
            if (proxyUnsupportedError) {
                return;
            }
            String failedUrl = error.getUrl();
            if (failedUrl != null && lastRequestedUrl != null) {
                String failedHost = Uri.parse(failedUrl).getHost();
                String mainHost = Uri.parse(lastRequestedUrl).getHost();
                if (failedHost != null && mainHost != null && !failedHost.equalsIgnoreCase(mainHost)) {
                    return;
                }
            }
            showError(R.string.error_title,
                    getString(R.string.error_ssl) + "。" + getString(R.string.error_generic));
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            if (view != webView) {
                return true;
            }
            if (isFinishing() || isDestroyed()) {
                return true;
            }
            recreateWebView(lastRequestedUrl != null ? lastRequestedUrl : HOME_URL);
            return true;
        }
    }

    private class ShellChromeClient extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            cancelFileChooser();
            filePathCallback = callback;
            Intent intent;
            try {
                intent = params.createIntent();
            } catch (Exception e) {
                intent = null;
            }
            if (intent == null) {
                filePathCallback = null;
                callback.onReceiveValue(null);
                return false;
            }
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            try {
                startActivityForResult(
                        Intent.createChooser(intent, getString(R.string.choose_file)),
                        REQUEST_FILE_CHOOSER);
                return true;
            } catch (ActivityNotFoundException e) {
                filePathCallback = null;
                callback.onReceiveValue(null);
                return false;
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] result = null;
                if (resultCode == RESULT_OK) {
                    result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                }
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }
}
