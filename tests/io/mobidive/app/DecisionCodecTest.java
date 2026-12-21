package io.mobidive.app;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Offline protocol tests. Only needs a JDK, no Android classes or network. */
public final class DecisionCodecTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void reject(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Malformed input accepted");
        } catch (IllegalArgumentException expected) {
            // Expected a closed failure.
        }
    }

    public static void main(String[] args) {
        String tap = "{\"op\":\"tap\",\"target\":7,\"text\":\"\",\"sensitive\":false}";
        Action a = DecisionCodec.action(" \n" + tap + "\t");
        check(a.executable() && a.target == 7 && a.op.equals("tap"));
        check(a.x == -1 && a.y == -1 && "#7".equals(a.destination()));
        check(a.sameMove(DecisionCodec.action(tap, true)));
        a = DecisionCodec.action(tap.replace("false", "true"));
        check(!a.executable() && a.sensitive);
        a = DecisionCodec.action("{\"text\":\"abc\",\"target\":2,\"sensitive\":false,\"op\":\"type\"}");
        check(a.sensitive && !a.executable() && "abc".equals(a.text));
        check(DecisionCodec.action(tap.replace("tap", "scroll_up")).executable());
        check(!DecisionCodec.action(tap.replace("tap", "done").replace("7", "0")).executable());
        for (String bad : new String[] {
                "", "[]", "null", "json\n" + tap, tap + tap, tap + "/*x*/",
                tap.replace("false", "\"false\""), tap.replace("false", "null"),
                tap.replace("7", "-1"), tap.replace("7", "1.1"), tap.replace("7", "07"),
                tap.replace("7", "0"), tap.replace("7", "1000000"), tap.replace("7", "\"7\""),
                tap.replace("tap", "type"), tap.replace("tap", "back"), tap.replace("tap", "run"),
                tap.replace("\"op\"", "op"), tap.replace("}", ",\"sensitive\":true}"),
                tap.replace("}", ",\"x\":true}"), tap.replace("}", ",}"),
                tap.replace(",\"sensitive\":false", "")}) {
            reject(() -> DecisionCodec.action(bad));
        }
        String point = "{\"op\":\"tap_xy\",\"target\":0,\"text\":\"\",\"x\":999,\"y\":0,\"sensitive\":false}";
        a = DecisionCodec.action(point, true);
        check(a.executable() && a.target == 0 && a.x == 999 && a.y == 0);
        check("(999,0)".equals(a.destination()));
        check(a.sameMove(DecisionCodec.action(point, true)));
        check(!a.sameMove(DecisionCodec.action(point.replace("999", "998"), true)));
        check(!a.sameMove(DecisionCodec.action(tap, true)));
        check(!DecisionCodec.action(point.replace("false", "true"), true).executable());
        reject(() -> DecisionCodec.action(point)); // no screenshot
        check(!new Action("tap_xy", 0, "", false).executable());
        check(!new Action("tap_xy", 0, "", false, 1, 1000).executable());
        check(!new Action("tap_xy", 1, "", false, 1, 1).executable());
        check(!new Action("tap", 1, "", false, 1, 1).executable());
        check(!new Action("tap", 1, "unexpected", false).executable());
        for (String bad : new String[] {
                point.replace("999", "1000"), point.replace("999", "-1"), point.replace("999", "0.5"),
                point.replace("999", "09"), point.replace("999", "\"999\""),
                point.replace("\"y\":0", "\"y\":1000"), point.replace("\"y\":0", "\"y\":true"),
                point.replace("\"target\":0", "\"target\":1"), point.replace("\"\"", "\"x\""),
                point.replace("\"x\":999,", ""), point.replace("\"y\":0,", ""),
                point.replace("\"x\":999", "\"y\":999"), point.replace("tap_xy", "back"),
                point.replace("}", ",\"extra\":0}"), point.replace(",\"sensitive\":false", ""),
                tap.replace("}", ",\"x\":5,\"y\":6}")}) {
            reject(() -> DecisionCodec.action(bad, true));
        }
        String replace = "{\"kind\":\"replace\",\"goal\":\"打开\\u641c索\\\"栏\\\"\"}";
        Update update = DecisionCodec.update(replace);
        check("replace".equals(update.kind) && "打开搜索\"栏\"".equals(update.goal));
        check("append".equals(DecisionCodec.update(replace.replace("replace", "append")).kind));
        for (String kind : new String[]{"cancel", "wait", "ignore"}) {
            Update u = DecisionCodec.update("{\"kind\":\"" + kind + "\",\"goal\":\"\"}");
            check(u.kind.equals(kind) && u.goal.isEmpty());
        }
        reject(() -> DecisionCodec.update(replace.replace("replace", "unknown")));
        reject(() -> DecisionCodec.update(replace.replace("replace", "cancel")));
        reject(() -> DecisionCodec.update(replace.replace("\\u641c", "\\u0000")));
        reject(() -> DecisionCodec.update(replace.replace("\\u641c", "\\uD800")));
        reject(() -> DecisionCodec.update(replace.replace("打开", "\\u0000打开")));
        reject(() -> DecisionCodec.update("{\"kind\":\"cancel\",\"goal\":\" \"}"));
        reject(() -> DecisionCodec.update("{\"kind\":\"replace\",\"goal\":\"   \"}"));
        reject(() -> DecisionCodec.action(null));

        check(ChatProtocol.url("http://127.0.0.1:48780")
                .equals("http://127.0.0.1:48780/v1/chat/completions"));
        check(ChatProtocol.url("https://example.invalid/a/v1/")
                .equals("https://example.invalid/a/v1/chat/completions"));
        for (String bad : new String[] {
                null, "", "http://localhost", "http://127.0.0.1.invalid", "file:///v1",
                "https://token@example.invalid", "https://example.invalid?secret=hidden",
                "http://127.0.0.1:65536", "http://127.0.0.1@elsewhere.invalid",
                "http://127.0.0.1:80#fragment", "https://example.invalid/../v1",
                "http://127.0.0.1\\@example.invalid", "https://example.invalid/a%2fb/v1"}) {
            reject(() -> ChatProtocol.url(bad));
        }
        byte[] pcm = {1, 2, 3, 4};
        byte[] wav = ChatProtocol.wav(pcm);
        ByteBuffer header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        check(wav.length == 48 && header.getInt(4) == 40 && header.getInt(24) == 16000);
        check(header.getInt(28) == 32000 && header.getShort(34) == 16 && header.getInt(40) == 4);
        check(Arrays.equals(Arrays.copyOfRange(wav, 44, wav.length), pcm));
        reject(() -> ChatProtocol.wav(new byte[1]));
        reject(() -> ChatProtocol.wav(new byte[0]));

        byte[] jpeg = {(byte) 0xff, (byte) 0xd8, 1, 2, (byte) 0xff, (byte) 0xd9};
        check("data:image/jpeg;base64,/9gBAv/Z".equals(ChatProtocol.imageUrl(jpeg)));
        reject(() -> ChatProtocol.imageUrl(null));
        reject(() -> ChatProtocol.imageUrl(pcm));
        reject(() -> ChatProtocol.imageUrl(Arrays.copyOf(jpeg, jpeg.length - 1)));
        System.out.println("DecisionCodecTest passed");
    }
}
