package dev.stargenesis.paper;

import java.nio.charset.StandardCharsets;

final class PeerRelayResponse {
    private static final String TRUNCATION_NOTICE = "\n远程结果过长，输出已截断。";
    private PeerRelayResponse() { }

    static String bound(String response, int byteLimit, String emptyMessage) {
        if (response == null || response.isBlank()) return emptyMessage;
        if (response.getBytes(StandardCharsets.UTF_8).length <= byteLimit) return response;
        int byteBudget = byteLimit
                - TRUNCATION_NOTICE.getBytes(StandardCharsets.UTF_8).length;
        StringBuilder bounded = new StringBuilder();
        int bytes = 0;
        for (int offset = 0; offset < response.length();) {
            int codePoint = response.codePointAt(offset);
            int codePointBytes = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + codePointBytes > byteBudget) break;
            bounded.appendCodePoint(codePoint);
            bytes += codePointBytes;
            offset += Character.charCount(codePoint);
        }
        return bounded.append(TRUNCATION_NOTICE).toString();
    }

}
