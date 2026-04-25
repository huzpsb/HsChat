package com.example.myapp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import the.hs.Llama;

public class MainActivity extends Activity {
    private static final String TAG = "AILlamaWrapper";
    private WebView webView;
    private Llama llama;

    private final ExecutorService singleThreadExecutor = Executors.newSingleThreadExecutor();

    // 状态标志
    private volatile boolean isModelLoaded = false;
    private volatile boolean isGenerating = false;
    private volatile boolean stopRequested = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);

        llama = new Llama();

        // 1. 申请全面文件管理权限 (加载模型必需)
        checkAndRequestManageFilesPermission();

        // 2. 初始化 WebView UI
        webView = new WebView(this);
        setContentView(webView);
        initWebView();
    }

    private void checkAndRequestManageFilesPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                Toast.makeText(this, "请授予所有文件管理权限以加载模型", Toast.LENGTH_LONG).show();
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            }
        }
    }

    private void initWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                Log.i("WebApp", consoleMessage.message() + " -- From line " +
                        consoleMessage.lineNumber() + " of " + consoleMessage.sourceId());
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this).setTitle("提示")
                        .setMessage(message).setPositiveButton("确定", (d, w) -> result.confirm()).show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                EditText input = new EditText(MainActivity.this);
                input.setText(defaultValue);
                new AlertDialog.Builder(MainActivity.this).setTitle("输入")
                        .setMessage(message).setView(input)
                        .setPositiveButton("确定", (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton("取消", (d, w) -> result.cancel()).show();
                return true;
            }
        });

        // 注入 API 给 JS
        webView.addJavascriptInterface(new AINativeInterface(), "AIApi");

        // 加载您的前端文件 (确保资产目录下有您的页面)
        webView.loadUrl("file:///android_asset/index.html");
    }

    /**
     * 执行 JS 回调，确保在主线程运行
     */
    private void runJS(String script) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        singleThreadExecutor.shutdownNow(); // 退出时关闭线程池
        if (webView != null) {
            webView.destroy();
        }
    }

    // ==========================================
    // Java 注入给 JS 的接口对象
    // ==========================================
    public class AINativeInterface {

        /**
         * 加载模型
         * @param path 模型的绝对路径
         */
        @JavascriptInterface
        public void loadModel(String path) {
            if (isModelLoaded) {
                runJS("javascript:window.onAppError('模型已加载。由于底层限制，如需更换模型请杀后台重启App。');");
                return;
            }

            // 扔到单线程池中，防止 JS 阻塞 (STW)
            singleThreadExecutor.submit(() -> {
                int res = llama.initEngine(getApplicationInfo().nativeLibraryDir, path);
                if (res == 0) {
                    isModelLoaded = true;
                    runJS("javascript:window.onModelLoaded(true, '模型加载成功');");
                } else {
                    runJS("javascript:window.onModelLoaded(false, '模型加载失败，代码: " + res + "');");
                }
            });
        }

        /**
         * 列出模型文件
         */
        @JavascriptInterface
        public void listModels() {
            singleThreadExecutor.submit(() -> {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File[] files = dir.listFiles((d, name) -> name.toLowerCase().endsWith(".gguf") || name.toLowerCase().endsWith(".bin"));
                JSONArray arr = new JSONArray();
                if (files != null) {
                    for (File f : files) {
                        arr.put(f.getAbsolutePath());
                    }
                }
                runJS("javascript:window.onModelList(" + arr.toString() + ");");
            });
        }

        /**
         * 开始生成回复
         * 因为前端需要自己维护对话树与SystemPrompt，前端只需要在每次生成时，
         * 将当前分支的从根到叶的上下文数组传过来即可。
         *
         * @param rolesJson    格式: ["system", "user", "assistant", "user"]
         * @param contentsJson 格式: ["你是AI...", "你好", "你好呀", "1+1=?"]
         */
        @JavascriptInterface
        public void startGeneration(String rolesJson, String contentsJson) {
            if (!isModelLoaded) {
                runJS("javascript:window.onAppError('请先加载模型');");
                return;
            }
            if (isGenerating) {
                runJS("javascript:window.onAppError('正在生成中，请先停止当前生成');");
                return;
            }

            // 立刻返回让 JS 继续渲染，重活放到后台线程
            singleThreadExecutor.submit(() -> {
                try {
                    JSONArray rolesArr = new JSONArray(rolesJson);
                    JSONArray contentsArr = new JSONArray(contentsJson);

                    int size = rolesArr.length();
                    String[] roles = new String[size];
                    String[] contents = new String[size];

                    for (int i = 0; i < size; i++) {
                        roles[i] = rolesArr.getString(i);
                        contents[i] = contentsArr.getString(i);
                    }

                    isGenerating = true;
                    stopRequested = false; // 重置中断标志

                    int startRes = llama.startGeneration(roles, contents);
                    if (startRes != 0) {
                        isGenerating = false;
                        runJS("javascript:window.onAppError('启动生成失败，代码: " + startRes + "');");
                        runJS("javascript:window.onGenerationComplete(false);");
                        return;
                    }

                    // 开始轮询生成 token
                    while (!stopRequested) {
                        String token = llama.generateNextToken();
                        if (token == null) {
                            break; // 模型生成自然结束
                        }

                        // 安全转义处理，防止 token 中的双引号、换行等破坏 JS 语法
                        String safeToken = JSONObject.quote(token);
                        runJS("javascript:window.onTokenReceived(" + safeToken + ");");
                    }

                    isGenerating = false;
                    runJS("javascript:window.onGenerationComplete(" + !stopRequested + ");");

                } catch (Exception e) {
                    isGenerating = false;
                    runJS("javascript:window.onAppError('上下文解析错误: " + e.getMessage() + "');");
                    runJS("javascript:window.onGenerationComplete(false);");
                }
            });
        }

        /**
         * 强行中断生成。只需置标志位。
         */
        @JavascriptInterface
        public void stopGeneration() {
            stopRequested = true;
        }

        // ==========================================
        // 树的本地持久化支持 (Import / Export)
        // ==========================================

        private File getTreesDirectory() {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AILlama");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            return dir;
        }

        /**
         * 导出对话树
         * @param filename 保存的文件名 (无需后缀)
         * @param jsonContent 前端序列化好的完整 JSON 字符串
         */
        @JavascriptInterface
        public void exportTree(String filename, String jsonContent) {
            singleThreadExecutor.submit(() -> {
                try {
                    File file = new File(getTreesDirectory(), filename + ".json");
                    try (FileOutputStream fos = new FileOutputStream(file)) {
                        fos.write(jsonContent.getBytes(StandardCharsets.UTF_8));
                    }
                    runJS("javascript:window.onAppToast('导出成功: " + file.getAbsolutePath() + "');");
                } catch (Exception e) {
                    runJS("javascript:window.onAppError('导出失败: " + e.getMessage() + "');");
                }
            });
        }

        /**
         * 导入对话树
         * @param filename 要读取的文件名 (无需后缀)
         */
        @JavascriptInterface
        public void importTree(String filename) {
            singleThreadExecutor.submit(() -> {
                try {
                    File file = new File(getTreesDirectory(), filename + ".json");
                    if (!file.exists()) {
                        runJS("javascript:window.onAppError('文件不存在');");
                        return;
                    }

                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    try (FileInputStream fis = new FileInputStream(file)) {
                        byte[] buffer = new byte[4096];
                        int read;
                        while ((read = fis.read(buffer)) != -1) {
                            baos.write(buffer, 0, read);
                        }
                    }
                    String json = baos.toString(StandardCharsets.UTF_8.name());

                    String b64 = Base64.encodeToString(json.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    runJS("javascript:window.onTreeImported('" + b64 + "');");

                } catch (Exception e) {
                    runJS("javascript:window.onAppError('导入失败: " + e.getMessage() + "');");
                }
            });
        }

        /**
         * 列出本地保存的所有对话树，方便前端在UI渲染导入列表
         */
        @JavascriptInterface
        public void listTrees() {
            singleThreadExecutor.submit(() -> {
                File dir = getTreesDirectory();
                File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
                JSONArray arr = new JSONArray();
                if (files != null) {
                    for (File f : files) {
                        arr.put(f.getName().replace(".json", ""));
                    }
                }
                runJS("javascript:window.onTreeList(" + arr.toString() + ");");
            });
        }
    }
}
