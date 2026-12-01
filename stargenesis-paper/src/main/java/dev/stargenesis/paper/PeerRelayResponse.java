package dev.stargenesis.paper;

import java.nio.charset.StandardCharsets;

final class PeerRelayResponse {
    private static final String TRUNCATION_NOTICE = "\n远程结果过长，输出已截断。";
    private static final int TRUNCATION_NOTICE_BYTES = TRUNCATION_NOTICE.getBytes(StandardCharsets.UTF_8).length;
    private PeerRelayResponse() { }

    static String bound(String response, int byteLimit, String emptyMessage) {
        if (response == null || response.isBlank()) return emptyMessage;
        if (response.getBytes(StandardCharsets.UTF_8).length <= byteLimit) return response;
        int byteBudget = byteLimit - TRUNCATION_NOTICE_BYTES;
        int bytes = 0;
        int offset = 0;
        while (offset < response.length()) {
            int codePoint = response.codePointAt(offset);
            int codePointBytes = utf8Bytes(codePoint);
            if (bytes + codePointBytes > byteBudget) break;
            bytes += codePointBytes;
            offset += Character.charCount(codePoint);
        }
        return response.substring(0, offset) + TRUNCATION_NOTICE;
    }

    private static int utf8Bytes(int codePoint) {
        if (codePoint < 0x80) return 1;
        if (codePoint < 0x800) return 2;
        if (codePoint >= 0x10000) return 4;
        // The JDK UTF-8 encoder replaces each isolated surrogate with one byte.
        return Character.isSurrogate((char) codePoint) ? 1 : 3;
    }
}
