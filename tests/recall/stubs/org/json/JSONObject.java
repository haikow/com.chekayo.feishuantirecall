package org.json;

import java.lang.reflect.Array;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

public class JSONObject {
    public static final Object NULL = new Object() {
        @Override public boolean equals(Object o) { return o == this || o == null; }
        @Override public String toString() { return "null"; }
        @Override public int hashCode() { return 0; }
    };

    private final LinkedHashMap<String, Object> map = new LinkedHashMap<String, Object>();

    public JSONObject() {}

    public JSONObject(Map copyFrom) {
        if (copyFrom != null) {
            for (Object entryObj : copyFrom.entrySet()) {
                Map.Entry<?, ?> entry = (Map.Entry<?, ?>) entryObj;
                String key = String.valueOf(entry.getKey());
                if (key != null) map.put(key, wrap(entry.getValue()));
            }
        }
    }

    public JSONObject(JSONTokener readFrom) throws JSONException {
        if (readFrom == null) throw new JSONException("Null JSONTokener");
        Object object = readFrom.nextValue();
        if (!(object instanceof JSONObject)) {
            throw new JSONException("Value is not a JSONObject");
        }
        this.map.putAll(((JSONObject) object).map);
    }

    public JSONObject(String json) throws JSONException {
        if (json == null) throw new JSONException("Null JSON string");
        JSONTokener tokener = new JSONTokener(json);
        Object object = tokener.nextValue();
        if (!(object instanceof JSONObject) || tokener.more()) {
            throw new JSONException("Invalid JSONObject text");
        }
        this.map.putAll(((JSONObject) object).map);
    }

    public JSONObject(JSONObject copyFrom, String[] names) throws JSONException {
        if (copyFrom != null && names != null) {
            for (String name : names) {
                Object value = copyFrom.opt(name);
                if (value != null) map.put(name, value);
            }
        }
    }

    public int length() { return map.size(); }

    public JSONObject put(String name, boolean value) {
        return put(name, Boolean.valueOf(value));
    }

    public JSONObject put(String name, double value) throws JSONException {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new JSONException("Forbidden numeric value: " + value);
        }
        return put(name, Double.valueOf(value));
    }

    public JSONObject put(String name, int value) {
        return put(name, Integer.valueOf(value));
    }

    public JSONObject put(String name, long value) {
        return put(name, Long.valueOf(value));
    }

    public JSONObject put(String name, Object value) {
        if (name == null) throw new IllegalArgumentException("Null key");
        if (value == null) {
            map.remove(name);
        } else {
            map.put(name, value);
        }
        return this;
    }

    public JSONObject putOpt(String name, Object value) throws JSONException {
        if (name == null || value == null) return this;
        return put(name, value);
    }

    public JSONObject accumulate(String name, Object value) throws JSONException {
        if (name == null) throw new JSONException("Null key");
        Object current = map.get(name);
        if (current == null) return put(name, value);
        if (current instanceof JSONArray) {
            ((JSONArray) current).put(value);
        } else {
            JSONArray array = new JSONArray();
            array.put(current);
            array.put(value);
            map.put(name, array);
        }
        return this;
    }

    public JSONObject append(String name, Object value) throws JSONException {
        if (name == null) throw new JSONException("Null key");
        Object current = map.get(name);
        JSONArray array;
        if (current == null) {
            array = new JSONArray();
            map.put(name, array);
        } else if (current instanceof JSONArray) {
            array = (JSONArray) current;
        } else {
            throw new JSONException("Key " + name + " is not a JSONArray");
        }
        array.put(value);
        return this;
    }

    public Object remove(String name) { return map.remove(name); }

    public boolean isNull(String name) {
        Object value = map.get(name);
        return value == null || value == NULL;
    }

    public boolean has(String name) { return map.containsKey(name); }

    public Object get(String name) throws JSONException {
        if (name == null || !map.containsKey(name)) {
            throw new JSONException("No value for " + name);
        }
        Object result = map.get(name);
        if (result == null) throw new JSONException("No value for " + name);
        return result;
    }

    public Object opt(String name) { return name == null ? null : map.get(name); }

    public boolean getBoolean(String name) throws JSONException {
        Object object = get(name);
        if (object instanceof Boolean) return ((Boolean) object).booleanValue();
        if (object instanceof String) {
            String s = (String) object;
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        throw new JSONException("Value at " + name + " is not boolean");
    }

    public boolean optBoolean(String name) { return optBoolean(name, false); }

    public boolean optBoolean(String name, boolean fallback) {
        Object object = opt(name);
        if (object instanceof Boolean) return ((Boolean) object).booleanValue();
        if (object instanceof String) {
            String s = (String) object;
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return fallback;
    }

    public double getDouble(String name) throws JSONException {
        Object object = get(name);
        if (object instanceof Number) return ((Number) object).doubleValue();
        if (object instanceof String) {
            try { return Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        throw new JSONException("Value at " + name + " is not double");
    }

    public double optDouble(String name) { return optDouble(name, Double.NaN); }

    public double optDouble(String name, double fallback) {
        Object object = opt(name);
        if (object instanceof Number) return ((Number) object).doubleValue();
        if (object instanceof String) {
            try { return Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public int getInt(String name) throws JSONException {
        Object object = get(name);
        if (object instanceof Number) return ((Number) object).intValue();
        if (object instanceof String) {
            try { return (int) Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        throw new JSONException("Value at " + name + " is not int");
    }

    public int optInt(String name) { return optInt(name, 0); }

    public int optInt(String name, int fallback) {
        Object object = opt(name);
        if (object instanceof Number) return ((Number) object).intValue();
        if (object instanceof String) {
            try { return (int) Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public long getLong(String name) throws JSONException {
        Object object = get(name);
        if (object instanceof Number) return ((Number) object).longValue();
        if (object instanceof String) {
            try { return Long.parseLong(((String) object).trim()); }
            catch (NumberFormatException ignored) {
                try { return (long) Double.parseDouble((String) object); }
                catch (NumberFormatException ignored2) {}
            }
        }
        throw new JSONException("Value at " + name + " is not long");
    }

    public long optLong(String name) { return optLong(name, 0L); }

    public long optLong(String name, long fallback) {
        Object object = opt(name);
        if (object instanceof Number) return ((Number) object).longValue();
        if (object instanceof String) {
            try { return Long.parseLong(((String) object).trim()); }
            catch (NumberFormatException ignored) {
                try { return (long) Double.parseDouble((String) object); }
                catch (NumberFormatException ignored2) {}
            }
        }
        return fallback;
    }

    public String getString(String name) throws JSONException {
        Object object = get(name);
        if (object == NULL) throw new JSONException("Value at " + name + " is null");
        return String.valueOf(object);
    }

    public String optString(String name) { return optString(name, ""); }

    public String optString(String name, String fallback) {
        Object object = opt(name);
        return (object == null || object == NULL) ? fallback : String.valueOf(object);
    }

    public JSONArray getJSONArray(String name) throws JSONException {
        Object object = get(name);
        if (object instanceof JSONArray) return (JSONArray) object;
        throw new JSONException("Value at " + name + " is not JSONArray");
    }

    public JSONArray optJSONArray(String name) {
        Object object = opt(name);
        return object instanceof JSONArray ? (JSONArray) object : null;
    }

    public JSONObject getJSONObject(String name) throws JSONException {
        Object object = get(name);
        if (object instanceof JSONObject) return (JSONObject) object;
        throw new JSONException("Value at " + name + " is not JSONObject");
    }

    public JSONObject optJSONObject(String name) {
        Object object = opt(name);
        return object instanceof JSONObject ? (JSONObject) object : null;
    }

    public JSONArray toJSONArray(JSONArray names) throws JSONException {
        if (names == null || names.length() == 0) return null;
        JSONArray result = new JSONArray();
        for (int i = 0; i < names.length(); i++) {
            result.put(opt(names.optString(i)));
        }
        return result;
    }

    public Iterator<String> keys() { return map.keySet().iterator(); }

    public JSONArray names() {
        if (map.isEmpty()) return null;
        return new JSONArray(map.keySet());
    }

    @Override
    public String toString() {
        try {
            return writeTo(new StringBuilder(), 0, 0).toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    public String toString(int indentSpaces) throws JSONException {
        return writeTo(new StringBuilder(), Math.max(0, indentSpaces), 0).toString();
    }

    StringBuilder writeTo(StringBuilder out, int indentSpaces, int depth) throws JSONException {
        if (map.isEmpty()) {
            out.append("{}");
            return out;
        }
        out.append('{');
        boolean pretty = indentSpaces > 0;
        int nextDepth = depth + 1;
        boolean first = true;
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (!first) out.append(',');
            first = false;
            if (pretty) {
                out.append('\n');
                indent(out, indentSpaces * nextDepth);
            }
            out.append(quote(entry.getKey()));
            out.append(pretty ? ": " : ":");
            writeValue(out, entry.getValue(), indentSpaces, nextDepth);
        }
        if (pretty) {
            out.append('\n');
            indent(out, indentSpaces * depth);
        }
        out.append('}');
        return out;
    }

    static void indent(StringBuilder out, int spaces) {
        for (int i = 0; i < spaces; i++) out.append(' ');
    }

    static void writeValue(StringBuilder out, Object value, int indentSpaces, int depth) throws JSONException {
        if (value == null || value == NULL) {
            out.append("null");
        } else if (value instanceof JSONObject) {
            ((JSONObject) value).writeTo(out, indentSpaces, depth);
        } else if (value instanceof JSONArray) {
            ((JSONArray) value).writeTo(out, indentSpaces, depth);
        } else if (value instanceof Boolean) {
            out.append(value.toString());
        } else if (value instanceof Number) {
            out.append(numberToString((Number) value));
        } else if (value instanceof Map) {
            new JSONObject((Map<?, ?>) value).writeTo(out, indentSpaces, depth);
        } else if (value instanceof Collection) {
            new JSONArray((Collection<?>) value).writeTo(out, indentSpaces, depth);
        } else if (value.getClass().isArray()) {
            new JSONArray(value).writeTo(out, indentSpaces, depth);
        } else {
            out.append(quote(String.valueOf(value)));
        }
    }

    public static String numberToString(Number number) throws JSONException {
        if (number == null) throw new JSONException("Number must be non-null");
        double d = number.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw new JSONException("Forbidden numeric value: " + d);
        }
        if (number instanceof Float || number instanceof Double) {
            long lv = number.longValue();
            if (d == (double) lv) return Long.toString(lv);
        }
        return number.toString();
    }

    public static String quote(String data) {
        if (data == null) return "\"\"";
        StringBuilder out = new StringBuilder(data.length() + 2);
        out.append('"');
        for (int i = 0; i < data.length(); i++) {
            char c = data.charAt(i);
            switch (c) {
                case '"':
                case '\\':
                    out.append('\\').append(c);
                    break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c <= 0x1F) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
        return out.toString();
    }

    public static Object wrap(Object o) {
        if (o == null) return NULL;
        if (o instanceof JSONArray || o instanceof JSONObject || o == NULL) return o;
        try {
            if (o instanceof Collection) return new JSONArray((Collection<?>) o);
            if (o.getClass().isArray()) return new JSONArray(o);
            if (o instanceof Map) return new JSONObject((Map<?, ?>) o);
            if (o instanceof Boolean || o instanceof Byte || o instanceof Character
                    || o instanceof Double || o instanceof Float || o instanceof Integer
                    || o instanceof Long || o instanceof Short || o instanceof String) {
                return o;
            }
            if (o.getClass().getPackage() != null
                    && o.getClass().getPackage().getName().startsWith("java.")) {
                return o.toString();
            }
        } catch (Exception ignored) {}
        return null;
    }
}
