package org.gslab.datasource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 具名查詢的一個參數宣告（getData 第二版）。參數一律要宣告型別，沒宣告的參數整個請求都拒絕；這是防注入的主要手段。
 *
 * <pre>
 * "params": {
 *   "id":      { "type": "string", "pattern": "^[A-Za-z0-9-]{1,32}$" },
 *   "since":   { "type": "date", "required": false },
 *   "limit":   { "type": "int", "min": 1, "max": 500 },
 *   "status":  { "type": "enum", "values": ["open", "closed"] }
 * }
 * </pre>
 *
 * <p>型別：{@code string}（必須有 {@code pattern} 或 {@code values}）、{@code int}、{@code date}（YYYY-MM-DD）、
 * {@code datetime}（ISO 8601）、{@code enum}。{@code required} 預設 true。
 */
public record ParamSpec(
        String name, String type, Pattern pattern, List<String> values, Long min, Long max, boolean required, int maxLength) {

    public static final int MAX_STRING_LENGTH = 128;
    /** 設定裡寫 "maxLength" 可以放寬到這麼長（例如要送操作腳本）；整個 params 另有 GetDataRequest 的上限 */
    static final int MAX_LENGTH_LIMIT = 4000;
    static final Set<String> TYPES = Set.of("string", "int", "date", "datetime", "enum");
    static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,31}");

    public static ParamSpec parse(String name, JSONObject o) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("parameter name '" + name + "' must be 1-32 letters, digits or '_'");
        }
        if (o == null) {
            throw new IllegalArgumentException("parameter " + name + " must be an object");
        }
        String type = o.optString("type", "").trim().toLowerCase();
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("parameter " + name + ": type must be one of " + TYPES);
        }
        Pattern pattern = null;
        String p = o.optString("pattern", "");
        if (!p.isEmpty()) {
            try {
                pattern = Pattern.compile(p);
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException("parameter " + name + ": bad pattern: " + e.getDescription());
            }
        }
        List<String> values = new ArrayList<>();
        JSONArray a = o.optJSONArray("values");
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                values.add(String.valueOf(a.get(i)));
            }
        }
        if (type.equals("enum") && values.isEmpty()) {
            throw new IllegalArgumentException("parameter " + name + ": enum needs \"values\"");
        }
        if (type.equals("string") && pattern == null && values.isEmpty()) {
            throw new IllegalArgumentException("parameter " + name + ": string needs \"pattern\" or \"values\"");
        }
        Long min = o.has("min") ? o.getLong("min") : null;
        Long max = o.has("max") ? o.getLong("max") : null;
        int maxLength = MAX_STRING_LENGTH;
        if (o.has("maxLength")) {
            maxLength = o.getInt("maxLength");
            if (!type.equals("string") || maxLength < 1 || maxLength > MAX_LENGTH_LIMIT) {
                throw new IllegalArgumentException("parameter " + name + ": maxLength is only for string, 1-" + MAX_LENGTH_LIMIT);
            }
        }
        return new ParamSpec(name, type, pattern, List.copyOf(values), min, max, o.optBoolean("required", true), maxLength);
    }

    /**
     * 檢查一個值，回傳可以放進查詢的值：int 是 Long，其他是 String。
     *
     * @throws IllegalArgumentException 值不合宣告
     */
    public Object check(Object value) {
        if (value == null || value == JSONObject.NULL) {
            throw new IllegalArgumentException("parameter " + name + " is missing");
        }
        switch (type) {
            case "int" -> {
                long v;
                if (value instanceof Integer || value instanceof Long || value instanceof Short) {
                    v = ((Number) value).longValue();
                } else if (value instanceof BigDecimal b) {
                    try {
                        v = b.longValueExact();
                    } catch (ArithmeticException e) {
                        throw new IllegalArgumentException("parameter " + name + " must be an integer");
                    }
                } else if (value instanceof String s && s.matches("-?[0-9]{1,18}")) {
                    v = Long.parseLong(s);
                } else {
                    throw new IllegalArgumentException("parameter " + name + " must be an integer");
                }
                if (min != null && v < min || max != null && v > max) {
                    throw new IllegalArgumentException("parameter " + name + " must be between "
                            + (min == null ? "-∞" : min) + " and " + (max == null ? "∞" : max));
                }
                return v;
            }
            case "date" -> {
                String s = text(value);
                try {
                    LocalDate.parse(s);
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("parameter " + name + " must be a date (YYYY-MM-DD)");
                }
                return s;
            }
            case "datetime" -> {
                String s = text(value);
                try {
                    OffsetDateTime.parse(s);
                } catch (DateTimeParseException e) {
                    try {
                        LocalDateTime.parse(s);
                    } catch (DateTimeParseException e2) {
                        throw new IllegalArgumentException("parameter " + name + " must be an ISO 8601 date-time");
                    }
                }
                return s;
            }
            default -> { // string、enum
                String s = text(value);
                if (s.length() > maxLength) {
                    throw new IllegalArgumentException("parameter " + name + " is longer than " + maxLength);
                }
                if (!values.isEmpty() && !values.contains(s)) {
                    throw new IllegalArgumentException("parameter " + name + " must be one of " + values);
                }
                if (pattern != null && !pattern.matcher(s).matches()) {
                    throw new IllegalArgumentException("parameter " + name + " does not match " + pattern.pattern());
                }
                return s;
            }
        }
    }

    private String text(Object value) {
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        throw new IllegalArgumentException("parameter " + name + " must be a " + type);
    }
}
