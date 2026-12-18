package com.example.remotebot;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Telegram Bot API HTTP wrapper।
 *
 * বৈশিষ্ট্য:
 * - getUpdates (long-polling)
 * - sendMessage (HTML parse_mode সাপোর্ট)
 * - sendMessageWithKeyboard (ReplyKeyboardMarkup / InlineKeyboardMarkup উভয়ই)
 * - editMessageText / editMessageReplyMarkup (ইনলাইন মেনুর জন্য)
 * - answerCallbackQuery (callback_query লোডিং স্টেট সরাতে)
 * - sendPhoto / sendDocument / sendVideo / sendAudio (সঠিক MIME type সহ)
 * - sendMediaGroup (একবারে ১০টি পর্যন্ত ছবি)
 * - downloadFile
 *
 * Fix: পূর্বে multipartUpload সব ফাইলে application/octet-stream পাঠাত,
 * ফলে Telegram-এ ছবির প্রিভিউ দেখা যেত না। এখন 확장ক অনুযায়ী সঠিক
 * MIME type পাঠানো হয় (image/jpeg, video/mp4, audio/mp4 ইত্যাদি)।
 */
public class TelegramApi {

    private final String token;
    private static final String BASE = "https://api.telegram.org/bot";

    public TelegramApi(String token) {
        this.token = token;
    }

    // ==================== LONG POLLING ====================

    public JSONArray getUpdates(long offset, int timeoutSec) throws Exception {
        String url = BASE + token + "/getUpdates?timeout=" + timeoutSec
                + (offset > 0 ? "&offset=" + offset : "");
        String body = httpGet(url);
        JSONObject obj = new JSONObject(body);
        if (!obj.optBoolean("ok", false)) {
            throw new IOException("Telegram error: " + body);
        }
        return obj.optJSONArray("result");
    }

    // ==================== SEND MESSAGE ====================

    public void sendMessage(long chatId, String text) {
        try {
            if (text == null) return;
            if (text.length() > 4000) {
                text = text.substring(0, 4000) + "\n...[truncated]";
            }
            String url = BASE + token + "/sendMessage?chat_id=" + chatId
                    + "&text=" + URLEncoder.encode(text, "UTF-8")
                    + "&parse_mode=HTML";
            httpGet(url);
        } catch (Exception ignored) {
        }
    }

    public void sendMessageWithKeyboard(long chatId, String text,
                                        String replyMarkupJson) {
        try {
            if (text == null) text = ".";
            if (text.length() > 4000) {
                text = text.substring(0, 4000) + "\n...[truncated]";
            }
            JSONObject payload = new JSONObject();
            payload.put("chat_id", chatId);
            payload.put("text", text);
            payload.put("parse_mode", "HTML");
            if (replyMarkupJson != null && !replyMarkupJson.isEmpty()) {
                payload.put("reply_markup", new JSONObject(replyMarkupJson));
            }
            httpPostJson(BASE + token + "/sendMessage", payload.toString());
        } catch (Exception ignored) {
        }
    }

    // ==================== INLINE KEYBOARD EDIT APIs ====================

    public void answerCallbackQuery(String callbackQueryId, String text) {
        try {
            String url = BASE + token + "/answerCallbackQuery?callback_query_id="
                    + URLEncoder.encode(callbackQueryId, "UTF-8")
                    + (text != null && !text.isEmpty()
                    ? "&text=" + URLEncoder.encode(text, "UTF-8") : "");
            httpGet(url);
        } catch (Exception ignored) {
        }
    }

    public void editMessageText(long chatId, int messageId, String text,
                                String inlineKeyboardJson) {
        try {
            if (text == null) text = ".";
            if (text.length() > 4000) {
                text = text.substring(0, 4000) + "\n...[truncated]";
            }
            JSONObject payload = new JSONObject();
            payload.put("chat_id", chatId);
            payload.put("message_id", messageId);
            payload.put("text", text);
            payload.put("parse_mode", "HTML");
            if (inlineKeyboardJson != null) {
                payload.put("reply_markup", new JSONObject(inlineKeyboardJson));
            }
            httpPostJson(BASE + token + "/editMessageText", payload.toString());
        } catch (Exception ignored) {
        }
    }

    public void editMessageReplyMarkup(long chatId, int messageId,
                                       String inlineKeyboardJson) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("chat_id", chatId);
            payload.put("message_id", messageId);
            if (inlineKeyboardJson != null) {
                payload.put("reply_markup", new JSONObject(inlineKeyboardJson));
            }
            httpPostJson(BASE + token + "/editMessageReplyMarkup", payload.toString());
        } catch (Exception ignored) {
        }
    }

    // ==================== FILE UPLOAD ====================

    public void sendDocument(long chatId, File file, String caption) {
        try {
            multipartUpload(BASE + token + "/sendDocument", chatId,
                    "document", file, caption);
        } catch (Exception ignored) {
        }
    }

    public void sendPhoto(long chatId, File file, String caption) {
        try {
            multipartUpload(BASE + token + "/sendPhoto", chatId,
                    "photo", file, caption);
        } catch (Exception e) {
            sendMessage(chatId, "photo send err: " + e.getMessage());
        }
    }

    public void sendVideo(long chatId, File file, String caption) {
        try {
            multipartUpload(BASE + token + "/sendVideo", chatId,
                    "video", file, caption);
        } catch (Exception ignored) {
        }
    }

    public void sendAudio(long chatId, File file, String caption) {
        try {
            multipartUpload(BASE + token + "/sendAudio", chatId,
                    "audio", file, caption);
        } catch (Exception ignored) {
        }
    }

    /**
     * একবারে ২-১০টি ছবি পাঠান (sendMediaGroup)।
     * files.size() == 1 হলে sendPhoto-তে ফলব্যাক করবে।
     * ১০ এর বেশি হলে প্রথম ১০টি পাঠাবে (batching কলারের কাজ)।
     */
    public void sendMediaGroup(long chatId, List<File> files, List<String> captions) {
        try {
            if (files == null || files.isEmpty()) return;
            if (files.size() == 1) {
                sendPhoto(chatId, files.get(0),
                        (captions != null && !captions.isEmpty()) ? captions.get(0) : "");
                return;
            }
            int limit = Math.min(files.size(), 10);
            String boundary = "----MediaGroupBoundary" + System.currentTimeMillis();
            HttpURLConnection conn = (HttpURLConnection)
                    new URL(BASE + token + "/sendMediaGroup").openConnection();
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type",
                    "multipart/form-data; boundary=" + boundary);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(300000);

            try (OutputStream out = conn.getOutputStream()) {
                writeField(out, boundary, "chat_id", String.valueOf(chatId));

                StringBuilder mediaJson = new StringBuilder("[");
                for (int i = 0; i < limit; i++) {
                    if (i > 0) mediaJson.append(",");
                    String cap = (captions != null && i < captions.size())
                            ? captions.get(i) : "";
                    JSONObject item = new JSONObject();
                    item.put("type", "photo");
                    item.put("media", "attach://file" + i);
                    if (cap != null && !cap.isEmpty()) item.put("caption", cap);
                    mediaJson.append(item.toString());
                }
                mediaJson.append("]");
                writeField(out, boundary, "media", mediaJson.toString());

                for (int i = 0; i < limit; i++) {
                    File f = files.get(i);
                    String mime = guessMimeType(f.getName());
                    out.write(("--" + boundary + "\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.write(("Content-Disposition: form-data; name=\"file" + i
                            + "\"; filename=\"" + f.getName() + "\"\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.write(("Content-Type: " + mime + "\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    try (FileInputStream fis = new FileInputStream(f)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = fis.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                }
                out.write(("--" + boundary + "--\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            conn.getResponseCode();
            conn.disconnect();
        } catch (Exception e) {
            sendMessage(chatId, "media group err: " + e.getMessage());
        }
    }

    // ==================== FILE DOWNLOAD ====================

    public File downloadFile(String fileId, File destDir) throws Exception {
        String infoUrl = BASE + token + "/getFile?file_id="
                + URLEncoder.encode(fileId, "UTF-8");
        JSONObject info = new JSONObject(httpGet(infoUrl));
        String filePath = info.getJSONObject("result").getString("file_path");
        String downloadUrl = "https://api.telegram.org/file/bot"
                + token + "/" + filePath;

        HttpURLConnection conn = (HttpURLConnection)
                new URL(downloadUrl).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(120000);
        if (!destDir.exists()) destDir.mkdirs();
        File out = new File(destDir, new File(filePath).getName());
        try (InputStream in = conn.getInputStream();
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        } finally {
            conn.disconnect();
        }
        return out;
    }

    // ==================== LOW-LEVEL HTTP ====================

    private String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(urlStr).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(35000);
        conn.setRequestMethod("GET");
        int code = conn.getResponseCode();
        InputStream stream = (code >= 200 && code < 300)
                ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (stream != null) {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
        }
        conn.disconnect();
        return sb.toString();
    }

    private String httpPostJson(String urlStr, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(urlStr).openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type",
                "application/json; charset=utf-8");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(35000);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream stream = (code >= 200 && code < 300)
                ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (stream != null) {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
        }
        conn.disconnect();
        return sb.toString();
    }

    private void multipartUpload(String urlStr, long chatId, String field,
                                 File file, String caption) throws Exception {
        String boundary = "----BotBoundary" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection)
                new URL(urlStr).openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type",
                "multipart/form-data; boundary=" + boundary);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(300000);

        try (OutputStream out = conn.getOutputStream()) {
            writeField(out, boundary, "chat_id", String.valueOf(chatId));
            if (caption != null && !caption.isEmpty()) {
                writeField(out, boundary, "caption", caption);
            }

            String mime = guessMimeType(file.getName());
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + field
                    + "\"; filename=\"" + file.getName() + "\"\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Type: " + mime + "\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) > 0) out.write(buf, 0, n);
            }
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    private void writeField(OutputStream out, String boundary, String name,
                            String value) throws IOException {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(value.getBytes(StandardCharsets.UTF_8));
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    // ==================== MIME TYPE HELPER ====================

    private String guessMimeType(String filename) {
        if (filename == null) return "application/octet-stream";
        String l = filename.toLowerCase(Locale.ROOT);
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".gif")) return "image/gif";
        if (l.endsWith(".bmp")) return "image/bmp";
        if (l.endsWith(".heic")) return "image/heic";
        if (l.endsWith(".mp4")) return "video/mp4";
        if (l.endsWith(".mkv")) return "video/x-matroska";
        if (l.endsWith(".webm")) return "video/webm";
        if (l.endsWith(".3gp")) return "video/3gpp";
        if (l.endsWith(".m4a")) return "audio/mp4";
        if (l.endsWith(".mp3")) return "audio/mpeg";
        if (l.endsWith(".ogg") || l.endsWith(".opus")) return "audio/ogg";
        if (l.endsWith(".wav")) return "audio/wav";
        if (l.endsWith(".amr")) return "audio/amr";
        if (l.endsWith(".pdf")) return "application/pdf";
        if (l.endsWith(".txt")) return "text/plain";
        if (l.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }
}