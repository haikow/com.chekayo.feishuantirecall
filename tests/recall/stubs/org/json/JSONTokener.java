package org.json;

public class JSONTokener {
    private final String in;
    private int pos;

    public JSONTokener(String in) {
        if (in != null && in.startsWith("\ufeff")) in = in.substring(1);
        this.in = in;
    }

    public Object nextValue() throws JSONException {
        int c = nextCleanInternal();
        switch (c) {
            case -1:
                throw syntaxError("End of input");
            case '{':
                return readObject();
            case '[':
                return readArray();
            case '\'':
            case '"':
                return nextString((char) c);
            default:
                pos--;
                return readLiteral();
        }
    }

    int nextCleanInternal() throws JSONException {
        while (pos < in.length()) {
            int c = in.charAt(pos++);
            switch (c) {
                case '\t':
                case ' ':
                case '\n':
                case '\r':
                    continue;
                default:
                    return c;
            }
        }
        return -1;
    }

    private String nextString(char quote) throws JSONException {
        StringBuilder builder = new StringBuilder();
        while (pos < in.length()) {
            char c = in.charAt(pos++);
            if (c == quote) return builder.toString();
            if (c == '\\') {
                if (pos == in.length()) throw syntaxError("Unterminated escape sequence");
                char escaped = in.charAt(pos++);
                switch (escaped) {
                    case 'u':
                        if (pos + 4 > in.length()) throw syntaxError("Unterminated escape sequence");
                        String hex = in.substring(pos, pos + 4);
                        pos += 4;
                        try {
                            builder.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException nfe) {
                            throw syntaxError("Invalid escape sequence: \\u" + hex);
                        }
                        break;
                    case 't': builder.append('\t'); break;
                    case 'b': builder.append('\b'); break;
                    case 'n': builder.append('\n'); break;
                    case 'r': builder.append('\r'); break;
                    case 'f': builder.append('\f'); break;
                    case '\'':
                    case '"':
                    case '\\':
                    case '/':
                        builder.append(escaped);
                        break;
                    default:
                        builder.append(escaped);
                        break;
                }
            } else {
                builder.append(c);
            }
        }
        throw syntaxError("Unterminated string");
    }

    private Object readLiteral() throws JSONException {
        int start = pos;
        while (pos < in.length()) {
            char c = in.charAt(pos);
            if ("{}[]/\\:,=;# \t\f\r\n".indexOf(c) >= 0) break;
            pos++;
        }
        String literal = in.substring(start, pos);
        if (literal.isEmpty()) throw syntaxError("Expected literal value");
        if ("null".equalsIgnoreCase(literal)) return JSONObject.NULL;
        if ("true".equalsIgnoreCase(literal)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(literal)) return Boolean.FALSE;
        if (literal.indexOf('.') == -1 && literal.indexOf('e') == -1 && literal.indexOf('E') == -1) {
            try {
                long longValue = Long.parseLong(literal);
                if (longValue <= Integer.MAX_VALUE && longValue >= Integer.MIN_VALUE) {
                    return Integer.valueOf((int) longValue);
                }
                return Long.valueOf(longValue);
            } catch (NumberFormatException ignored) {}
        }
        try {
            return Double.valueOf(literal);
        } catch (NumberFormatException ignored) {}
        throw syntaxError("Invalid literal: " + literal);
    }

    private JSONObject readObject() throws JSONException {
        JSONObject result = new JSONObject();
        int first = nextCleanInternal();
        if (first == '}') return result;
        if (first != -1) pos--;
        while (true) {
            Object name = nextValue();
            if (!(name instanceof String)) {
                throw syntaxError("Names must be strings, got " + name);
            }
            int separator = nextCleanInternal();
            if (separator != ':' && separator != '=') {
                throw syntaxError("Expected ':' after " + name);
            }
            result.put((String) name, nextValue());
            switch (nextCleanInternal()) {
                case '}':
                    return result;
                case ';':
                case ',':
                    if (peekClean() == '}') {
                        nextCleanInternal();
                        return result;
                    }
                    continue;
                default:
                    throw syntaxError("Unterminated object");
            }
        }
    }

    private JSONArray readArray() throws JSONException {
        JSONArray result = new JSONArray();
        int first = nextCleanInternal();
        if (first == ']') return result;
        if (first != -1) pos--;
        while (true) {
            result.put(nextValue());
            switch (nextCleanInternal()) {
                case ']':
                    return result;
                case ',':
                case ';':
                    if (peekClean() == ']') {
                        nextCleanInternal();
                        return result;
                    }
                    continue;
                default:
                    throw syntaxError("Unterminated array");
            }
        }
    }

    private int peekClean() throws JSONException {
        int saved = pos;
        int c = nextCleanInternal();
        pos = saved;
        return c;
    }

    public boolean more() throws JSONException {
        return peekClean() != -1;
    }

    public JSONException syntaxError(String message) {
        return new JSONException(message + " at character " + pos + " of " + in);
    }
}
