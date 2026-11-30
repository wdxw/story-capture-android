package cn.storycapture.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

final class StoryApi {
    enum Protocol {
        OPENAI("OpenAI 兼容", "https://api.openai.com/v1", "/chat/completions"),
        ANTHROPIC("Anthropic Messages", "https://api.anthropic.com/v1", "/messages");

        final String label;
        final String defaultBase;
        final String generationPath;

        Protocol(String label, String defaultBase, String generationPath) {
            this.label = label;
            this.defaultBase = defaultBase;
            this.generationPath = generationPath;
        }
    }

    static final int MAX_IMAGES = 12;
    static final int MAX_IMAGE_MIB = 16;
    static final int MAX_ANALYSIS = 100_000;
    static final int MAX_PROMPT = 20_000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CHAT_CHARACTERS = 300_000;
    private static final String DIAGRAM_FORMAT = "如果用户希望查看流程图，请把 Mermaid flowchart 或 graph 语法放在完整的 ```mermaid 代码块中。";

    record Endpoint(Protocol protocol, String base, String workspace) {}
    record Generation(String text, boolean incomplete) {}
    record Turn(String user, String assistant) {}

    static final class ReplyControl {
        private volatile HttpsURLConnection connection;
        private volatile boolean stopped;

        boolean stopped() { return stopped; }

        void stop() {
            stopped = true;
            HttpsURLConnection active = connection;
            if (active != null) java.util.concurrent.CompletableFuture.runAsync(active::disconnect);
        }

        void attach(HttpsURLConnection active) throws IOException {
            connection = active;
            if (stopped) throw new IOException("已停止回复。");
        }
    }

    static String normalizeBase(Protocol protocol, String input) {
        try {
            URI uri = new URI(input.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new URISyntaxException("", "Invalid API base");
            }
            String path = uri.normalize().getPath().replaceAll("/+$", "");
            if (path.endsWith(protocol.generationPath)) path = path.substring(0, path.length() - protocol.generationPath.length());
            if (path.endsWith("/models")) path = path.substring(0, path.length() - "/models".length());
            if (path.isEmpty()) path = "/v1";
            int port = uri.getPort() == 443 ? -1 : uri.getPort();
            return new URI("https", null, uri.getHost().toLowerCase(Locale.ROOT), port, path, null, null)
                    .normalize().toASCIIString();
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("请输入有效的 HTTPS API 地址，例如 " + protocol.defaultBase);
        }
    }

    static String validateKey(String input) {
        String key = input.trim();
        if (key.length() < 1 || key.length() > 4096 || !key.matches("[!-~]+")) {
            throw new IllegalArgumentException("密钥应为一行文本，不含空格。");
        }
        return key;
    }

    static String validateModel(String input) {
        String model = input.trim();
        if (model.isEmpty() || model.length() > 512 || model.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请从模型列表选择，或输入模型 ID。");
        }
        return model;
    }

    static String validateWorkspace(String input) {
        String workspace = input.trim();
        if (!workspace.isEmpty() && !workspace.matches("wrkspc_[A-Za-z0-9]{1,128}")) {
            throw new IllegalArgumentException("请输入有效的 Anthropic 工作区 ID，或留空。");
        }
        return workspace;
    }

    static List<String> models(Endpoint endpoint, String key) throws IOException {
        TreeSet<String> models = new TreeSet<>();
        boolean anthropic = endpoint.protocol() == Protocol.ANTHROPIC;
        String path = anthropic ? "/models?limit=100" : "/models";
        HashSet<String> cursors = new HashSet<>();
        for (int page = 0; page < 20; page++) {
            JSONObject response = request(endpoint, path, key, null);
            JSONArray data = response.optJSONArray("data");
            if (data == null) throw new IOException("模型列表格式无法识别，可手动填写模型 ID。");
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                if (item == null || !(item.opt("id") instanceof String id)) continue;
                try {
                    models.add(validateModel(id));
                } catch (IllegalArgumentException ignored) {
                    // Provider metadata can contain unavailable entries.
                }
            }
            if (!anthropic || !response.optBoolean("has_more")) return new ArrayList<>(models);
            if (!(response.opt("last_id") instanceof String last) || last.isEmpty()
                    || last.length() > 512 || !cursors.add(last)) break;
            path = "/models?limit=100&after_id=" + URLEncoder.encode(last, "UTF-8");
        }
        throw new IOException("无法读取完整模型列表，可手动填写模型 ID。");
    }

    static Generation chat(Endpoint endpoint, String key, String model, List<Turn> history, String question,
                           List<File> images, boolean high, ReplyControl control, Consumer<String> onText) throws IOException {
        if (question.trim().isEmpty() || question.length() > MAX_PROMPT) {
            throw new IllegalArgumentException("请输入消息，最多 " + MAX_PROMPT + " 字符。");
        }
        long characters = question.length();
        for (Turn turn : history) characters += (long) turn.user().length() + turn.assistant().length();
        if (characters > MAX_CHAT_CHARACTERS) throw new IOException("这段对话已达到上下文大小限制，请开启新对话。");
        var body = new ChatRequest(endpoint.protocol(), validateModel(model), history, question, images, high);
        return exchange(endpoint, endpoint.protocol().generationPath, key, body, control, (input, type) -> {
            if (type != null && type.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
                return readReply(endpoint.protocol(), input, control, onText);
            }
            return decodeReply(endpoint.protocol(), json(input));
        });
    }

    private static Generation decodeReply(Protocol protocol, JSONObject response) throws IOException {
        String text;
        boolean incomplete;
        if (protocol == Protocol.ANTHROPIC) {
            text = outputText(response.opt("content"));
            incomplete = "max_tokens".equals(response.optString("stop_reason"));
        } else {
            JSONArray choices = response.optJSONArray("choices");
            JSONObject choice = choices == null ? null : choices.optJSONObject(0);
            JSONObject message = choice == null ? null : choice.optJSONObject("message");
            text = message == null ? "" : outputText(message.opt("content"));
            incomplete = choice != null && "length".equals(choice.optString("finish_reason"));
        }
        return finishReply(text, incomplete);
    }

    private static Generation finishReply(String text, boolean incomplete) throws IOException {
        if (text.trim().isEmpty()) throw new IOException("模型未返回正文，可以调整消息后重试。");
        if (text.length() > MAX_ANALYSIS) throw new IOException("回复过长，请让模型输出更短的内容。");
        return new Generation(text, incomplete);
    }

    private static String outputText(Object content) {
        if (content instanceof String text) return text;
        if (!(content instanceof JSONArray parts)) return "";
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part != null && "text".equals(part.optString("type", "text"))
                    && part.opt("text") instanceof String piece) text.append(piece);
        }
        return text.toString();
    }

    private static JSONObject request(Endpoint endpoint, String path, String key, ChatRequest body) throws IOException {
        return exchange(endpoint, path, key, body, null, (input, type) -> json(input));
    }

    private static JSONObject json(InputStream input) throws IOException {
        try {
            return new JSONObject(readText(input, MAX_RESPONSE_BYTES));
        } catch (JSONException error) {
            throw new IOException("API 返回了无法识别的 JSON，请检查地址和接口类型。");
        }
    }

    private interface Decoder<T> {
        T read(InputStream input, String contentType) throws IOException;
    }

    private static <T> T exchange(Endpoint endpoint, String path, String key, ChatRequest body,
                                  ReplyControl control, Decoder<T> decoder) throws IOException {
        URI url = URI.create(normalizeBase(endpoint.protocol(), endpoint.base()) + path);
        HttpsURLConnection connection = (HttpsURLConnection) url.toURL().openConnection();
        try {
            if (control != null) control.attach(connection);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(body == null ? 30_000 : 180_000);
            connection.setUseCaches(false);
            if (endpoint.protocol() == Protocol.ANTHROPIC) {
                connection.setRequestProperty("x-api-key", validateKey(key));
                connection.setRequestProperty("anthropic-version",
                        "api.anthropic.com".equals(url.getHost()) ? "2026-10-21" : "2023-06-01");
                String workspace = validateWorkspace(endpoint.workspace());
                if (!workspace.isEmpty()) connection.setRequestProperty("anthropic-workspace-id", workspace);
            } else {
                connection.setRequestProperty("Authorization", "Bearer " + validateKey(key));
            }
            connection.setRequestProperty("Accept", body == null ? "application/json" : "text/event-stream, application/json");
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = new BufferedOutputStream(connection.getOutputStream())) {
                    body.write(output);
                }
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException(statusMessage(status, body));
            try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
                return decoder.read(input, connection.getContentType());
            }
        } finally {
            if (control != null) control.connection = null;
            connection.disconnect();
        }
    }

    private static String statusMessage(int status, ChatRequest body) {
        return switch (status) {
            case 400, 415, 422 -> body == null ? "API 拒绝了模型列表请求，请检查地址。"
                    : body.high ? "API 拒绝了请求。若模型不支持高思考，请切回「模型默认」后重试。"
                    : "API 拒绝了请求，请检查模型是否支持图片和当前对话长度。";
            case 401, 403 -> "API 拒绝访问，请检查密钥和模型权限。";
            case 402 -> "API 提示额度不足，请检查服务商账户。";
            case 404 -> body != null ? "找不到解析接口或所选模型，请检查 API 地址和模型 ID。" : "未找到模型列表接口，可检查地址或手动填写模型 ID。";
            case 413 -> "服务器认为图片太大，请缩小所选范围后再试。";
            case 429 -> "API 请求受限，请稍后重试或检查账户额度。";
            default -> status >= 300 && status < 400 ? "API 地址返回了跳转，请填写服务商的最终 HTTPS 地址。"
                    : "API 请求失败（HTTP " + status + "）。";
        };
    }

    private static Generation readReply(Protocol protocol, InputStream input, ReplyControl control,
                                        Consumer<String> onText) throws IOException {
        StringBuilder answer = new StringBuilder();
        StringBuilder event = new StringBuilder();
        String stopReason = "";
        boolean complete = false;
        try {
            var reader = new BufferedReader(new InputStreamReader(new FilterInputStream(input) {
                int remaining = 12 * 1024 * 1024;

                @Override public int read(byte[] bytes, int start, int count) throws IOException {
                    if (remaining < 1) throw new IOException("回复流超过大小限制。");
                    int read = in.read(bytes, start, Math.min(count, remaining));
                    if (read > 0) remaining -= read;
                    return read;
                }
            }, StandardCharsets.UTF_8));
            for (String line; !control.stopped() && (line = reader.readLine()) != null;) {
                if (line.startsWith("data:")) {
                    String value = line.substring(5);
                    if (event.length() > 0) event.append('\n');
                    event.append(value.startsWith(" ") ? value.substring(1) : value);
                    if (event.length() > MAX_RESPONSE_BYTES) throw new IOException("回复消息超过大小限制。");
                } else if (line.isEmpty() && event.length() > 0) {
                    String data = event.toString();
                    event.setLength(0);
                    if ("[DONE]".equals(data.trim())) { complete = true; break; }
                    JSONObject chunk = new JSONObject(data);
                    if (chunk.has("error")) throw new IOException("模型服务中断了回复，可稍后重试。");
                    String piece = "";
                    if (protocol == Protocol.ANTHROPIC) {
                        String kind = chunk.optString("type");
                        JSONObject delta = chunk.optJSONObject("delta");
                        if ("message_stop".equals(kind)) { complete = true; break; }
                        if ("message_delta".equals(kind) && delta != null) stopReason = delta.optString("stop_reason", "");
                        if ("content_block_delta".equals(kind) && delta != null && "text_delta".equals(delta.optString("type"))) {
                            piece = outputText(delta.opt("text"));
                        }
                    } else {
                        JSONArray choices = chunk.optJSONArray("choices");
                        JSONObject choice = choices == null ? null : choices.optJSONObject(0);
                        if (choice != null) {
                            if (choice.opt("finish_reason") instanceof String reason) stopReason = reason;
                            JSONObject delta = choice.optJSONObject("delta");
                            if (delta != null) piece = outputText(delta.opt("content"));
                        }
                    }
                    if (!piece.isEmpty()) {
                        int accepted = Math.min(piece.length(), MAX_ANALYSIS - answer.length());
                        answer.append(piece, 0, accepted);
                        onText.accept(piece.substring(0, accepted));
                        if (accepted < piece.length()) break;
                    }
                }
            }
        } catch (IOException | JSONException error) {
            if (answer.toString().trim().isEmpty()) {
                if (error instanceof IOException io) throw io;
                throw new IOException("API 返回了无法识别的流式回复。");
            }
        }
        if (protocol == Protocol.OPENAI && !stopReason.isEmpty()) complete = true;
        return finishReply(answer.toString(), control.stopped() || !complete
                || "length".equals(stopReason) || "max_tokens".equals(stopReason));
    }

    static String readText(InputStream input, int limit) throws IOException {
        var output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (output.size() + count > limit) throw new IOException("读取内容超出大小限制。");
            output.write(buffer, 0, count);
        }
        String text = new String(output.toByteArray(), StandardCharsets.UTF_8);
        return text.startsWith("\ufeff") ? text.substring(1) : text;
    }

    static String failureMessage(Throwable failure) {
        Throwable error = failure instanceof CompletionException ? failure.getCause() : failure;
        if (error instanceof SocketTimeoutException) return "API 请求超时，请检查网络或稍后重试。";
        if (error instanceof SSLException) return "无法验证 API 的 HTTPS 连接，请检查地址和证书。";
        if (error != null && (error.getClass() == IOException.class || error instanceof IllegalArgumentException)) {
            return error.getMessage();
        }
        return "无法完成操作，请检查网络和 API 地址。";
    }

    private static byte[] utf8(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static void checkAnthropicImage(File image, long size) throws IOException {
        if (((size + 2) / 3) * 4 > 10_000_000) {
            throw new IOException("有图片超过 Anthropic 的单张大小限制，请改用原图或减少每张长图的截图数。");
        }
        try (DataInputStream png = new DataInputStream(new BufferedInputStream(new FileInputStream(image)))) {
            if (png.readLong() != 0x89504e470d0a1a0aL || png.readInt() != 13 || png.readInt() != 0x49484452) {
                throw new IOException("有图片无法读取，请重新选择。");
            }
            int width = png.readInt();
            int height = png.readInt();
            if (width < 1 || height < 1) throw new IOException("有图片无法读取，请重新选择。");
            if (width > 8000 || height > 8000) {
                throw new IOException("Anthropic 单张图片最长边为 8000 像素，请改用原图或减少每张长图的截图数。");
            }
        }
    }

    private static final class ChatRequest {
        private static final byte[] END_IMAGE = utf8("\"}}");
        private final byte[] start;
        private final byte[] end;
        private final List<File> images;
        private final List<byte[]> headers = new ArrayList<>();
        private final long length;
        private final boolean high;

        ChatRequest(Protocol protocol, String model, List<Turn> history, String question, List<File> images,
                    boolean high) throws IOException {
            if (images.size() > MAX_IMAGES) {
                throw new IllegalArgumentException("每个对话最多关联 " + MAX_IMAGES + " 张图片。");
            }
            boolean anthropic = protocol == Protocol.ANTHROPIC;
            this.images = images;
            this.high = high;
            String options = anthropic ? anthropicOptions(model, high) : high ? ",\"reasoning_effort\":\"high\"" : "";
            start = utf8("{\"model\":" + JSONObject.quote(model)
                    + options + ",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":"
                    + JSONObject.quote((history.isEmpty() ? question : history.get(0).user()) + "\n\n" + DIAGRAM_FORMAT) + "}");
            StringBuilder ending = new StringBuilder("]}");
            for (int index = 0; index < history.size(); index++) {
                Turn turn = history.get(index);
                if (index > 0) appendMessage(ending, "user", turn.user());
                appendMessage(ending, "assistant", turn.assistant());
            }
            if (!history.isEmpty()) appendMessage(ending, "user", question);
            end = utf8(ending.append("]}").toString());
            long fileBytes = 0;
            long requestBytes = start.length + end.length;
            for (File image : images) {
                long size = image.length();
                if (!image.isFile() || size < 1) throw new IOException("有图片无法读取，请重新选择。");
                fileBytes += size;
                if (fileBytes > MAX_IMAGE_MIB * 1024L * 1024L) {
                    throw new IOException("图片总大小超过 " + MAX_IMAGE_MIB + " MiB，请缩小所选范围。");
                }
                if (anthropic) checkAnthropicImage(image, size);
                String imageHeader = anthropic
                        ? "},{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":\"image/png\",\"data\":\""
                        : "},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,";
                byte[] header = utf8(",{\"type\":\"text\",\"text\":" + JSONObject.quote("截图 " + image.getName())
                        + imageHeader);
                headers.add(header);
                requestBytes += header.length + ((size + 2) / 3) * 4 + END_IMAGE.length;
            }
            length = requestBytes;
        }

        private static String anthropicOptions(String model, boolean high) {
            if (!high) return ",\"max_tokens\":4096";
            String name = model.toLowerCase(Locale.ROOT);
            if (name.matches("(?:.*[/.:])?claude-(?:opus|sonnet|haiku)-4(?:-[015])?(?:-\\d{8})?(?:-latest)?")
                    || name.matches("(?:.*[/.:])?claude-3-7-sonnet(?:-\\d{8}|-latest)?")) {
                return ",\"max_tokens\":16384,\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":8192}";
            }
            return ",\"max_tokens\":16384,\"thinking\":{\"type\":\"adaptive\"},\"output_config\":{\"effort\":\"high\"}";
        }

        private static void appendMessage(StringBuilder json, String role, String text) {
            json.append(",{\"role\":\"").append(role).append("\",\"content\":")
                    .append(JSONObject.quote(text)).append('}');
        }

        void write(OutputStream output) throws IOException {
            output.write(start);
            byte[] buffer = new byte[8192];
            var unclosed = new FilterOutputStream(output) {
                @Override public void write(byte[] bytes, int offset, int count) throws IOException {
                    out.write(bytes, offset, count);
                }
                @Override public void close() { }
            };
            for (int i = 0; i < images.size(); i++) {
                output.write(headers.get(i));
                try (InputStream input = new FileInputStream(images.get(i));
                     OutputStream encoded = Base64.getEncoder().wrap(unclosed)) {
                    for (int count; (count = input.read(buffer)) != -1;) encoded.write(buffer, 0, count);
                }
                output.write(END_IMAGE);
            }
            output.write(end);
        }
    }
}
