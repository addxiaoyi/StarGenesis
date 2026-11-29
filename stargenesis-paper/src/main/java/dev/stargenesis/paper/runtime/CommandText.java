package dev.stargenesis.paper.runtime;

/** Plain command text with a 512-code-point budget including any truncation marker. */
public final class CommandText {
    private CommandText() { }

    public static String plainLine(String value) {
        var result = new StringBuilder();
        int count = 0;
        for (int offset = 0; offset < value.length();) {
            int point = value.codePointAt(offset);
            offset += Character.charCount(point);
            if (++count == 512 && offset < value.length()) {
                result.append('…');
                break;
            }
            int type = Character.getType(point);
            if (type == Character.SURROGATE) point = '\uFFFD';
            else if (Character.isISOControl(point) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR || point == '§') point = ' ';
            result.appendCodePoint(point);
        }
        return result.toString();
    }
}
