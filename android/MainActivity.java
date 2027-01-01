package app.bio.writer;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.util.Base64;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.json.*;

public final class MainActivity extends Activity {
    private static final String EDITOR = "https://appassets.androidplatform.net/";
    private static final String KEY_ALIAS = "bio.github.token";
    private static final String PREFS = "bio_connection";
    private static final String COMMIT_MUTATION =
        "mutation Save($input:CreateCommitOnBranchInput!){createCommitOnBranch(input:$input){commit{oid url}}}";
    private static final int CHUNK = 200000;
    private static final int MAX_BODY = 13000000;
    private static final Pattern REPO_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]+/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*$");
    private static final Pattern WORKFLOW_PATTERN = Pattern.compile("^[a-zA-Z0-9_.-]+[.]ya?ml$");
    private static final Pattern SHA_PATTERN = Pattern.compile("^[a-f0-9]{40}$");
    private static final Pattern DIGITS_PATTERN = Pattern.compile("^[0-9]+$");

    private final ExecutorService network = Executors.newFixedThreadPool(3);
    private final Map<String, ChunkBuffer> incoming = new HashMap<>();

    private WebView editor, reader;
    private String pendingShare;
    private boolean editorReady;

    private void receiveShare(Intent intent) {
        if (!Intent.ACTION_SEND.equals(intent.getAction()) || !"text/plain".equals(intent.getType())) return;
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text == null || text.length() > 16384) return;
        pendingShare = text.toString();
        deliverShare();
    }

    private void deliverShare() {
        if (!editorReady || pendingShare == null || !EDITOR.equals(editor.getUrl())) return;
        show(false);
        editor.postWebMessage(new WebMessage("short:" + pendingShare), Uri.parse(EDITOR));
        pendingShare = null;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receiveShare(intent);
    }
    private Button article, browse, connection;
    private LinearLayout nav, root;
    private WebMessagePort editorPalette, readerPalette, bridgePort;
    private String editorColors, readerColors;
    private int active = Color.rgb(0,91,153), quiet = Color.DKGRAY;
    private volatile Config config = Config.EMPTY;
    private ValueCallback<Uri[]> photo;

    private static final class Config {
        static final Config EMPTY = new Config("", "", "publish.yml", "", "");
        final String repo, branch, workflow, drafts, token;
        final boolean connected;

        Config(String repo, String branch, String workflow, String drafts, String token) {
            this.repo = repo == null ? "" : repo;
            this.branch = branch == null ? "" : branch;
            this.workflow = workflow == null || workflow.isEmpty() ? "publish.yml" : workflow;
            this.drafts = drafts == null ? "" : drafts;
            this.token = token == null ? "" : token;
            this.connected = !this.repo.isEmpty() && !this.branch.isEmpty() && !this.token.isEmpty();
        }

        JSONObject info() {
            JSONObject out = new JSONObject();
            try {
                out.put("connected", connected);
                out.put("repo", connected ? repo : "");
                out.put("branch", branch);
                out.put("workflow", workflow);
                out.put("drafts", connected && !drafts.isEmpty());
                out.put("draftsRepo", connected ? drafts : "");
                out.put("login", false);
            } catch (JSONException ignored) { }
            return out;
        }
    }

    private static final class ChunkBuffer {
        final String[] parts;
        int received;
        int length;

        ChunkBuffer(int total) {
            this.parts = new String[total];
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        config = loadConfig();
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets pad = insets.getInsets(WindowInsets.Type.systemBars() |
                    WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                view.setPadding(pad.left, pad.top, pad.right, pad.bottom);
            }
            return insets;
        });
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        editor = surface(root);
        reader = surface(root);
        nav = new LinearLayout(this);
        nav.setBackgroundColor(Color.rgb(245,247,250));
        root.addView(nav, -1, -2);
        browse = tab(nav, "浏览", v -> show(true));
        tab(nav, "文章", v -> command("library"));
        article = tab(nav, "本文", v -> command("read"));
        tab(nav, "管理", v -> command("manage"));
        connection = tab(nav, config.connected ? "发布设置" : "连接发布", v -> showConnectionDialog());
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::navigateBack);
        }
        reader.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                palette(view, Blog.URL);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri link = request.getUrl();
                if (!request.isForMainFrame()) return false;
                if (!"https".equals(link.getScheme())) return true;
                if (Objects.equals(link.getHost(), Uri.parse(Blog.URL).getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, link)); }
                catch (ActivityNotFoundException ignored) { }
                return true;
            }
        });
        editor.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                                        FileChooserParams params) {
                if (photo != null) photo.onReceiveValue(null);
                photo = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
                try { startActivityForResult(intent, 7); }
                catch (ActivityNotFoundException err) { photo.onReceiveValue(null); photo = null; }
                return true;
            }
        });
        editor.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                if (EDITOR.equals(url)) {
                    palette(view, EDITOR);
                    openBridge();
                    editorReady = true;
                    deliverShare();
                }
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri link = request.getUrl();
                if (request.isForMainFrame() && "https".equals(link.getScheme()) &&
                        "github.com".equals(link.getHost())) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, link)); }
                    catch (ActivityNotFoundException ignored) { }
                }
                if (request.isForMainFrame() && "https".equals(link.getScheme()) &&
                    Objects.equals(link.getAuthority(), Uri.parse(Blog.URL).getAuthority())) {
                    reader.loadUrl(link.toString());
                    show(true);
                }
                return !"about".equals(link.getScheme());
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (!request.isForMainFrame() && "GET".equals(request.getMethod()) &&
                    url.startsWith("https://api.github.com/repos/")) return null;
                try {
                    String name, type;
                    if (url.equals(EDITOR)) {
                        name = "index.html"; type = "text/html";
                    } else if (url.equals(EDITOR + "client.js")) {
                        name = "client.js"; type = "text/javascript";
                    } else if (url.equals(EDITOR + "studio.css")) {
                        name = "studio.css"; type = "text/css";
                    } else if (url.equals(EDITOR + "icon.svg")) {
                        name = "icon.svg"; type = "image/svg+xml";
                    } else throw new FileNotFoundException();
                    return new WebResourceResponse(type, "UTF-8", 200, "OK", Collections.singletonMap(
                        "Content-Security-Policy", "default-src 'self'; connect-src 'self' https://api.github.com; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"),
                        getAssets().open(name));
                } catch (IOException ignored) {
                    return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", null, null);
                }
            }
        });
        show(false);
        if (state == null) receiveShare(getIntent());
        editor.loadUrl(EDITOR);
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        KeyStore.Entry entry = store.getEntry(KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
            KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return generator.generateKey();
    }

    private Config loadConfig() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String repo = prefs.getString("repo", Blog.REPO);
        String branch = prefs.getString("branch", Blog.BRANCH);
        String workflow = prefs.getString("workflow", "publish.yml");
        String drafts = prefs.getString("drafts", "");
        String ivB64 = prefs.getString("token_iv", "");
        String dataB64 = prefs.getString("token_data", "");
        String token = "";
        if (!ivB64.isEmpty() && !dataB64.isEmpty()) {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(),
                    new GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)));
                token = new String(cipher.doFinal(Base64.decode(dataB64, Base64.NO_WRAP)), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                prefs.edit().remove("token_iv").remove("token_data").apply();
            }
        }
        return new Config(repo, branch, workflow, drafts, token);
    }

    private void saveConfig(String repo, String branch, String workflow, String drafts, String token) throws Exception {
        SharedPreferences.Editor out = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        out.putString("repo", repo);
        out.putString("branch", branch);
        out.putString("workflow", workflow);
        out.putString("drafts", drafts);
        if (!token.isEmpty()) {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] encrypted = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
            out.putString("token_iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP));
            out.putString("token_data", Base64.encodeToString(encrypted, Base64.NO_WRAP));
        }
        if (!out.commit()) throw new IOException("无法保存加密凭据");
        config = new Config(repo, branch, workflow, drafts, token.isEmpty() ? config.token : token);
        connection.setText(config.connected ? "发布设置" : "连接发布");
        pushInfo();
    }

    private void clearToken() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove("token_iv").remove("token_data").apply();
        incoming.clear();
        config = new Config(config.repo, config.branch, config.workflow, config.drafts, "");
        connection.setText("连接发布");
        pushInfo();
    }

    private EditText field(LinearLayout parent, String label, String value, String hint, boolean secret) {
        TextView title = new TextView(this);
        title.setText(label);
        title.setTextSize(13);
        title.setPadding(0, 18, 0, 4);
        parent.addView(title);
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(hint);
        input.setText(value);
        input.setInputType(secret
            ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
            : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        parent.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return input;
    }

    private void showConnectionDialog() {
        Config current = config;
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(52, 24, 52, 16);
        scroll.addView(form);

        TextView note = new TextView(this);
        note.setText("手机直连 GitHub API 发布并触发 Actions 构建，无需电脑或 USB。Token 使用 Android Keystore 加密保存，不会进入编辑器页面。");
        note.setTextSize(13);
        form.addView(note);

        EditText repoInput = field(form, "仓库（owner/repo）", current.repo, "例如 octo/blog", false);
        EditText branchInput = field(form, "分支", current.branch.isEmpty() ? "site" : current.branch, "site", false);
        EditText workflowInput = field(form, "工作流文件", current.workflow, "publish.yml", false);
        EditText draftsInput = field(form, "私有草稿库（可选）", current.drafts, "留空则不启用", false);
        EditText tokenInput = field(form, "GitHub Fine-grained Token", "",
            current.connected ? "已加密保存，留空保持不变" : "需要 Contents 读写与 Actions 只读", true);

        TextView errorView = new TextView(this);
        errorView.setTextColor(Color.rgb(185, 45, 35));
        errorView.setTextSize(13);
        errorView.setPadding(0, 14, 0, 0);
        errorView.setVisibility(View.GONE);
        form.addView(errorView);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle("GitHub 发布设置")
            .setView(scroll)
            .setPositiveButton("保存并连接", null)
            .setNegativeButton("取消", null);
        if (current.connected) {
            builder.setNeutralButton("断开并清除", (d, w) -> clearToken());
        }
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String repo = repoInput.getText().toString().trim();
            String branch = branchInput.getText().toString().trim();
            String workflow = workflowInput.getText().toString().trim();
            String drafts = draftsInput.getText().toString().trim();
            String token = tokenInput.getText().toString().trim();
            if (workflow.isEmpty()) workflow = "publish.yml";
            String problem = null;
            if (!REPO_PATTERN.matcher(repo).matches()) problem = "请填写有效的仓库名称（owner/repo）";
            else if (branch.isEmpty() || branch.contains("..") || branch.contains(" ") || branch.contains("\n"))
                problem = "请填写有效的分支名称";
            else if (!WORKFLOW_PATTERN.matcher(workflow).matches())
                problem = "工作流文件名应为 .yml 或 .yaml";
            else if (!drafts.isEmpty() && (!REPO_PATTERN.matcher(drafts).matches() || drafts.equalsIgnoreCase(repo)))
                problem = "草稿库需为另一个私有仓库（owner/repo）";
            else if (token.isEmpty() && !current.connected)
                problem = "请填写 GitHub Token";
            if (problem != null) {
                errorView.setText(problem);
                errorView.setVisibility(View.VISIBLE);
                return;
            }
            try {
                saveConfig(repo, branch, workflow, drafts, token);
                tokenInput.setText("");
                dialog.dismiss();
            } catch (Exception err) {
                errorView.setText("无法加密保存 Token：" + err.getMessage());
                errorView.setVisibility(View.VISIBLE);
            }
        }));
        dialog.show();
    }

    private void openBridge() {
        if (bridgePort != null) bridgePort.close();
        incoming.clear();
        WebMessagePort[] ports = editor.createWebMessageChannel();
        bridgePort = ports[0];
        final WebMessagePort activePort = ports[0];
        activePort.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort port, WebMessage message) {
                if (port != bridgePort) return;
                handleBridgeMessage(message.getData());
            }
        });
        editor.postWebMessage(new WebMessage("bio-bridge", new WebMessagePort[]{ports[1]}), Uri.parse(EDITOR));
        pushInfo();
    }

    private void pushInfo() {
        if (bridgePort == null || isDestroyed()) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "info");
            msg.put("data", config.info());
            bridgePort.postMessage(new WebMessage(msg.toString()));
        } catch (JSONException ignored) { }
    }

    private void handleBridgeMessage(String raw) {
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONObject msg = new JSONObject(raw);
            if (!"req-chunk".equals(msg.optString("type"))) return;
            String id = msg.optString("id");
            int index = msg.optInt("index", -1);
            int total = msg.optInt("total", -1);
            String data = msg.optString("data", "");
            if (id.isEmpty() || id.length() > 80 || total < 1 || total > 80 || index < 0 || index >= total
                || data.length() > CHUNK + 1000) return;
            ChunkBuffer buffer = incoming.get(id);
            if (buffer == null) {
                if (incoming.size() > 16) incoming.clear();
                buffer = new ChunkBuffer(total);
                incoming.put(id, buffer);
            }
            if (buffer.parts.length != total || buffer.parts[index] != null) return;
            buffer.length += data.length();
            if (buffer.length > MAX_BODY) {
                incoming.remove(id);
                sendResponse(id, false, 413, "{\"message\":\"Request too large\"}");
                return;
            }
            buffer.parts[index] = data;
            buffer.received++;
            if (buffer.received == total) {
                incoming.remove(id);
                StringBuilder full = new StringBuilder(buffer.length);
                for (String part : buffer.parts) full.append(part);
                JSONObject req = new JSONObject(full.toString());
                String method = req.optString("method");
                String path = req.optString("path");
                String payload = req.isNull("payload") ? null : req.optString("payload", null);
                Config snapshot = config;
                network.execute(() -> performRequest(snapshot, id, method, path, payload));
            }
        } catch (Exception ignored) { }
    }

    private static boolean validRepoSuffix(String suffix) {
        if (suffix.startsWith("commits/") && suffix.length() > 8) return true;
        if (suffix.equals("commits")) return true;
        if (suffix.equals("pages")) return true;
        if (suffix.startsWith("contents/") && suffix.length() > 9) return true;
        if (suffix.startsWith("git/trees/") && SHA_PATTERN.matcher(suffix.substring(10)).matches()) return true;
        if (suffix.startsWith("actions/workflows/") && suffix.endsWith("/runs")) {
            String wf = suffix.substring(18, suffix.length() - 5);
            return WORKFLOW_PATTERN.matcher(wf).matches();
        }
        if (suffix.startsWith("actions/runs/") && suffix.endsWith("/jobs")) {
            String runId = suffix.substring(13, suffix.length() - 5);
            return DIGITS_PATTERN.matcher(runId).matches();
        }
        return false;
    }

    private static boolean allowedDraftGet(String drafts, String path, String base) {
        String prefix = "/repos/" + drafts;
        if (base.equals(prefix)) return true;
        if (!base.startsWith(prefix + "/")) return false;
        String suffix = base.substring(prefix.length() + 1);
        if (suffix.startsWith("commits/") && suffix.length() > 8) return true;
        if (suffix.startsWith("git/trees/") && SHA_PATTERN.matcher(suffix.substring(10)).matches()) return true;
        if (suffix.startsWith("git/blobs/") && SHA_PATTERN.matcher(suffix.substring(10)).matches()) return true;
        return false;
    }

    private static boolean allowRequest(Config cfg, String method, String path, String payload) {
        if (!cfg.connected || path == null || !path.startsWith("/") || path.startsWith("//")
            || path.contains("..") || path.contains("#") || path.contains("\\")
            || path.indexOf('\r') >= 0 || path.indexOf('\n') >= 0) return false;
        int q = path.indexOf('?');
        String base = q >= 0 ? path.substring(0, q) : path;
        if ("GET".equals(method)) {
            String repoPrefix = "/repos/" + cfg.repo + "/";
            if (base.startsWith(repoPrefix) && validRepoSuffix(base.substring(repoPrefix.length()))) return true;
            if (!cfg.drafts.isEmpty() && allowedDraftGet(cfg.drafts, path, base)) return true;
            return false;
        }
        if ("PUT".equals(method)) {
            return base.equals("/repos/" + cfg.repo + "/pages") && q < 0;
        }
        if ("POST".equals(method) && "/graphql".equals(path) && payload != null) {
            try {
                JSONObject body = new JSONObject(payload);
                if (!COMMIT_MUTATION.equals(body.optString("query"))) return false;
                String target = body.getJSONObject("variables").getJSONObject("input")
                    .getJSONObject("branch").getString("repositoryNameWithOwner");
                return target.equalsIgnoreCase(cfg.repo)
                    || (!cfg.drafts.isEmpty() && target.equalsIgnoreCase(cfg.drafts));
            } catch (JSONException ignored) {
                return false;
            }
        }
        return false;
    }

    private void performRequest(Config cfg, String id, String method, String path, String payload) {
        if (!allowRequest(cfg, method, path, payload)) {
            sendResponse(id, false, 403, "{\"message\":\"Blocked\"}");
            return;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://api.github.com" + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Authorization", "Bearer " + cfg.token);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "bio-android");
            if (payload != null && !"GET".equals(method)) {
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = conn.getResponseCode();
            if (status == 204) {
                sendResponse(id, true, 204, "{\"updated\":true}");
                return;
            }
            InputStream stream = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (stream != null) {
                StringBuilder out = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    char[] buf = new char[8192];
                    int n;
                    while ((n = reader.read(buf)) >= 0) {
                        if (out.length() + n > MAX_BODY) throw new IOException("Response too large");
                        out.append(buf, 0, n);
                    }
                }
                body = out.toString();
            }
            sendResponse(id, status >= 200 && status < 300, status, body);
        } catch (Exception err) {
            sendResponse(id, false, 0, "");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void sendResponse(String id, boolean ok, int status, String data) {
        final String payload = data == null ? "" : data;
        final int total = Math.max(1, (payload.length() + CHUNK - 1) / CHUNK);
        runOnUiThread(() -> {
            if (bridgePort == null || isDestroyed()) return;
            for (int i = 0; i < total; i++) {
                int start = i * CHUNK;
                int end = Math.min(payload.length(), start + CHUNK);
                try {
                    JSONObject msg = new JSONObject();
                    msg.put("type", "res-chunk");
                    msg.put("id", id);
                    msg.put("index", i);
                    msg.put("total", total);
                    msg.put("ok", ok);
                    msg.put("status", status);
                    msg.put("data", payload.substring(start, end));
                    bridgePort.postMessage(new WebMessage(msg.toString()));
                } catch (JSONException ignored) { }
            }
        });
    }

    private WebView surface(LinearLayout root) {
        WebView view = new WebView(this);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        return view;
    }

    private Button tab(LinearLayout nav, String label, View.OnClickListener handler) {
        Button action = new Button(this);
        action.setText(label);
        action.setTextSize(13);
        action.setPadding(0, 0, 0, 0);
        action.setSingleLine(true);
        action.setOnClickListener(handler);
        action.setBackgroundColor(Color.TRANSPARENT);
        nav.addView(action, new LinearLayout.LayoutParams(0, -2, 1));
        return action;
    }

    private void command(String name) {
        show(false);
        editor.postWebMessage(new WebMessage(name), Uri.parse(EDITOR));
    }

    private void palette(WebView view, String origin) {
        boolean publicPage = view == reader;
        WebMessagePort previous = publicPage ? readerPalette : editorPalette;
        if (previous != null) previous.close();
        WebMessagePort[] ports = view.createWebMessageChannel();
        if (publicPage) readerPalette = ports[0];
        else editorPalette = ports[0];
        ports[0].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort port, WebMessage message) {
                String data = message.getData();
                if (data == null || !data.matches("[a-z]{1,24}(,#[0-9a-fA-F]{6}){3}")) return;
                if (publicPage) {
                    if (port != readerPalette) return;
                    readerColors = data;
                    editor.postWebMessage(new WebMessage("theme:" + data.split(",")[0]), Uri.parse(EDITOR));
                } else {
                    if (port != editorPalette) return;
                    editorColors = data;
                }
                if (view.getVisibility() == View.VISIBLE) applyPalette(data);
            }
        });
        view.postWebMessage(new WebMessage("bio-palette", new WebMessagePort[]{ports[1]}), Uri.parse(origin));
    }

    private void applyPalette(String data) {
        if (data != null) {
            String[] parts = data.split(",");
            int background = Color.parseColor(parts[1]);
            active = Color.parseColor(parts[2]);
            quiet = Color.parseColor(parts[3]);
            nav.setBackgroundColor(background);
            root.setBackgroundColor(background);
            getWindow().getDecorView().setSystemUiVisibility(Color.luminance(background) > 0.45 ?
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        }
        for (int i = 0; i < nav.getChildCount(); i++) ((Button)nav.getChildAt(i)).setTextColor(quiet);
        (reader.getVisibility() == View.VISIBLE ? browse : article).setTextColor(active);
    }

    private void show(boolean reading) {
        if (reading) editor.postWebMessage(new WebMessage("read"), Uri.parse(EDITOR));
        editor.setVisibility(reading ? View.GONE : View.VISIBLE);
        reader.setVisibility(reading ? View.VISIBLE : View.GONE);
        applyPalette(reading ? readerColors : editorColors);
        if (reading && reader.getUrl() == null) reader.loadUrl(Blog.URL);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 7 && photo != null) {
            Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
            photo.onReceiveValue(uri != null && "content".equals(uri.getScheme()) ? new Uri[]{uri} : null);
            photo = null;
        }
    }

    private void navigateBack() {
        if (reader.getVisibility() == View.VISIBLE) {
            if (reader.canGoBack()) reader.goBack();
            else show(false);
            return;
        }
        // Only the packaged editor can consume Back. Never expose this port to the public reader.
        WebMessagePort[] reply = editor.createWebMessageChannel();
        reply[0].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort port, WebMessage message) {
                port.close();
                if ("root".equals(message.getData()) && !isDestroyed() &&
                        editor.getVisibility() == View.VISIBLE) moveTaskToBack(true);
            }
        });
        editor.postWebMessage(new WebMessage("back", new WebMessagePort[]{reply[1]}), Uri.parse(EDITOR));
    }

    @Override public void onBackPressed() {
        navigateBack();
    }

    @Override protected void onDestroy() {
        network.shutdownNow();
        if (bridgePort != null) bridgePort.close();
        if (editorPalette != null) editorPalette.close();
        if (readerPalette != null) readerPalette.close();
        editor.destroy();
        reader.destroy();
        super.onDestroy();
    }
}
