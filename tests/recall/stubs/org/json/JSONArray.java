package org.json;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public class JSONArray {
    private final List<Object> values = new ArrayList<Object>();

    public JSONArray() {}

    public JSONArray(Collection copyFrom) {
        if (copyFrom != null) {
            for (Object item : copyFrom) {
                values.add(JSONObject.wrap(item));
            }
        }
    }

    public JSONArray(JSONTokener readFrom) throws JSONException {
        if (readFrom == null) throw new JSONException("Null JSONTokener");
        Object object = readFrom.nextValue();
        if (!(object instanceof JSONArray)) {
            throw new JSONException("Value is not a JSONArray");
        }
        values.addAll(((JSONArray) object).values);
    }

    public JSONArray(String json) throws JSONException {
        if (json == null) throw new JSONException("Null JSON string");
        JSONTokener tokener = new JSONTokener(json);
        Object object = tokener.nextValue();
        if (!(object instanceof JSONArray) || tokener.more()) {
            throw new JSONException("Invalid JSONArray text");
        }
        values.addAll(((JSONArray) object).values);
    }

    public JSONArray(Object array) throws JSONException {
        if (array == null || !array.getClass().isArray()) {
            throw new JSONException("Not a primitive array");
        }
        int length = Array.getLength(array);
        for (int i = 0; i < length; i++) {
            put(JSONObject.wrap(Array.get(array, i)));
        }
    }

    public int length() { return values.size(); }

    public JSONArray put(boolean value) {
        values.add(Boolean.valueOf(value));
        return this;
    }

    public JSONArray put(double value) throws JSONException {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new JSONException("Forbidden numeric value: " + value);
        }
        values.add(Double.valueOf(value));
        return this;
    }

    public JSONArray put(int value) {
        values.add(Integer.valueOf(value));
        return this;
    }

    public JSONArray put(long value) {
        values.add(Long.valueOf(value));
        return this;
    }

    public JSONArray put(Object value) {
        values.add(value == null ? JSONObject.NULL : value);
        return this;
    }

    public JSONArray put(int index, boolean value) throws JSONException {
        return put(index, Boolean.valueOf(value));
    }

    public JSONArray put(int index, double value) throws JSONException {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new JSONException("Forbidden numeric value: " + value);
        }
        return put(index, Double.valueOf(value));
    }

    public JSONArray put(int index, int value) throws JSONException {
        return put(index, Integer.valueOf(value));
    }

    public JSONArray put(int index, long value) throws JSONException {
        return put(index, Long.valueOf(value));
    }

    public JSONArray put(int index, Object value) throws JSONException {
        if (index < 0) throw new JSONException("Negative index: " + index);
        while (values.size() <= index) values.add(JSONObject.NULL);
        values.set(index, value == null ? JSONObject.NULL : value);
        return this;
    }

    public boolean isNull(int index) {
        Object value = opt(index);
        return value == null || value == JSONObject.NULL;
    }

    public Object get(int index) throws JSONException {
        if (index < 0 || index >= values.size()) {
            throw new JSONException("Index " + index + " out of range [0.." + values.size() + ")");
        }
        Object value = values.get(index);
        if (value == null) throw new JSONException("Null value at " + index);
        return value;
    }

    public Object opt(int index) {
        if (index < 0 || index >= values.size()) return null;
        return values.get(index);
    }

    public Object remove(int index) {
        if (index < 0 || index >= values.size()) return null;
        return values.remove(index);
    }

    public boolean getBoolean(int index) throws JSONException {
        Object object = get(index);
        if (object instanceof Boolean) return ((Boolean) object).booleanValue();
        if (object instanceof String) {
            String s = (String) object;
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        throw new JSONException("Value at " + index + " is not boolean");
    }

    public boolean optBoolean(int index) { return optBoolean(index, false); }

    public boolean optBoolean(int index, boolean fallback) {
        Object object = opt(index);
        if (object instanceof Boolean) return ((Boolean) object).booleanValue();
        if (object instanceof String) {
            String s = (String) object;
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return fallback;
    }

    public double getDouble(int index) throws JSONException {
        Object object = get(index);
        if (object instanceof Number) return ((Number) object).doubleValue();
        if (object instanceof String) {
            try { return Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        throw new JSONException("Value at " + index + " is not double");
    }

    public double optDouble(int index) { return optDouble(index, Double.NaN); }

    public double optDouble(int index, double fallback) {
        Object object = opt(index);
        if (object instanceof Number) return ((Number) object).doubleValue();
        if (object instanceof String) {
            try { return Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public int getInt(int index) throws JSONException {
        Object object = get(index);
        if (object instanceof Number) return ((Number) object).intValue();
        if (object instanceof String) {
            try { return (int) Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        throw new JSONException("Value at " + index + " is not int");
    }

    public int optInt(int index) { return optInt(index, 0); }

    public int optInt(int index, int fallback) {
        Object object = opt(index);
        if (object instanceof Number) return ((Number) object).intValue();
        if (object instanceof String) {
            try { return (int) Double.parseDouble((String) object); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public long getLong(int index) throws JSONException {
        Object object = get(index);
        if (object instanceof Number) return ((Number) object).longValue();
        if (object instanceof String) {
            try { return Long.parseLong(((String) object).trim()); }
            catch (NumberFormatException ignored) {
                try { return (long) Double.parseDouble((String) object); }
                catch (NumberFormatException ignored2) {}
            }
        }
        throw new JSONException("Value at " + index + " is not long");
    }

    public long optLong(int index) { return optLong(index, 0L); }

    public long optLong(int index, long fallback) {
        Object object = opt(index);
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

    public String getString(int index) throws JSONException {
        Object object = get(index);
        if (object == JSONObject.NULL) throw new JSONException("Value at " + index + " is null");
        return String.valueOf(object);
    }

    public String optString(int index) { return optString(index, ""); }

    public String optString(int index, String fallback) {
        Object object = opt(index);
        return (object == null || object == JSONObject.NULL) ? fallback : String.valueOf(object);
    }

    public JSONArray getJSONArray(int index) throws JSONException {
        Object object = get(index);
        if (object instanceof JSONArray) return (JSONArray) object;
        throw new JSONException("Value at " + index + " is not JSONArray");
    }

    public JSONArray optJSONArray(int index) {
        Object object = opt(index);
        return object instanceof JSONArray ? (JSONArray) object : null;
    }

    public JSONObject getJSONObject(int index) throws JSONException {
        Object object = get(index);
        if (object instanceof JSONObject) return (JSONObject) object;
        throw new JSONException("Value at " + index + " is not JSONObject");
    }

    public JSONObject optJSONObject(int index) {
        Object object = opt(index);
        return object instanceof JSONObject ? (JSONObject) object : null;
    }

    public JSONObject toJSONObject(JSONArray names) throws JSONException {
        if (names == null || names.length() == 0 || values.isEmpty()) return null;
        JSONObject result = new JSONObject();
        int count = Math.min(names.length(), values.size());
        for (int i = 0; i < count; i++) {
            result.put(String.valueOf(names.opt(i)), opt(i));
        }
        return result;
    }

    public String join(String separator) throws JSONException {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0 && separator != null) out.append(separator);
            JSONObject.writeValue(out, values.get(i), 0, 0);
        }
        return out.toString();
    }

    @Override
    public String toString() {
        try {
            return writeTo(new StringBuilder(), 0, 0).toString();
        } catch (JSONException e) {
            return "[]";
        }
    }

    public String toString(int indentSpaces) throws JSONException {
        return writeTo(new StringBuilder(), Math.max(0, indentSpaces), 0).toString();
    }

    StringBuilder writeTo(StringBuilder out, int indentSpaces, int depth) throws JSONException {
        if (values.isEmpty()) {
            out.append("[]");
            return out;
        }
        out.append('[');
        boolean pretty = indentSpaces > 0;
        int nextDepth = depth + 1;
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) out.append(',');
            if (pretty) {
                out.append('\n');
                JSONObject.indent(out, indentSpaces * nextDepth);
            }
            JSONObject.writeValue(out, values.get(i), indentSpaces, nextDepth);
        }
        if (pretty) {
            out.append('\n');
            JSONObject.indent(out, indentSpaces * depth);
        }
        out.append(']');
        return out;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof JSONArray && ((JSONArray) o).values.equals(values);
    }

    @Override
    public int hashCode() { return values.hashCode(); }
}
