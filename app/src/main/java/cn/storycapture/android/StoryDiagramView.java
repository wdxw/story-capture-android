package cn.storycapture.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;

final class StoryDiagramView extends WebView {
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private static final String INDEX = ORIGIN + "/story-diagram/index.html";
    private boolean closed;

    @SuppressLint("SetJavaScriptEnabled") // A fixed, offline page receives only quoted diagram source and has no Java bridge.
    StoryDiagramView(Context context, String source, boolean expanded) {
        super(context);
        setBackgroundColor(Ui.colors(context).background());
        setOverScrollMode(OVER_SCROLL_NEVER);
        setVerticalScrollBarEnabled(expanded);
        setHorizontalScrollBarEnabled(expanded);
        setContentDescription("剧情流程图");
        WebSettings settings = getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(expanded);
        settings.setBuiltInZoomControls(expanded);
        settings.setDisplayZoomControls(false);
        setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return localAsset(context, request.getUrl(), request.getMethod());
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (closed || !INDEX.equals(url)) return;
                String data = JSONObject.quote(source).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
                evaluateJavascript("window.storyRenderDiagram(" + data + "," + expanded + ")", null);
            }
        });
        loadUrl(INDEX);
    }

    private static WebResourceResponse localAsset(Context context, Uri uri, String method) {
        if ("GET".equals(method) && "https".equals(uri.getScheme()) && "appassets.androidplatform.net".equals(uri.getAuthority())
                && uri.getQuery() == null && uri.getPath() != null) {
            String type = switch (uri.getPath()) {
                case "/story-diagram/index.html" -> "text/html";
                case "/story-diagram/viewer.css" -> "text/css";
                case "/story-diagram/viewer.js", "/story-diagram/mermaid.min.js" -> "application/javascript";
                default -> null;
            };
            if (type != null) {
                try {
                    return new WebResourceResponse(type, "UTF-8", context.getAssets().open(uri.getPath().substring(1)));
                } catch (IOException ignored) {
                    // Missing assets get the same closed response as network requests.
                }
            }
        }
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", Collections.emptyMap(),
                new ByteArrayInputStream(new byte[0]));
    }

    @Override public void destroy() {
        closed = true;
        stopLoading();
        super.destroy();
    }
}
