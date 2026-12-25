package com.voisei.spaceremover;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;

/**
 * index.html 을 WebView 로 띄우고, 웹에 없는 기능(음성 인식·공유·복사)을 네이티브로 이어 준다.
 *
 * 웹 쪽과의 약속:
 *   AndroidSpeech.start(lang) / AndroidSpeech.stop()
 *   AndroidApp.share(text) / AndroidApp.copy(text)
 *   -> window.__srFinal(text), __srPartial(text), __srError(kind), __srEnd()
 */
public class MainActivity extends Activity {

    // 앱 안에 든 index.html 을 https 주소로 보여 준다 (localStorage·fetch 가 file:// 보다 안정적).
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + APP_HOST + "/index.html";

    private static final int REQ_MIC = 1;
    private static final int MAX_FAILURES = 4;

    private final Handler main = new Handler(Looper.getMainLooper());

    private WebView web;
    private SpeechRecognizer recognizer;
    private String lang = "ko-KR";
    private boolean wantListening;   // 웹에서 "정지"를 누르기 전까지 true
    private boolean resumeOnStart;   // 화면을 벗어났다 돌아오면 이어서 듣기
    private int failures;            // 연속으로 실패한 횟수 (무한 재시도 방지)

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);   // 설정(키·모델·글자 크기)을 localStorage 에 저장

        web.addJavascriptInterface(new SpeechBridge(), "AndroidSpeech");
        web.addJavascriptInterface(new AppBridge(), "AndroidApp");
        web.setWebViewClient(new AppWebViewClient());
        web.loadUrl(START_URL);
    }

    /* ===================== 페이지 로딩 ===================== */

    private final class AppWebViewClient extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (!APP_HOST.equals(uri.getHost())) return null;   // AI API 호출 등은 그대로 네트워크로
            String path = uri.getPath();
            if (path == null || path.equals("/") || path.equals("/index.html")) {
                try {
                    return new WebResourceResponse("text/html", "utf-8", getAssets().open("index.html"));
                } catch (IOException ignored) { }
            }
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null,
                    new ByteArrayInputStream(new byte[0]));
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (APP_HOST.equals(uri.getHost())) return false;
            // 앱 화면 밖의 주소는 브리지가 닿지 않도록 바깥 브라우저로 보낸다.
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (Exception ignored) { }
            return true;
        }
    }

    private void js(String fn, String arg) {
        String call = "window." + fn + "&&window." + fn + "(" + (arg == null ? "" : JSONObject.quote(arg)) + ")";
        web.evaluateJavascript(call, null);
    }

    /* ===================== 공유 / 복사 ===================== */

    private final class AppBridge {
        @JavascriptInterface
        public void share(final String text) {
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
                try {
                    startActivity(Intent.createChooser(send, null));
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public boolean copy(String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("SpaceRemover", text == null ? "" : text));
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    /* ===================== 음성 인식 ===================== */

    private final class SpeechBridge {
        @JavascriptInterface
        public void start(final String language) {
            runOnUiThread(() -> {
                if (language != null && !language.isEmpty()) lang = language;
                if (!wantListening) failures = 0;
                wantListening = true;
                startRecognizer();
            });
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                wantListening = false;
                resumeOnStart = false;
                main.removeCallbacksAndMessages(null);
                // cancel 이 아니라 stopListening: 방금 말한 마지막 문장까지 결과로 받는다.
                if (recognizer != null) {
                    try { recognizer.stopListening(); } catch (Exception ignored) { }
                }
            });
        }
    }

    private void startRecognizer() {
        if (!wantListening) return;

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{ Manifest.permission.RECORD_AUDIO }, REQ_MIC);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            giveUp("service-not-allowed", "이 기기에 음성 인식 서비스가 없어요. Google 앱을 설치하거나 켜 주세요.");
            return;
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new Listener());
        }

        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        try {
            recognizer.startListening(i);
        } catch (Exception e) {
            retryLater();
        }
    }

    /** 한 번의 듣기가 끝났다고 웹에 알린다. 웹은 "정지"를 누르지 않았으면 곧바로 다시 start 를 부른다. */
    private void endSession() {
        js("__srEnd", null);
    }

    /** 오류가 났을 때: 잠깐 쉬었다가 다시 듣고, 계속 실패하면 그만둔다. */
    private void retryLater() {
        if (!wantListening) { endSession(); return; }
        failures++;
        if (failures >= MAX_FAILURES) {
            giveUp("service-not-allowed", "음성 인식에 계속 실패했어요. 인터넷 연결을 확인해 주세요.");
            return;
        }
        main.postDelayed(this::endSession, 500);
    }

    private void giveUp(String kind, String message) {
        wantListening = false;
        resumeOnStart = false;
        if (recognizer != null) {
            try { recognizer.cancel(); } catch (Exception ignored) { }
        }
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        js("__srError", kind);
    }

    private static String first(Bundle b) {
        if (b == null) return null;
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return (list == null || list.isEmpty()) ? null : list.get(0);
    }

    private final class Listener implements RecognitionListener {
        @Override
        public void onResults(Bundle results) {
            failures = 0;
            String text = first(results);
            if (text != null && !text.trim().isEmpty()) js("__srFinal", text);
            endSession();
        }

        @Override
        public void onPartialResults(Bundle partial) {
            String text = first(partial);
            if (text != null && !text.isEmpty()) js("__srPartial", text);
        }

        @Override
        public void onError(int error) {
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    // 아무 말도 안 한 것뿐이라 그냥 다시 듣는다.
                    endSession();
                    break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    giveUp("not-allowed", null);
                    break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    try { recognizer.cancel(); } catch (Exception ignored) { }
                    retryLater();
                    break;
                default:
                    retryLater();
                    break;
            }
        }

        @Override public void onReadyForSpeech(Bundle params) { }
        @Override public void onBeginningOfSpeech() { }
        @Override public void onRmsChanged(float rmsdB) { }
        @Override public void onBufferReceived(byte[] buffer) { }
        @Override public void onEndOfSpeech() { }
        @Override public void onEvent(int eventType, Bundle params) { }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQ_MIC) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) startRecognizer();
        else giveUp("not-allowed", null);
    }

    /* ===================== 화면 생명주기 ===================== */

    @Override
    protected void onStart() {
        super.onStart();
        if (resumeOnStart) {
            resumeOnStart = false;
            startRecognizer();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 다른 앱으로 나가 있는 동안에는 마이크를 놓는다.
        if (wantListening && recognizer != null) {
            resumeOnStart = true;
            main.removeCallbacksAndMessages(null);
            try { recognizer.cancel(); } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
        web.destroy();
        super.onDestroy();
    }
}
