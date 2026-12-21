package io.mobidive.app;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;

/** Shared wire-format invariants, with no Android or network dependencies. */
final class ChatProtocol {
    private ChatProtocol() {}

    // llama.cpp GBNF. Only constrain the wire format. No words from a task,
    // app names, control labels, or coordinates are baked into these rules.
    private static final String STRINGS =
            "q ::= [\"]\n"
          + "text ::= q ([^\"\\\\\\x00-\\x1F] | \"\\\\\" [\"\\\\/])+ q\n";
    static final String LISTEN_GRAMMAR =
            "root ::= \"{\" q \"kind\" q \":\" q (update | hold) \"}\"\n"
          + "update ::= (\"replace\" | \"append\") q \",\" q \"goal\" q \":\" text\n"
          + "hold ::= (\"cancel\" | \"wait\" | \"ignore\") q \",\" q \"goal\" q \":\" q q\n"
          + STRINGS;

    static String imageUrl(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4 || jpeg.length > 1_400_000
                || jpeg[0] != (byte) 0xff || jpeg[1] != (byte) 0xd8
                || jpeg[jpeg.length - 2] != (byte) 0xff || jpeg[jpeg.length - 1] != (byte) 0xd9) {
            throw new IllegalArgumentException("无效的 JPEG 画面");
        }
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg);
    }

    static String url(String raw) {
        URI uri;
        try {
            uri = URI.create(raw == null ? "" : raw.trim());
        } catch (IllegalArgumentException invalid) {
            // Never include the raw configuration (possibly containing credentials).
            throw new IllegalArgumentException("模型地址格式有误");
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        String path = uri.getRawPath();
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || uri.getRawAuthority().endsWith(":") || path == null
                || !path.matches("[a-zA-Z0-9._~/-]*") || path.contains("//")
                || !uri.normalize().equals(uri) || path.contains("/..")) {
            throw new IllegalArgumentException("请填写模型服务地址，不含凭据、参数或片段");
        }
        if (!"https".equals(scheme) && !("http".equals(scheme) && "127.0.0.1".equals(host))) {
            throw new IllegalArgumentException("远端模型必须使用 HTTPS，本机 HTTP 仅支持 127.0.0.1");
        }
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.isEmpty()) path = "/v1";
        if (path.endsWith("/v1")) path += "/chat/completions";
        if (!path.endsWith("/chat/completions")) {
            throw new IllegalArgumentException("地址应以 /v1 或 /chat/completions 结尾");
        }
        return scheme + "://" + uri.getRawAuthority() + path;
    }

    /** AudioRecord emits little-endian, 16-bit mono samples at 16 kHz. */
    static byte[] wav(byte[] pcm) {
        if (pcm == null || pcm.length == 0 || pcm.length > 30 * 32000 || (pcm.length & 1) != 0) {
            throw new IllegalArgumentException("无效的 PCM 语音片段");
        }
        return ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46464952).putInt(36 + pcm.length).putInt(0x45564157) // RIFF, WAVE
                .putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(16000).putInt(32000).putShort((short) 2).putShort((short) 16)
                .putInt(0x61746164).putInt(pcm.length).put(pcm).array(); // data
    }
}
